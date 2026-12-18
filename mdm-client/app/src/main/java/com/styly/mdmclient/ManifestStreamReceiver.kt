package com.styly.mdmclient

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.text.Normalizer
import java.util.Locale
import java.security.MessageDigest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** Receives the manifest stream directly into the job's per-file staging tree. */
internal class ManifestStreamReceiver(
    private val client: OkHttpClient,
    private val noProgressTimeoutMs: Long,
    private val monotonicMillis: () -> Long,
    private val retryDelay: (Long) -> Unit,
    private val openStorageOutput: (File, Boolean) -> FileOutputStream,
    private val pruneAttributes: (File) -> BasicFileAttributes = { file ->
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    },
) {
    private data class Entry(val path: String, val size: Long, val sha256: String)

    private data class Manifest(
        val entries: List<Entry>,
        val totalBytes: Long,
        val directories: Set<String>,
    )

    private data class ApplyPlan(
        val manifestSha256: String,
        val destination: String,
        val added: Int,
        val updated: Int,
        val plannedDeletes: Int = 0,
        val pendingDeletes: List<String> = emptyList(),
    )

    private data class PrunePlan(val files: Map<String, File>, val directories: List<File>)

    private data class Cursor(
        var entryIndex: Int,
        var entryBytes: Long,
        var streamOffset: Long,
        var digest: MessageDigest,
    )

    companion object {
        private const val MANIFEST_FILE = "manifest.json"
        private const val APPLY_PLAN_FILE = "manifest-apply.json"
        private const val MAX_MANIFEST_BYTES = 16 * 1024 * 1024
        private const val MAX_MANIFEST_ENTRIES = 100_000
        private const val MAX_PATH_LENGTH = 4_096
        private const val MAX_PATH_DEPTH = 128
        private const val PRUNE_BATCH_SIZE = 256
        // Allow for JSON escaping of each path in the current deletion batch.
        private const val MAX_APPLY_PLAN_BYTES = 4_096L + PRUNE_BATCH_SIZE * (6L * MAX_PATH_LENGTH + 3)
        private const val BUFFER_SIZE = 64 * 1024
        private val SHA256_HEX = Regex("[a-f0-9]{64}")
        private const val EMPTY_FILE_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    }

    fun execute(
        command: PushProtocol.Command,
        work: File,
        destination: File,
        callbacks: PushFilesWorker.Callbacks,
    ): SyncResult {
        // PushProtocol validates the same manifest identity for live and stored commands.
        val manifestSha256 = requireNotNull(command.manifestSha256)
        val blobSize = requireNotNull(command.artifactSize)
        val manifestUrl = requireNotNull(command.manifestUrl)
        val blobEtag = requireNotNull(command.artifactEtag)

        if (Files.isSymbolicLink(work.toPath())) throw invalidManifest("job work directory is a symbolic link")
        if (!work.isDirectory) throw invalidManifest("job work directory is unavailable")
        val staging = File(work, "staging")
        val manifestFile = File(work, MANIFEST_FILE)
        val applyPlanFile = File(work, APPLY_PLAN_FILE)
        val cachedManifest = readCachedManifest(manifestFile, manifestSha256, blobSize)
        val existingPlan = readApplyPlan(applyPlanFile, manifestSha256, destination)

        // Rebuild the download cursor before the manifest request starts the first-blob timeout.
        val preparedCursor = if (cachedManifest != null && existingPlan == null) {
            reconcileStaging(cachedManifest, staging)
        } else null

        // Placement can resume without cached metadata, even for an all-empty manifest.
        val resuming = cachedManifest != null || existingPlan != null
        val manifestBytes = fetchManifest(manifestUrl, manifestSha256, blobEtag, resuming)
        val manifest = cachedManifest ?: parseManifest(manifestBytes, blobSize)
        if (cachedManifest == null) {
            if (staging.exists() && !isEmptyDirectory(staging)) {
                throw invalidManifest("staging exists without its matching manifest")
            }
            ensureDirectory(staging)
            writeStateFile(manifestFile, manifestBytes)
        }

        if (existingPlan != null) {
            // No blob request is needed. Release the transfer slot before checking local files,
            // including when the manifest had to be fetched again.
            callbacks.onValidationStart()
            val alreadyPlaced = reconcileAppliedFiles(manifest, staging, destination)
            callbacks.onTransferComplete(blobSize)
            callbacks.onValidated()
            // The destination may have changed since the plan was saved.
            validateDestinationPaths(destination, manifest)
            callbacks.requireApplyingCheckpoint()
            return applyFiles(
                manifest, staging, destination, existingPlan, applyPlanFile, command.deleteExtras, alreadyPlaced,
            )
        }

        val cursor = preparedCursor ?: Cursor(0, 0L, 0L, MessageDigest.getInstance("SHA-256"))
        skipEmptyEntries(manifest, cursor)
        if (cursor.streamOffset < manifest.totalBytes) {
            receiveBlob(command, manifest, staging, cursor)
        }
        if (cursor.streamOffset != manifest.totalBytes || cursor.entryIndex != manifest.entries.size) {
            throw invalidManifest("received data file does not contain every manifest entry")
        }

        callbacks.onValidationStart()
        callbacks.onTransferComplete(blobSize)
        materializeEmptyFiles(manifest, staging)
        callbacks.onValidated()

        val plan = createApplyPlan(manifest, manifestSha256, destination)
        callbacks.requireApplyingCheckpoint()
        writeApplyPlanAtomically(applyPlanFile, plan)
        return applyFiles(manifest, staging, destination, plan, applyPlanFile, command.deleteExtras)
    }

    /** Reports a cheap, identity-bound byte offset for registration and reconciliation. */
    fun validatedResumeOffset(command: PushProtocol.Command, work: File): Long {
        val expectedHash = command.manifestSha256 ?: return 0L
        val manifest = try {
            readCachedManifest(File(work, MANIFEST_FILE), expectedHash, command.artifactSize ?: return 0L) ?: return 0L
        } catch (_: Exception) {
            return 0L
        }
        val plan = try {
            readApplyPlan(File(work, APPLY_PLAN_FILE), expectedHash, destination = null)
        } catch (_: Exception) {
            return 0L
        }
        if (plan != null) return manifest.totalBytes

        val staging = File(work, "staging")
        if (!staging.isDirectory || Files.isSymbolicLink(staging.toPath())) return 0L
        val root = try { staging.canonicalFile } catch (_: IOException) { return 0L }
        var previousParent: File? = null
        var offset = 0L
        for (entry in manifest.entries) {
            val file = File(root, entry.path)
            val attributes = try {
                val parent = file.parentFile ?: return 0L
                if (parent != previousParent) {
                    if (parent.canonicalFile != parent) return 0L
                    previousParent = parent
                }
                Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                if (entry.size == 0L) continue
                return offset
            } catch (_: IOException) {
                return offset
            }
            val length = attributes.size()
            if (!attributes.isRegularFile || length > entry.size) return offset
            // parseManifest already bounded the sum of all entry sizes.
            offset += length
            if (length < entry.size) return offset
        }
        return offset
    }

    private fun fetchManifest(
        url: String, expectedSha256: String, expectedEtag: String, resuming: Boolean,
    ): ByteArray {
        val deadline = ArtifactDownloadDeadline(monotonicMillis, noProgressTimeoutMs)
        var retryIndex = 0
        deadline.use {
            while (true) {
                deadline.remaining()
                val request = Request.Builder()
                    .url(url)
                    .header("Accept-Encoding", "identity")
                    .header("If-Match", expectedEtag)
                    .get()
                    .build()
                val call = client.newCall(request)
                deadline.attach(call)
                val response = try {
                    call.execute()
                } catch (error: IOException) {
                    deadline.attach(null)
                    deadline.remaining()
                    waitBeforeRetry(deadline, retryIndex++)
                    continue
                }
                var receivedBytes = false
                try {
                    deadline.remaining()
                    response.checkPushLease()
                    if (response.code != 200) rejectArtifactStatus(response.code, resuming)
                    checkArtifactIdentity(response, expectedEtag, resuming)
                    val body = response.body ?: throw IOException("manifest response has no body")
                    val declaredSize = body.contentLength()
                    if (declaredSize > MAX_MANIFEST_BYTES) throw invalidManifest("manifest is too large")
                    val output = ByteArrayOutputStream(minOf(declaredSize.coerceAtLeast(0L), 64 * 1024L).toInt())
                    body.byteStream().use { input ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            deadline.remaining()
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            if (output.size().toLong() + read > MAX_MANIFEST_BYTES) {
                                throw invalidManifest("manifest is too large")
                            }
                            output.write(buffer, 0, read)
                            receivedBytes = true
                            deadline.receivedBytes()
                        }
                    }
                    val bytes = output.toByteArray()
                    if (declaredSize >= 0L && bytes.size.toLong() != declaredSize) {
                        throw retryableDownloadFailure("manifest response ended before its declared size")
                    }
                    val actual = sha256(bytes)
                    if (actual != expectedSha256) throw artifactIdentityMismatch("manifest SHA-256 does not match the job")
                    return bytes
                } catch (error: PushWorkerException) {
                    if (error.recovery != PushFailureRecovery.RetryWithinDeadline) throw error
                    deadline.remaining()
                    if (receivedBytes) retryIndex = 0
                    waitBeforeRetry(deadline, retryIndex++)
                    continue
                } catch (error: IOException) {
                    deadline.remaining()
                    if (receivedBytes) retryIndex = 0
                    waitBeforeRetry(deadline, retryIndex++)
                    continue
                } finally {
                    deadline.attach(null)
                    response.close()
                }
            }
        }
    }

    private fun receiveBlob(command: PushProtocol.Command, manifest: Manifest, staging: File, cursor: Cursor) {
        val url = command.artifactUrl
        val expectedEtag = requireNotNull(command.artifactEtag)
        val deadline = ArtifactDownloadDeadline(monotonicMillis, noProgressTimeoutMs)
        var retryIndex = 0
        deadline.use {
            while (cursor.streamOffset < manifest.totalBytes) {
                deadline.remaining()
                val requestedOffset = cursor.streamOffset
                val builder = Request.Builder()
                    .url(url)
                    .header("Accept-Encoding", "identity")
                    .header("If-Match", expectedEtag)
                    .get()
                if (requestedOffset > 0L) builder.header("Range", "bytes=$requestedOffset-")
                val call = client.newCall(builder.build())
                deadline.attach(call)
                val response = try {
                    call.execute()
                } catch (error: IOException) {
                    deadline.attach(null)
                    deadline.remaining()
                    waitBeforeRetry(deadline, retryIndex++)
                    continue
                }
                try {
                    deadline.remaining()
                    response.checkPushLease()
                    // Shared with the ZIP download: a 206 may end early, and this loop requests the rest.
                    val range = checkArtifactResponse(response, requestedOffset, manifest.totalBytes, expectedEtag)
                    val body = response.body ?: throw IOException("data response has no body")
                    if (range.start == 0L && requestedOffset > 0L) {
                        resetStaging(staging)
                        resetCursor(cursor)
                    }
                    writeBlobRange(body.byteStream(), range.length, manifest, staging, cursor, deadline)
                    retryIndex = 0
                } catch (error: Exception) {
                    val failure = error.classifyArtifactCleanupFailure()
                    if (failure !is IOException &&
                        (failure as? PushWorkerException)?.recovery != PushFailureRecovery.RetryWithinDeadline
                    ) throw failure
                    if (cursor.streamOffset > requestedOffset) retryIndex = 0
                    waitBeforeRetry(deadline, retryIndex++)
                } finally {
                    deadline.attach(null)
                    response.close()
                }
            }
        }
    }

    /** Writes one accepted response range into the staged files that the range covers. */
    private fun writeBlobRange(
        input: InputStream,
        expectedLength: Long,
        manifest: Manifest,
        staging: File,
        cursor: Cursor,
        deadline: ArtifactDownloadDeadline,
    ) {
        var received = 0L
        var output: FileOutputStream? = null
        var primaryFailure: Throwable? = null
        try {
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                deadline.remaining()
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                if (received > expectedLength - read) {
                    throw artifactIdentityMismatch("data response exceeded its declared range")
                }
                received += read
                var consumed = 0
                while (consumed < read) {
                    skipEmptyEntries(manifest, cursor)
                    if (cursor.entryIndex >= manifest.entries.size) {
                        throw artifactIdentityMismatch("data response contains bytes beyond the manifest")
                    }
                    val entry = manifest.entries[cursor.entryIndex]
                    val remaining = entry.size - cursor.entryBytes
                    val count = minOf(remaining, (read - consumed).toLong()).toInt()
                    if (output == null) output = openEntry(staging, entry, cursor.entryBytes)
                    try {
                        output.write(buffer, consumed, count)
                    } catch (error: IOException) {
                        throw PushWorkerException("storage_write_failed", error.message ?: "Could not write staged file", error)
                    }
                    cursor.digest.update(buffer, consumed, count)
                    cursor.entryBytes = safeAdd(cursor.entryBytes, count.toLong())
                    cursor.streamOffset = safeAdd(cursor.streamOffset, count.toLong())
                    consumed += count
                    deadline.receivedBytes()
                    if (cursor.entryBytes == entry.size) {
                        val completed = output
                        output = null
                        finishEntryOutput(completed)
                        verifyDigest(cursor.digest, entry.sha256, entry.path)
                        cursor.entryIndex++
                        cursor.entryBytes = 0L
                        cursor.digest = MessageDigest.getInstance("SHA-256")
                        skipEmptyEntries(manifest, cursor)
                    }
                }
            }
            if (received != expectedLength) {
                throw retryableDownloadFailure("data response ended before its declared range completed")
            }
            // A complete range that ends before the stream is not a failure; the caller asks for the rest.
            skipEmptyEntries(manifest, cursor)
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            // The enclosing response owns the input stream.
            if (output != null) finishEntryOutput(output, primaryFailure)
        }
    }

    private fun skipEmptyEntries(manifest: Manifest, cursor: Cursor) {
        while (manifest.entries.getOrNull(cursor.entryIndex)?.size == 0L) {
            cursor.entryIndex++
        }
    }

    private fun openEntry(staging: File, entry: Entry, existingBytes: Long): FileOutputStream {
        val file = ensureStagedFile(staging, entry.path)
        if (Files.isSymbolicLink(file.toPath()) || file.length() != existingBytes ||
            (file.exists() && !file.isFile)
        ) {
            throw invalidManifest("staged file changed while receiving")
        }
        return openStorageOutput(file, existingBytes > 0L)
    }

    private fun finishEntryOutput(output: FileOutputStream, primaryFailure: Throwable? = null) {
        finishDownloadOutput(primaryFailure, { output.flush() }, { output.fd.sync() }, { output.close() })
    }

    private fun materializeEmptyFiles(manifest: Manifest, staging: File) {
        for (entry in manifest.entries) {
            if (entry.size != 0L) continue
            // A previous attempt may have created the empty file but failed to sync it.
            finishEntryOutput(openEntry(staging, entry, 0L))
        }
    }

    private fun reconcileStaging(manifest: Manifest, staging: File): Cursor {
        ensureDirectory(staging)
        checkStagingTree(manifest, staging)
        var offset = 0L
        var index = 0
        var partialLength = 0L
        var partialDigest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        while (index < manifest.entries.size) {
            val entry = manifest.entries[index]
            val file = safeChild(staging, entry.path) ?: throw invalidManifest("unsafe staging path")
            if (entry.size == 0L) {
                if (file.exists() && (!file.isFile || file.length() != 0L || Files.isSymbolicLink(file.toPath()))) {
                    throw invalidManifest("empty staged file is invalid")
                }
                index++
                continue
            }
            if (!file.exists()) break
            if (!file.isFile || Files.isSymbolicLink(file.toPath())) throw invalidManifest("staged path is not a regular file")
            val length = file.length()
            if (length > entry.size) {
                deleteStagedFile(file)
                break
            }
            val digest = digestFile(file, buffer)
            if (length == entry.size) {
                if (digest.hexDigest() != entry.sha256) {
                    deleteStagedFile(file)
                    break
                }
                // Matching bytes can still be in the page cache after a failed sync.
                // Reopen without truncating and require a successful sync before reuse.
                finishEntryOutput(openEntry(staging, entry, entry.size))
                offset = safeAdd(offset, entry.size)
                index++
                continue
            }
            offset = safeAdd(offset, length)
            partialLength = length
            partialDigest = digest
            break
        }

        for (later in manifest.entries.drop(index + if (partialLength > 0L) 1 else 0)) {
            val file = safeChild(staging, later.path) ?: throw invalidManifest("unsafe staging path")
            if (file.exists() && !deleteStagedFile(file)) {
                throw PushWorkerException("storage_write_failed", "Could not discard an unverified staged file")
            }
        }
        return Cursor(index, partialLength, offset, partialDigest)
    }

    private fun reconcileAppliedFiles(manifest: Manifest, staging: File, destination: File): Set<String> {
        ensureDirectory(staging)
        checkStagingTree(manifest, staging)
        val alreadyPlaced = HashSet<String>()
        val buffer = ByteArray(BUFFER_SIZE)
        for (entry in manifest.entries) {
            val staged = ensureStagedFile(staging, entry.path)
            if (Files.notExists(staged.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                val target = safeDestinationFile(destination, entry.path)
                if (!matchesHash(target, entry, buffer)) {
                    throw applyRecoveryFailure("cannot confirm whether a staged file was placed")
                }
                alreadyPlaced.add(entry.path)
            } else if (!matchesHash(staged, entry, buffer)) {
                throw applyRecoveryFailure("staged file changed after placement started")
            }
        }
        return alreadyPlaced
    }

    /**
     * Counts added and updated files in the same pass that rejects every destination
     * conflict, so a conflict at the last path is found before the first file moves.
     */
    private fun createApplyPlan(manifest: Manifest, manifestSha256: String, destination: File): ApplyPlan {
        val (added, updated) = validateDestinationPaths(destination, manifest)
        return ApplyPlan(manifestSha256, destination.canonicalPath, added, updated)
    }

    private fun applyFiles(
        manifest: Manifest,
        staging: File,
        destination: File,
        originalPlan: ApplyPlan,
        planFile: File,
        deleteExtras: Boolean,
        alreadyPlaced: Set<String> = emptySet(),
    ): SyncResult {
        val destinationRoot = ensureDestinationDirectory(destination)
        for (entry in manifest.entries) {
            val source = ensureStagedFile(staging, entry.path)
            val target = safeDestinationFile(destinationRoot, entry.path)
            // Only use the location whose content was verified in this execution.
            if (entry.path in alreadyPlaced) {
                val stillPlaced = Files.notExists(source.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    matchingAttributes(target, entry) != null
                if (!stillPlaced) throw applyRecoveryFailure("placed file changed before recovery: ${entry.path}")
                continue
            }
            if (matchingAttributes(source, entry) == null) {
                throw applyRecoveryFailure("staged file changed before placement: ${entry.path}")
            }
            ensureParentDirectory(target.parentFile)
            // One check of the real target, after the parent exists and right before the move.
            validateDestinationAncestors(destinationRoot, target)
            try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (error: AtomicMoveNotSupportedException) {
                throw PushWorkerException("apply_failed", "Destination does not support atomic file replacement", error)
            } catch (error: IOException) {
                throw PushWorkerException("apply_failed", error.message ?: "Could not place staged file", error)
            }
        }

        if (!deleteExtras) return SyncResult(originalPlan.added, originalPlan.updated, 0)

        val pruning = createPrunePlan(destinationRoot, manifest)
        val deleted = deleteExtraPaths(pruning, originalPlan, planFile)
        return SyncResult(originalPlan.added, originalPlan.updated, deleted)
    }

    private fun createPrunePlan(destination: File, manifest: Manifest): PrunePlan {
        // The filesystem can treat different Unicode spellings as one path. Compare the
        // identities observed after placement with the entries returned by the directory scan.
        fun key(attributes: BasicFileAttributes): Any = attributes.fileKey()
            ?: throw applyRecoveryFailure("cannot identify a destination entry before Sync")

        if (!pruneAttributes(destination).isDirectory) throw invalidDestination("destination is not a directory")
        val directories = HashSet<Any>()
        val files = HashMap<Any, Long>()
        // Parents precede children, so no lookup needs to traverse an unchecked manifest link.
        for (path in manifest.directories) {
            val attributes = pruneAttributes(File(destination, path))
            if (!attributes.isDirectory || !directories.add(key(attributes))) {
                throw applyRecoveryFailure("missing or ambiguous destination directory: $path")
            }
        }
        for (entry in manifest.entries) {
            val attributes = pruneAttributes(File(destination, entry.path))
            if (!attributes.isRegularFile || attributes.size() != entry.size ||
                files.put(key(attributes), entry.size) != null
            ) throw applyRecoveryFailure("changed or ambiguous destination file: ${entry.path}")
        }

        val matched = HashSet<Any>()
        val extraFiles = linkedMapOf<String, File>()
        val extraDirectories = ArrayList<File>()
        val entries = destinationEntriesBottomUp(destination) {
            PushWorkerException("apply_failed", "Could not list destination directory")
        }
        for (entry in entries) {
            val attributes = pruneAttributes(entry)
            val identity = key(attributes)
            when {
                identity in files -> {
                    if (!attributes.isRegularFile || attributes.size() != files[identity] || !matched.add(identity)) {
                        throw applyRecoveryFailure("changed or ambiguous file during Sync: ${entry.name}")
                    }
                }
                identity in directories -> {
                    if (!attributes.isDirectory || !matched.add(identity)) {
                        throw applyRecoveryFailure("changed or ambiguous directory during Sync: ${entry.name}")
                    }
                }
                attributes.isDirectory -> extraDirectories.add(entry)
                attributes.isRegularFile || attributes.isSymbolicLink -> extraFiles[relativePath(destination, entry)] = entry
            }
        }
        if (matched.size != files.size + directories.size) {
            throw applyRecoveryFailure("destination changed during Sync scan")
        }
        return PrunePlan(extraFiles, extraDirectories)
    }

    private fun deleteExtraPaths(plan: PrunePlan, saved: ApplyPlan, planFile: File): Int {
        // Discount files still present from the interrupted batch. Only the fresh scan
        // selects paths to delete, including extras created while the job was stopped.
        var deleted = saved.plannedDeletes - saved.pendingDeletes.count { it in plan.files }
        for (batch in plan.files.keys.chunked(PRUNE_BATCH_SIZE)) {
            val planned = Math.addExact(deleted, batch.size)
            writeApplyPlanAtomically(planFile, saved.copy(plannedDeletes = planned, pendingDeletes = batch))
            for (path in batch) {
                val entry = plan.files.getValue(path)
                if (entry.delete()) {
                    deleted++
                } else if (entry.exists()) {
                    throw PushWorkerException("apply_failed", "Could not remove an extra file")
                }
            }
        }
        // Once pruning finishes, a recreated file at the same path is a new deletion.
        if (plan.files.isNotEmpty() || saved.pendingDeletes.isNotEmpty()) {
            writeApplyPlanAtomically(planFile, saved.copy(plannedDeletes = deleted, pendingDeletes = emptyList()))
        }
        for (directory in plan.directories) {
            if (directory.isDirectory && directory.list()?.isEmpty() == true &&
                !directory.delete() && directory.exists()
            ) throw PushWorkerException("apply_failed", "Could not remove an extra directory")
        }
        return deleted
    }

    private fun parseManifest(bytes: ByteArray, expectedBlobSize: Long): Manifest {
        if (bytes.isEmpty() || bytes.size > MAX_MANIFEST_BYTES) throw invalidManifest("manifest size is invalid")
        try {
            val root = JSONObject(String(bytes, Charsets.UTF_8))
            if (strictLong(root.opt("version"), "version") != 1L) throw invalidManifest("unsupported manifest version")
            val array = root.opt("files") as? JSONArray ?: throw invalidManifest("manifest files must be an array")
            if (array.length() !in 1..MAX_MANIFEST_ENTRIES) throw invalidManifest("manifest entry count is invalid")
            val entries = ArrayList<Entry>(array.length())
            val seenFiles = HashSet<String>(array.length())
            val caseNames = HashMap<String, String>()
            val directories = LinkedHashSet<String>()
            var total = 0L
            for (index in 0 until array.length()) {
                val item = array.opt(index) as? JSONObject ?: throw invalidManifest("manifest entry is invalid")
                val path = (item.opt("path") as? String)?.replace('\\', '/')
                    ?: throw invalidManifest("manifest path is missing")
                if (path.length > MAX_PATH_LENGTH || '\u0000' in path) throw invalidManifest("manifest path is unsafe")
                val size = strictLong(item.opt("size"), "size")
                val hash = (item.opt("sha256") as? String)?.lowercase()
                    ?: throw invalidManifest("manifest file hash is missing")
                if (size < 0L || !SHA256_HEX.matches(hash)) throw invalidManifest("manifest file metadata is invalid")
                if (size == 0L && hash != EMPTY_FILE_SHA256) throw invalidManifest("empty file hash is invalid")
                if (!seenFiles.add(path)) throw invalidManifest("manifest contains duplicate paths")
                if (path in directories) throw invalidManifest("manifest contains a file/directory conflict")
                val parts = path.split('/')
                if (parts.size > MAX_PATH_DEPTH) throw invalidManifest("manifest path is unsafe")
                var prefix = ""
                for ((partIndex, part) in parts.withIndex()) {
                    if (part.isBlank() || part == "." || part == "..") throw invalidManifest("manifest path is unsafe")
                    prefix = if (prefix.isEmpty()) part else "$prefix/$part"
                    val folded = pathKey(prefix)
                    val previous = caseNames.putIfAbsent(folded, prefix)
                    if (previous != null && previous != prefix) {
                        throw invalidManifest("manifest paths differ only by letter case")
                    }
                    if (partIndex < parts.lastIndex) {
                        if (prefix in seenFiles) throw invalidManifest("manifest contains a file/directory conflict")
                        directories.add(prefix)
                    }
                }
                total = safeAdd(total, size)
                if (total > expectedBlobSize) throw invalidManifest("manifest entries exceed the data file size")
                entries.add(Entry(path, size, hash))
            }
            if (total != expectedBlobSize) throw invalidManifest("manifest sizes do not match the data file size")
            return Manifest(entries, total, directories)
        } catch (error: PushWorkerException) {
            throw error
        } catch (error: Exception) {
            throw invalidManifest("manifest JSON is invalid", error)
        }
    }

    /** Rejects destination conflicts and returns how many files are added and updated. */
    private fun validateDestinationPaths(destination: File, manifest: Manifest): Pair<Int, Int> {
        if (Files.isSymbolicLink(destination.toPath())) throw invalidDestination("destination is a symbolic link")
        if (destination.exists() && !destination.isDirectory) throw invalidDestination("destination is not a directory")
        val root = destination.canonicalFile
        var added = 0
        var updated = 0
        for (entry in manifest.entries) {
            val target = safeDestinationFile(root, entry.path)
            validateDestinationAncestors(root, target)
            when {
                Files.isSymbolicLink(target.toPath()) || target.isDirectory ->
                    throw invalidDestination("destination path conflicts with a manifest file")
                target.isFile -> updated++
                else -> added++
            }
        }
        return added to updated
    }

    private fun validateDestinationAncestors(root: File, target: File) {
        checkDestinationPath(root, target, onEscape = { throw invalidDestination("manifest path escapes destination") }) {
            validateParent(it, "destination path", ::invalidDestination)
        }
    }

    private inline fun validateParent(parent: File, label: String, invalid: (String) -> PushWorkerException) {
        if (Files.isSymbolicLink(parent.toPath())) throw invalid("$label contains a symbolic link")
        if (parent.exists() && !parent.isDirectory) throw invalid("$label has a file/directory conflict")
    }

    private fun safeDestinationFile(root: File, relative: String): File =
        safeChild(root, relative) ?: throw invalidDestination("manifest path escapes destination")

    private fun ensureParentDirectory(parent: File?) {
        if (parent == null) throw invalidDestination("destination parent is missing")
        if (!parent.exists() && !parent.mkdirs()) throw PushWorkerException("apply_failed", "Could not create destination directory")
    }

    private fun ensureDestinationDirectory(directory: File): File {
        if (Files.isSymbolicLink(directory.toPath())) throw invalidDestination("destination is a symbolic link")
        if (!directory.exists() && !directory.mkdirs()) throw PushWorkerException("apply_failed", "Could not create destination directory")
        if (!directory.isDirectory) throw invalidDestination("destination is not a directory")
        return directory.canonicalFile
    }

    private fun ensureStagedFile(staging: File, path: String): File {
        val file = safeChild(staging, path) ?: throw invalidManifest("manifest path escapes staging")
        var parent = file.parentFile ?: throw invalidManifest("staging parent is missing")
        val rootPath = staging.canonicalPath
        val parents = ArrayList<File>()
        while (true) {
            val parentPath = parent.canonicalPath
            if (parentPath == rootPath) break
            if (!parentPath.startsWith(rootPath + File.separator)) {
                throw invalidManifest("manifest path escapes staging")
            }
            validateParent(parent, "staging", ::invalidManifest)
            parents.add(parent)
            parent = parent.parentFile ?: throw invalidManifest("staging path escapes its root")
        }
        for (directory in parents.asReversed()) {
            if (!directory.exists() && !directory.mkdir()) {
                throw PushWorkerException("storage_write_failed", "Could not create staged directory")
            }
        }
        if (!file.canonicalPath.startsWith(rootPath + File.separator)) throw invalidManifest("manifest path escapes staging")
        return file
    }

    private fun safeChild(root: File, relative: String): File? {
        if (relative.startsWith('/') || '\u0000' in relative) return null
        val target = File(root, relative)
        val rootPath = root.canonicalPath
        val targetPath = target.absoluteFile.normalizePath()
        return target.takeIf { targetPath.startsWith(rootPath + File.separator) }
    }

    /**
     * Walks the staging tree once before any staged file is hashed or deleted, rejecting
     * symbolic links and any file or directory that the manifest does not name.
     */
    private fun checkStagingTree(manifest: Manifest, staging: File) {
        if (Files.isSymbolicLink(staging.toPath())) throw invalidManifest("staging contains a symbolic link")
        val expected = manifest.entries.mapTo(HashSet()) { it.path }
        fun visit(directory: File, prefix: String) {
            val children = directory.listFiles() ?: throw invalidManifest("could not list staging directory")
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) throw invalidManifest("staging contains a symbolic link")
                val relative = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    if (relative !in manifest.directories) throw invalidManifest("staging contains an unexpected directory")
                    visit(child, relative)
                } else if (relative !in expected) {
                    throw invalidManifest("staging contains an unexpected file")
                }
            }
        }
        visit(staging, "")
    }

    private fun readCachedManifest(file: File, expectedSha256: String, expectedBlobSize: Long): Manifest? {
        if (!file.isFile) return null
        if (Files.isSymbolicLink(file.toPath()) || file.length() !in 1..MAX_MANIFEST_BYTES.toLong()) {
            throw invalidManifest("cached manifest is invalid")
        }
        val bytes = file.readBytes()
        if (sha256(bytes) != expectedSha256) throw invalidManifest("cached manifest does not match the job")
        return parseManifest(bytes, expectedBlobSize)
    }

    private fun readApplyPlan(file: File, manifestSha256: String, destination: File?): ApplyPlan? {
        if (!file.exists()) return null
        if (!file.isFile || Files.isSymbolicLink(file.toPath()) || file.length() > MAX_APPLY_PLAN_BYTES) {
            throw applyRecoveryFailure("apply recovery record is invalid")
        }
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val planned = if (json.isNull("deleted")) 0 else json.getInt("deleted")
            val pending = if (planned == 0) JSONArray() else json.getJSONArray("pending_deletes")
            if (pending.length() > PRUNE_BATCH_SIZE) throw applyRecoveryFailure("invalid deletion batch")
            val plan = ApplyPlan(
                json.getString("manifest_sha256"),
                json.getString("destination"),
                json.getInt("added"),
                json.getInt("updated"),
                planned,
                List(pending.length()) { pending.getString(it) },
            )
            if (plan.manifestSha256 != manifestSha256 || plan.added < 0 || plan.updated < 0 ||
                plan.plannedDeletes < plan.pendingDeletes.size ||
                (destination != null && plan.destination != destination.canonicalPath)
            ) throw applyRecoveryFailure("apply recovery record belongs to another assignment")
            plan
        } catch (error: PushWorkerException) {
            throw error
        } catch (error: Exception) {
            throw applyRecoveryFailure("apply recovery record is invalid", error)
        }
    }

    private fun writeApplyPlanAtomically(file: File, plan: ApplyPlan) {
        val json = JSONObject().apply {
            put("manifest_sha256", plan.manifestSha256)
            put("destination", plan.destination)
            put("added", plan.added)
            put("updated", plan.updated)
            put("deleted", plan.plannedDeletes)
            put("pending_deletes", JSONArray(plan.pendingDeletes))
        }
        writeStateFile(file, json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeStateFile(file: File, bytes: ByteArray) {
        val temporary = File(file.parentFile, "${file.name}.tmp").toPath()
        try {
            // Discard an interrupted write and open a new file without following a link.
            Files.deleteIfExists(temporary)
            FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temporary, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (error: IOException) {
            throw PushWorkerException("storage_write_failed", "Could not persist ${file.name}", error)
        }
    }

    private fun matchingAttributes(file: File, entry: Entry): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            .takeIf { it.isRegularFile && it.size() == entry.size }
    } catch (_: NoSuchFileException) {
        null
    }

    private fun matchesHash(file: File, entry: Entry, buffer: ByteArray): Boolean {
        val before = matchingAttributes(file, entry) ?: return false
        if (digestFile(file, buffer).hexDigest() != entry.sha256) return false
        // A long read can finish on the old file after its path has been replaced.
        val after = matchingAttributes(file, entry) ?: return false
        return before.fileKey() == after.fileKey() && before.lastModifiedTime() == after.lastModifiedTime()
    }

    private fun digestFile(file: File, buffer: ByteArray): MessageDigest = try {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest
    } catch (error: IOException) {
        throw PushWorkerException("storage_write_failed", error.message ?: "Could not read file during Resume", error)
    }

    private fun verifyDigest(digest: MessageDigest, expected: String, path: String) {
        if (digest.hexDigest() != expected) throw artifactIdentityMismatch("file hash does not match for $path")
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").apply { update(bytes) }.hexDigest()

    private fun resetStaging(staging: File) {
        try {
            deleteOwnedTree(staging)
        } catch (error: IOException) {
            throw PushWorkerException("storage_write_failed", "Could not restart data stream", error)
        }
        ensureDirectory(staging)
    }

    private fun resetCursor(cursor: Cursor) {
        cursor.entryIndex = 0
        cursor.entryBytes = 0L
        cursor.streamOffset = 0L
        cursor.digest = MessageDigest.getInstance("SHA-256")
    }

    private fun ensureDirectory(directory: File) {
        if (Files.isSymbolicLink(directory.toPath())) throw invalidManifest("staging directory is a symbolic link")
        if (!directory.exists() && !directory.mkdirs()) throw PushWorkerException("storage_write_failed", "Could not create staging directory")
        if (!directory.isDirectory) throw invalidManifest("staging path is not a directory")
    }

    private fun isEmptyDirectory(directory: File): Boolean = directory.isDirectory && directory.list()?.isEmpty() == true

    private fun deleteStagedFile(file: File): Boolean = !file.exists() || file.delete()

    private fun relativePath(root: File, child: File): String =
        child.relativeTo(root).path.replace(File.separatorChar, '/')

    private fun pathKey(path: String): String =
        Normalizer.normalize(path, Normalizer.Form.NFC).lowercase(Locale.ROOT)

    private fun File.normalizePath(): String = try {
        canonicalPath
    } catch (_: IOException) {
        absolutePath
    }

    private fun artifactIdentityMismatch(detail: String): PushWorkerException =
        PushWorkerException("artifact_identity_mismatch", detail)

    private fun retryableDownloadFailure(detail: String): PushWorkerException = PushWorkerException(
        "download_failed", detail, recovery = PushFailureRecovery.RetryWithinDeadline,
    )

    private fun waitBeforeRetry(deadline: ArtifactDownloadDeadline, retryIndex: Int) {
        val wait = artifactRetryDelayMillis(retryIndex).coerceAtMost(deadline.remaining())
        retryDelay(wait)
        deadline.remaining()
    }

    private fun safeAdd(left: Long, right: Long): Long {
        if (right < 0L || left > Long.MAX_VALUE - right) throw invalidManifest("manifest byte count overflow")
        return left + right
    }

    private fun strictLong(value: Any?, label: String): Long = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> throw invalidManifest("manifest $label must be an integer")
    }

    private fun invalidManifest(detail: String, cause: Throwable? = null) =
        PushWorkerException("validation_failed", detail, cause)

    private fun invalidDestination(detail: String) = PushWorkerException("invalid_destination", detail)

    private fun applyRecoveryFailure(detail: String, cause: Throwable? = null) =
        PushWorkerException("apply_recovery_failed", detail, cause)
}
