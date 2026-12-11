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
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/** Receives the manifest stream directly into the job's per-file staging tree. */
internal class ManifestStreamReceiver(
    private val client: OkHttpClient,
    private val noProgressTimeoutMs: Long,
    private val monotonicMillis: () -> Long,
    private val retryDelay: (Long) -> Unit,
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
        val deleted: Int?,
    )

    private data class PrunePlan(val files: List<File>, val directories: List<File>)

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
        val manifestSha256 = command.manifestSha256?.lowercase()
            ?: throw invalidManifest("manifest hash is missing")
        val blobSize = command.artifactSize
            ?: throw invalidManifest("data file size is missing")
        val blobUrl = command.artifactUrl
        val manifestUrl = command.manifestUrl
            ?: throw invalidManifest("manifest URL is missing")
        val blobEtag = command.artifactEtag
            ?: throw invalidManifest("data file ETag is missing")
        if (command.artifactFormat != PushProtocol.CAP_PUSH_MANIFEST_V1 ||
            !isSha256(manifestSha256) || blobSize < 0L ||
            !PushProtocol.isStrongEtag(blobEtag) ||
            blobEtag != "\"$manifestSha256\""
        ) {
            throw invalidManifest("manifest stream identity is invalid")
        }

        ensureActive()
        if (Files.isSymbolicLink(work.toPath())) throw invalidManifest("job work directory is a symbolic link")
        if (!work.isDirectory) throw invalidManifest("job work directory is unavailable")
        val staging = File(work, "staging")
        val manifestFile = File(work, MANIFEST_FILE)
        val applyPlanFile = File(work, APPLY_PLAN_FILE)
        val cachedManifest = readCachedManifest(manifestFile, manifestSha256, blobSize)
        val existingPlan = readApplyPlan(applyPlanFile, manifestSha256, destination)

        // Recheck large local files before the authenticated manifest request starts
        // the server's first-blob inactivity window.
        val preparedCursor = when {
            cachedManifest == null -> null
            existingPlan != null -> {
                reconcileAppliedFiles(cachedManifest, staging, destination)
                null
            }
            else -> reconcileStaging(cachedManifest, staging)
        }

        val manifestBytes = fetchManifest(manifestUrl, manifestSha256, blobEtag)
        val manifest = cachedManifest ?: parseManifest(manifestBytes, blobSize)
        if (cachedManifest == null) {
            if (staging.exists() && !isEmptyDirectory(staging)) {
                throw invalidManifest("staging exists without its matching manifest")
            }
            ensureDirectory(staging)
            writeStateFile(manifestFile, manifestBytes)
        }

        val applyPlan = existingPlan
        if (applyPlan != null) {
            callbacks.onValidationStart()
            callbacks.onTransferComplete(blobSize)
            callbacks.onValidated()
            if (!callbacks.beforeApply()) throw applyingCheckpointFailure()
            return applyFiles(
                manifest, staging, destination, applyPlan, applyPlanFile, command.deleteExtras,
                destinationChecked = false,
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
        if (!callbacks.beforeApply()) throw applyingCheckpointFailure()

        val plan = createApplyPlan(manifest, manifestSha256, destination)
        writeApplyPlanAtomically(applyPlanFile, plan)
        return applyFiles(
            manifest, staging, destination, plan, applyPlanFile, command.deleteExtras,
            destinationChecked = true,
        )
    }

    /** Reports a cheap, identity-bound byte offset for registration and reconciliation. */
    fun validatedResumeOffset(command: PushProtocol.Command, work: File): Long {
        val expectedHash = command.manifestSha256?.lowercase() ?: return 0L
        if (command.artifactFormat != PushProtocol.CAP_PUSH_MANIFEST_V1 || !isSha256(expectedHash)) return 0L
        val manifest = try {
            readCachedManifest(File(work, MANIFEST_FILE), expectedHash, command.artifactSize ?: return 0L) ?: return 0L
        } catch (_: Exception) {
            return 0L
        }
        val plan = try {
            readApplyPlan(File(work, APPLY_PLAN_FILE), expectedHash, null, checkDestination = false)
        } catch (_: Exception) {
            return 0L
        }
        if (plan != null) return command.artifactSize ?: 0L

        val staging = File(work, "staging")
        if (!staging.isDirectory || Files.isSymbolicLink(staging.toPath())) return 0L
        val root = try { staging.canonicalFile } catch (_: IOException) { return 0L }
        var previousParent: File? = null
        var offset = 0L
        for (entry in manifest.entries) {
            val file = File(root, entry.path)
            val attributes = try {
                val parent = file.parentFile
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

    private fun fetchManifest(url: String, expectedSha256: String, expectedEtag: String): ByteArray {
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
                    when (response.code) {
                        412 -> throw httpFailure(412, "artifact_identity_mismatch", "manifest precondition failed")
                        404, 410 -> throw httpFailure(response.code, "artifact_unavailable", "manifest is unavailable")
                        408, 429 -> {
                            waitBeforeRetry(deadline, retryIndex++)
                            continue
                        }
                        in 500..599 -> {
                            waitBeforeRetry(deadline, retryIndex++)
                            continue
                        }
                        200 -> Unit
                        else -> throw httpFailure(
                            response.code,
                            "download_failed",
                            "manifest request returned HTTP ${response.code}",
                        )
                    }
                    validateResponseIdentity(response, expectedEtag)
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
        while (cursor.entryIndex < manifest.entries.size) {
            val entry = manifest.entries[cursor.entryIndex]
            if (entry.size != 0L) return
            verifyDigest(MessageDigest.getInstance("SHA-256"), entry.sha256, entry.path)
            cursor.entryIndex++
            cursor.digest = MessageDigest.getInstance("SHA-256")
        }
    }

    private fun openEntry(staging: File, entry: Entry, existingBytes: Long): FileOutputStream {
        val file = ensureStagedFile(staging, entry.path)
        if (Files.isSymbolicLink(file.toPath()) || file.length() != existingBytes ||
            (file.exists() && !file.isFile)
        ) {
            throw invalidManifest("staged file changed while receiving")
        }
        return try {
            FileOutputStream(file, existingBytes > 0L)
        } catch (error: IOException) {
            throw PushWorkerException("storage_write_failed", error.message ?: "Could not open staged file", error)
        }
    }

    private fun finishEntryOutput(output: FileOutputStream, primaryFailure: Throwable? = null) {
        finishDownloadOutput(primaryFailure, { output.flush() }, { output.fd.sync() }, { output.close() })
    }

    private fun materializeEmptyFiles(manifest: Manifest, staging: File) {
        for (entry in manifest.entries) {
            if (entry.size != 0L) continue
            ensureActive()
            val file = ensureStagedFile(staging, entry.path)
            if (file.exists()) {
                if (!file.isFile || Files.isSymbolicLink(file.toPath()) || file.length() != 0L) {
                    throw invalidManifest("empty staged file is invalid")
                }
                continue
            }
            val output = try {
                FileOutputStream(file, false)
            } catch (error: IOException) {
                throw PushWorkerException("storage_write_failed", error.message ?: "Could not create empty staged file", error)
            }
            finishEntryOutput(output)
        }
    }

    private fun reconcileStaging(manifest: Manifest, staging: File): Cursor {
        ensureDirectory(staging)
        checkStagingTree(manifest, staging)
        var offset = 0L
        var index = 0
        var partialLength = 0L
        var partialDigest = MessageDigest.getInstance("SHA-256")
        while (index < manifest.entries.size) {
            ensureActive()
            val entry = manifest.entries[index]
            val file = safeChild(staging, entry.path) ?: throw invalidManifest("unsafe staging path")
            if (entry.size == 0L) {
                if (file.exists() && (!file.isFile || file.length() != 0L || Files.isSymbolicLink(file.toPath()))) {
                    throw invalidManifest("empty staged file is invalid")
                }
                verifyDigest(MessageDigest.getInstance("SHA-256"), entry.sha256, entry.path)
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
            val digest = digestFile(file)
            if (length == entry.size) {
                if (digest.hexDigest() != entry.sha256) {
                    deleteStagedFile(file)
                    break
                }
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

    private fun reconcileAppliedFiles(manifest: Manifest, staging: File, destination: File) {
        ensureDirectory(staging)
        checkStagingTree(manifest, staging)
        for (entry in manifest.entries) {
            ensureActive()
            val staged = ensureStagedFile(staging, entry.path)
            if (staged.exists()) {
                if (!staged.isFile || Files.isSymbolicLink(staged.toPath()) ||
                    staged.length() != entry.size || digestFile(staged).hexDigest() != entry.sha256
                ) throw applyRecoveryFailure("staged file changed after placement started")
            } else {
                val target = safeDestinationFile(destination, entry.path)
                if (!target.isFile || Files.isSymbolicLink(target.toPath()) ||
                    target.length() != entry.size || digestFile(target).hexDigest() != entry.sha256
                ) throw applyRecoveryFailure("cannot confirm whether a staged file was placed")
            }
        }
    }

    /**
     * Counts added and updated files in the same pass that rejects every destination
     * conflict, so a conflict at the last path is found before the first file moves.
     */
    private fun createApplyPlan(manifest: Manifest, manifestSha256: String, destination: File): ApplyPlan {
        val (added, updated) = validateDestinationPaths(destination, manifest)
        return ApplyPlan(manifestSha256, destination.canonicalPath, added, updated, null)
    }

    private fun applyFiles(
        manifest: Manifest,
        staging: File,
        destination: File,
        originalPlan: ApplyPlan,
        planFile: File,
        deleteExtras: Boolean,
        destinationChecked: Boolean,
    ): SyncResult {
        val destinationRoot = ensureDestinationDirectory(destination)
        // A resumed placement checks again: the destination may have changed while the job was stopped.
        if (!destinationChecked) validateDestinationPaths(destinationRoot, manifest)
        for (entry in manifest.entries) {
            ensureActive()
            val source = ensureStagedFile(staging, entry.path)
            val target = safeDestinationFile(destinationRoot, entry.path)
            if (!source.exists()) {
                if (target.isFile && !Files.isSymbolicLink(target.toPath()) &&
                    target.length() == entry.size && digestFile(target).hexDigest() == entry.sha256
                ) continue
                throw applyRecoveryFailure("staged file is missing and its destination cannot be verified")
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
        val planned = originalPlan.deleted ?: pruning.files.size
        val plan = originalPlan.copy(deleted = planned)
        if (originalPlan.deleted == null) writeApplyPlanAtomically(planFile, plan)
        deleteExtraPaths(pruning)
        return SyncResult(plan.added, plan.updated, planned)
    }

    private fun createPrunePlan(destination: File, manifest: Manifest): PrunePlan {
        val files = manifest.entries.mapTo(HashSet()) { pathKey(it.path) }
        val directories = manifest.directories.mapTo(HashSet()) { pathKey(it) }
        val extraFiles = ArrayList<File>()
        val extraDirectories = ArrayList<File>()
        for (entry in destinationEntriesBottomUp(destination)) {
            ensureActive()
            val relative = pathKey(relativePath(destination, entry))
            if (Files.isSymbolicLink(entry.toPath())) {
                if (relative in directories || relative in files) {
                    throw invalidDestination("a symbolic link conflicts with a manifest path")
                }
                extraFiles.add(entry)
            } else if (entry.isFile && relative !in files) {
                extraFiles.add(entry)
            } else if (entry.isDirectory && relative !in directories) {
                extraDirectories.add(entry)
            }
        }
        return PrunePlan(extraFiles, extraDirectories)
    }

    private fun deleteExtraPaths(plan: PrunePlan) {
        for (entry in plan.files) {
            ensureActive()
            if (!entry.delete() && entry.exists()) throw PushWorkerException("apply_failed", "Could not remove an extra file")
        }
        for (directory in plan.directories) {
            ensureActive()
            if (directory.isDirectory && directory.list()?.isEmpty() == true &&
                !directory.delete() && directory.exists()
            ) throw PushWorkerException("apply_failed", "Could not remove an extra directory")
        }
    }

    private fun destinationEntriesBottomUp(root: File): List<File> {
        val entries = ArrayList<File>()
        fun visit(directory: File) {
            if (Files.isSymbolicLink(directory.toPath())) return
            val children = directory.listFiles()
                ?: throw PushWorkerException("apply_failed", "Could not list destination directory")
            for (child in children) {
                if (!Files.isSymbolicLink(child.toPath()) && child.isDirectory) visit(child)
                entries.add(child)
            }
        }
        visit(root)
        return entries
    }

    private fun parseManifest(bytes: ByteArray, expectedBlobSize: Long): Manifest {
        if (bytes.isEmpty() || bytes.size > MAX_MANIFEST_BYTES) throw invalidManifest("manifest size is invalid")
        try {
            val root = JSONObject(String(bytes, Charsets.UTF_8))
            if (strictLong(root.opt("version"), "version") != 1L) throw invalidManifest("unsupported manifest version")
            val array = root.opt("files") as? JSONArray ?: throw invalidManifest("manifest files must be an array")
            if (array.length() !in 1..MAX_MANIFEST_ENTRIES) throw invalidManifest("manifest entry count is invalid")
            val entries = ArrayList<Entry>(array.length())
            val seen = HashSet<String>(array.length())
            val kinds = HashMap<String, Boolean>()
            val caseNames = HashMap<String, String>()
            val directories = HashSet<String>()
            var total = 0L
            for (index in 0 until array.length()) {
                val item = array.opt(index) as? JSONObject ?: throw invalidManifest("manifest entry is invalid")
                val path = validatePath(item.opt("path") as? String ?: throw invalidManifest("manifest path is missing"))
                val size = strictLong(item.opt("size"), "size")
                val hash = (item.opt("sha256") as? String)?.lowercase()
                    ?: throw invalidManifest("manifest file hash is missing")
                if (size < 0L || !isSha256(hash)) throw invalidManifest("manifest file metadata is invalid")
                if (size == 0L && hash != EMPTY_FILE_SHA256) throw invalidManifest("empty file hash is invalid")
                if (!seen.add(path)) throw invalidManifest("manifest contains duplicate paths")
                val parts = path.split('/')
                var prefix = ""
                for (part in parts) {
                    prefix = if (prefix.isEmpty()) part else "$prefix/$part"
                    val folded = pathKey(prefix)
                    val previous = caseNames.putIfAbsent(folded, prefix)
                    if (previous != null && previous != prefix) {
                        throw invalidManifest("manifest paths differ only by letter case")
                    }
                }
                for (partIndex in 1 until parts.size) {
                    val ancestor = parts.take(partIndex).joinToString("/")
                    if (kinds[ancestor] == false) throw invalidManifest("manifest contains a file/directory conflict")
                    kinds[ancestor] = true
                    directories.add(ancestor)
                }
                if (kinds[path] == true) throw invalidManifest("manifest contains a file/directory conflict")
                kinds[path] = false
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

    private fun validatePath(raw: String): String {
        if (raw.isBlank() || raw.length > MAX_PATH_LENGTH || '\u0000' in raw ||
            raw.startsWith('/') || raw.startsWith('\\')
        ) throw invalidManifest("manifest path is unsafe")
        val normalized = raw.replace('\\', '/')
        val parts = normalized.split('/')
        if (parts.size > MAX_PATH_DEPTH || parts.any { it.isBlank() || it == "." || it == ".." }) {
            throw invalidManifest("manifest path is unsafe")
        }
        return normalized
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
        val rootPath = root.canonicalPath
        val targetPath = target.canonicalPath
        if (!targetPath.startsWith(rootPath + File.separator)) throw invalidDestination("manifest path escapes destination")
        var current = target.parentFile
        while (current != null && current.absolutePath != root.absolutePath) {
            if (Files.isSymbolicLink(current.toPath())) throw invalidDestination("destination path contains a symbolic link")
            if (current.exists() && !current.isDirectory) throw invalidDestination("destination path has a file/directory conflict")
            current = current.parentFile
        }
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
            if (Files.isSymbolicLink(parent.toPath())) throw invalidManifest("staging contains a symbolic link")
            if (parent.exists() && !parent.isDirectory) throw invalidManifest("staging has a file/directory conflict")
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

    private fun readApplyPlan(file: File, manifestSha256: String, destination: File?, checkDestination: Boolean = true): ApplyPlan? {
        if (!file.exists()) return null
        if (!file.isFile || Files.isSymbolicLink(file.toPath()) || file.length() > 4_096L) {
            throw applyRecoveryFailure("apply recovery record is invalid")
        }
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val plan = ApplyPlan(
                json.getString("manifest_sha256"),
                json.getString("destination"),
                json.getInt("added"),
                json.getInt("updated"),
                if (json.isNull("deleted")) null else json.getInt("deleted"),
            )
            if (plan.manifestSha256 != manifestSha256 || plan.added < 0 || plan.updated < 0 ||
                (plan.deleted != null && plan.deleted < 0) ||
                (checkDestination && destination != null && plan.destination != destination.canonicalPath)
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
            if (plan.deleted == null) put("deleted", JSONObject.NULL) else put("deleted", plan.deleted)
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

    private fun digestFile(file: File): MessageDigest {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest
    }

    private fun verifyDigest(digest: MessageDigest, expected: String, path: String) {
        if (digest.hexDigest() != expected) throw artifactIdentityMismatch("file hash does not match for $path")
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").apply { update(bytes) }.hexDigest()

    private fun resetStaging(staging: File) {
        if (staging.exists() && !staging.deleteRecursively()) throw PushWorkerException("storage_write_failed", "Could not restart data stream")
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

    private fun validateResponseIdentity(response: Response, expectedEtag: String) {
        val actualEtag = response.header("ETag")
        if (actualEtag == null || !PushProtocol.isStrongEtag(actualEtag)) {
            throw artifactIdentityMismatch("response did not provide a strong ETag")
        }
        if (actualEtag != expectedEtag) throw artifactIdentityMismatch("response ETag does not match the job")
        val encoding = response.header("Content-Encoding")?.trim()?.takeIf(String::isNotEmpty)
        if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
            throw artifactIdentityMismatch("response used non-identity content encoding")
        }
    }

    private fun artifactIdentityMismatch(detail: String): PushWorkerException =
        PushWorkerException("artifact_identity_mismatch", detail)

    private fun retryableDownloadFailure(detail: String): PushWorkerException = PushWorkerException(
        "download_failed", detail, recovery = PushFailureRecovery.RetryWithinDeadline,
    )

    private fun httpFailure(
        status: Int,
        code: String,
        detail: String,
        recovery: PushFailureRecovery = PushFailureRecovery.TerminalFailure,
    ): PushWorkerException = PushWorkerException(code, detail, recovery = recovery).also { it.httpStatus = status }

    private fun waitBeforeRetry(deadline: ArtifactDownloadDeadline, retryIndex: Int) {
        val wait = artifactRetryDelayMillis(retryIndex).coerceAtMost(deadline.remaining())
        retryDelay(wait)
        deadline.remaining()
    }

    private fun ensureActive() {
        if (Thread.currentThread().isInterrupted) throw StaleConfigurationException()
    }

    private fun safeAdd(left: Long, right: Long): Long {
        if (right < 0L || left > Long.MAX_VALUE - right) throw invalidManifest("manifest byte count overflow")
        return left + right
    }

    private fun strictLong(value: Any?, label: String): Long = when (value) {
        is Byte -> value.toLong()
        is Short -> value.toLong()
        is Int -> value.toLong()
        is Long -> value
        else -> throw invalidManifest("manifest $label must be an integer")
    }

    private fun isSha256(value: String): Boolean = SHA256_HEX.matches(value)

    private fun invalidManifest(detail: String, cause: Throwable? = null) =
        PushWorkerException("validation_failed", detail, cause)

    private fun invalidDestination(detail: String) = PushWorkerException("invalid_destination", detail)

    private fun applyRecoveryFailure(detail: String, cause: Throwable? = null) =
        PushWorkerException("apply_recovery_failed", detail, cause, PushFailureRecovery.AwaitOperatorResume)

    private fun applyingCheckpointFailure() = PushWorkerException(
        "client_persistence_unavailable",
        "Could not persist the applying phase before changing the destination",
    )
}
