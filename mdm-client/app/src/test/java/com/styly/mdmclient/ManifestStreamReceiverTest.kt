package com.styly.mdmclient

import com.styly.mdmclient.PushWorkerTestFixtures.TestHttpServer
import com.styly.mdmclient.PushWorkerTestFixtures.command
import com.styly.mdmclient.PushWorkerTestFixtures.completedResult
import com.styly.mdmclient.PushWorkerTestFixtures.interruptedOutcome
import com.styly.mdmclient.PushWorkerTestFixtures.partialHttpResponse
import com.styly.mdmclient.PushWorkerTestFixtures.response
import com.styly.mdmclient.PushWorkerTestFixtures.sha256
import com.styly.mdmclient.PushWorkerTestFixtures.worker
import com.styly.mdmclient.PushWorkerTestFixtures.workerCallbacks
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

class ManifestStreamReceiverTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `manifest dispatch through the worker verifies places and prunes only after apply permission`() {
        val content = "replacement".toByteArray()
        val manifest = manifest("dir/video" to content)
        val destination = tmp.newFolder("existing-destination")
        val target = File(destination, "dir/video").apply {
            parentFile!!.mkdirs()
            writeText("old")
        }
        val extra = File(destination, "extra").apply { writeText("preserve through verification") }
        val events = mutableListOf<String>()
        val callbacks = workerCallbacks(events, beforeApply = {
            assertEquals("old", target.readText())
            assertTrue(extra.isFile)
            events += "apply"
            true
        })
        val (result, _) = manifest.runFresh(destination, content, deleteExtras = true, callbacks = callbacks)

        assertEquals(result.detail, "success", result.status)
        assertArrayEquals(content, target.readBytes())
        assertFalse(extra.exists())
        assertEquals(1, result.updated)
        assertEquals(1, result.deleted)
        assertEquals(listOf("validation_start", "transfer", "validated", "apply"), events)
    }

    @Test
    fun `manifest with empty files completes without requesting the blob`() {
        val manifest = manifest("empty.bin" to byteArrayOf(), "nested/empty.bin" to byteArrayOf())
        val destination = tmp.newFolder("empty-manifest-destination")
        val extra = File(destination, "extra.bin").apply { writeText("remove") }
        val (result, requestCount) = manifest.runFresh(destination, deleteExtras = true)

        assertEquals("success", result.status)
        assertTrue(File(destination, "empty.bin").isFile)
        assertEquals(0L, File(destination, "empty.bin").length())
        assertTrue(File(destination, "nested/empty.bin").isFile)
        assertEquals(0L, File(destination, "nested/empty.bin").length())
        assertFalse(extra.exists())
        assertEquals(1, requestCount)
    }

    @Test
    fun `manifest with no file entries is rejected before sync pruning`() {
        val manifest = manifest()
        val destination = tmp.newFolder("empty-list-destination")
        val existing = File(destination, "keep.bin").apply { writeText("keep") }
        val (result, requestCount) = manifest.runFresh(destination, deleteExtras = true)

        assertEquals("fail", result.status)
        assertEquals("validation_failed", result.failureCode)
        assertEquals("keep", existing.readText())
        assertEquals(1, requestCount)
    }

    @Test
    fun `manifest preserves a unique decomposed Unicode path`() {
        val path = "cafe\u0301/video.bin"
        val content = "data".toByteArray()
        val manifest = manifest(path to content)
        val destination = tmp.newFolder("nfd-destination")
        val (result, _) = manifest.runFresh(destination, content)

        assertEquals(result.detail, "success", result.status)
        assertArrayEquals(content, File(destination, path).readBytes())
    }

    @Test
    fun `manifest rejects paths that alias through ancestor casing`() {
        // The second pair differs only in the folder name.
        for (alias in listOf("a/F", "a/g")) {
            val manifest = manifest("A/f" to "one".toByteArray(), alias to "two".toByteArray())
            val destination = tmp.newFolder()
            val existing = File(destination, "keep").apply { writeText("keep") }
            val (result, requestCount) = manifest.runFresh(destination, deleteExtras = true)

            assertEquals("fail", result.status)
            assertEquals("validation_failed", result.failureCode)
            assertEquals("keep", existing.readText())
            assertEquals(1, requestCount)
        }
    }

    @Test
    fun `manifest push keeps files that are not in the manifest`() {
        val content = "new".toByteArray()
        val destination = tmp.newFolder()
        val extra = File(destination, "folder/extra").apply {
            parentFile!!.mkdirs()
            writeText("keep")
        }
        val (result, _) = manifest("folder/video" to content).runFresh(destination, content)

        assertEquals(result.detail, "success", result.status)
        assertEquals(0, result.deleted)
        assertEquals("keep", extra.readText())
        assertArrayEquals(content, File(destination, "folder/video").readBytes())
    }

    @Test
    fun `manifest changes nothing at the destination without the applying checkpoint`() {
        val content = "new".toByteArray()
        val destination = tmp.newFolder()
        val target = File(destination, "video").apply { writeText("old") }
        val extra = File(destination, "extra").apply { writeText("keep") }
        val (result, _) = manifest("video" to content).runFresh(
            destination, content, deleteExtras = true, callbacks = workerCallbacks(beforeApply = { false }),
        )

        assertEquals("client_persistence_unavailable", result.failureCode)
        assertEquals("old", target.readText())
        assertEquals("keep", extra.readText())
    }

    @Test
    fun `sync reports an extra file that cannot be deleted`() {
        val content = "new".toByteArray()
        val destination = tmp.newFolder()
        val locked = File(destination, "locked").apply { mkdir() }
        File(locked, "extra").writeText("keep")
        org.junit.Assume.assumeTrue("host cannot deny deletes", locked.setWritable(false) && !locked.canWrite())
        try {
            val (result, _) = manifest("video" to content).runFresh(destination, content, deleteExtras = true)
            assertEquals("apply_failed", result.failureCode)
            assertArrayEquals(content, File(destination, "video").readBytes())
        } finally {
            assertTrue(locked.setWritable(true))
        }
    }

    @Test
    fun `unreadable metadata keeps staged bytes for manual resume`() {
        val content = "content".toByteArray()
        val manifest = manifest("video" to content)
        val work = tmp.newFolder()
        val destination = tmp.newFolder()
        TestHttpServer(listOf(manifest.response, partialHttpResponse(content, 3, manifest.etag))).use { server ->
            val command = manifest.commandFor(server.url)
            manifest.seedDownload(work, command)
            File(work, "staging/video").writeBytes(content.copyOfRange(0, 3))
            val receiver = worker(work, { destination })

            val failed = withReadsDenied(File(work, "metadata.json")) {
                assertEquals(0L, receiver.validatedResumeOffset(command))
                receiver.execute(command, workerCallbacks()).interruptedOutcome()
            }
            assertEquals("storage_write_failed", failed.reason)
            assertEquals(3L, receiver.validatedResumeOffset(command))

            val resumed = receiver.execute(command, workerCallbacks()).completedResult()
            assertEquals(resumed.detail, "success", resumed.status)
            assertArrayEquals(content, File(destination, "video").readBytes())
            assertEquals(2, server.requests.size)
            assertTrue(server.requests.last().contains("Range: bytes=3-"))
        }
    }

    @Test
    fun `manifest rejects unsafe paths and file directory conflicts in either order before receipt`() {
        val cases = listOf(
            "a" to "a/b", "a/b" to "a", "a/b" to "a\\b", "a/b" to "a/b",
            "ok" to "/absolute", "ok" to "\\root", "ok" to "", "ok" to "a/",
            "ok" to "a/../b", "ok" to "a//b", "ok" to "a/./b", "ok" to ("a/".repeat(128) + "b"),
        )
        for ((index, paths) in cases.withIndex()) {
            val manifest = manifest(paths.first to byteArrayOf(1), paths.second to byteArrayOf(2))
            val destination = tmp.newFolder("path-target-$index")
            val (result, requestCount) = manifest.runFresh(destination)
            assertEquals(paths.toString(), "validation_failed", result.failureCode)
            assertEquals(1, requestCount)
        }
    }

    @Test
    fun `manifest rejects weak or changed ETags and encoded responses before reading the blob`() {
        val manifest = manifest("a" to byteArrayOf(1))
        val etag = manifest.etag
        val headers = listOf("ETag: W/$etag", "ETag: \"other\"", "ETag: $etag\r\nContent-Encoding: gzip")
        for ((index, header) in headers.withIndex()) {
            val reply = response("HTTP/1.1 200 OK\r\nContent-Length: ${manifest.bytes.size}\r\n$header", manifest.bytes)
            TestHttpServer(listOf(reply)).use { server ->
                val destination = tmp.newFolder("identity-target-$index")
                val result = worker(tmp.newFolder("identity-work-$index"), { destination })
                    .execute(manifest.commandFor(server.url), workerCallbacks()).completedResult()
                assertEquals(header, "artifact_identity_mismatch", result.failureCode)
                assertEquals(1, server.requests.size)
            }
        }
    }

    @Test
    fun `manifest resume retains the staged prefix when status or headers are inconclusive`() {
        val data = "video".toByteArray()
        val manifest = manifest("movie" to data)
        val tag = manifest.etag
        val headers = listOf(
            "403 Forbidden", "200 OK", "200 OK\r\nETag: W/$tag",
            "200 OK\r\nETag: $tag\r\nContent-Encoding: gzip",
        )
        for (header in headers) {
            val replies = listOf(
                response("HTTP/1.1 $header\r\nContent-Length: 0"),
                manifest.response,
                partialHttpResponse(data, 2, tag),
            )
            TestHttpServer(replies).use { server ->
                val work = tmp.newFolder()
                val destination = tmp.newFolder()
                val command = manifest.commandFor(server.url)
                manifest.seedDownload(work, command)
                val partial = File(work, "staging/movie").apply { writeText("vi") }
                val receiver = worker(work, { destination }, retryDelay = { error("Unexpected automatic retry") })

                val outcome = receiver.execute(command, workerCallbacks()).interruptedOutcome()
                assertEquals(header, "download_interrupted", outcome.reason)
                assertEquals("vi", partial.readText())
                assertEquals(1, server.requests.size)
                val result = receiver.execute(command, workerCallbacks()).completedResult()
                assertEquals(result.detail, "success", result.status)
                assertTrue(server.requests.last().contains("Range: bytes=2-"))
                assertArrayEquals(data, File(destination, "movie").readBytes())
            }
        }
    }

    @Test
    fun `placement resume keeps the plan on an invalid manifest response even without the cache`() {
        val work = tmp.newFolder()
        val destination = tmp.newFolder()
        val manifest = manifest("empty" to byteArrayOf())
        val extra = File(destination, "extra").apply { writeText("keep") }
        File(destination, "empty").createNewFile()
        val missingEtag = response("HTTP/1.1 200 OK\r\nContent-Length: 0")
        TestHttpServer(listOf(missingEtag, manifest.response)).use { server ->
            val command = manifest.commandFor(server.url, deleteExtras = true)
            manifest.seedPlacement(work, command, destination)
            assertTrue(File(work, "manifest.json").delete())
            val receiver = worker(work, { destination })
            val outcome = receiver.execute(command, workerCallbacks()).interruptedOutcome()
            assertEquals("download_interrupted", outcome.reason)
            assertTrue(File(work, "manifest-apply.json").isFile)
            assertEquals("keep", extra.readText())

            val result = receiver.execute(command, workerCallbacks()).completedResult()
            assertEquals(result.detail, "success", result.status)
            assertFalse(extra.exists())
        }
    }

    @Test
    fun `manifest resume fails on definitive identity errors or unavailable artifacts`() {
        val manifest = manifest("movie" to "video".toByteArray())
        val replies = listOf(
            response("HTTP/1.1 404 Not Found\r\nContent-Length: 0") to "artifact_unavailable",
            response("HTTP/1.1 410 Gone\r\nContent-Length: 0") to "artifact_unavailable",
            response("HTTP/1.1 412 Precondition Failed\r\nContent-Length: 0") to "artifact_identity_mismatch",
            successfulHttpResponse(manifest.bytes, "\"other\"") to "artifact_identity_mismatch",
            successfulHttpResponse("changed".toByteArray(), manifest.etag) to "artifact_identity_mismatch",
        )
        for ((reply, expected) in replies) {
            TestHttpServer(listOf(reply)).use { server ->
                val work = tmp.newFolder()
                val destination = tmp.newFolder()
                val command = manifest.commandFor(server.url)
                manifest.seedDownload(work, command)
                File(work, "staging/movie").writeText("vi")
                val result = worker(work, { destination }).execute(command, workerCallbacks()).completedResult()
                assertEquals(expected, result.failureCode)
                assertFalse(File(destination, "movie").exists())
            }
        }
    }

    @Test
    fun `manifest sync removes differently spelled extras only when they are separate entries`() {
        val content = "new content".toByteArray()
        val manifest = manifest("photos/video" to content)
        val destination = tmp.newFolder("case-alias-destination")
        val extra = File(destination, "Photos/old.txt").apply {
            parentFile!!.mkdirs()
            writeText("remove")
        }
        val previous = File(destination, "Photos/video").apply { writeText("old content") }
        val target = File(destination, "photos/video")
        val sharedName = target.exists()
        val (result, _) = manifest.runFresh(destination, content, deleteExtras = true)

        assertEquals("success", result.status)
        assertArrayEquals(content, target.readBytes())
        assertFalse(extra.exists())
        assertEquals(if (sharedName) 1 else 2, result.deleted)
        assertEquals(sharedName, previous.exists())
        assertEquals(sharedName, previous.parentFile!!.exists())
    }

    private fun readAttributes(file: File): BasicFileAttributes =
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    private fun syncWithAttributes(destination: File, attributes: (File) -> BasicFileAttributes): SyncResult {
        val bytes = "payload".toByteArray()
        val manifest = manifest("STRASSE/keep" to bytes)
        val receiver = ManifestStreamReceiver(
            okhttp3.OkHttpClient(), 5_000, { System.nanoTime() / 1_000_000 }, { Thread.sleep(it) },
            ::FileOutputStream, attributes,
        )
        return manifest.server(bytes).use { server ->
            receiver.execute(
                manifest.commandFor(server.url, deleteExtras = true), tmp.newFolder(), destination, workerCallbacks(),
            )
        }
    }

    @Test
    fun `sync protects Unicode aliases even when lowercase keys differ`() {
        val destination = tmp.newFolder().canonicalFile
        val requested = File(destination, "STRASSE")
        val listed = File(destination, "Straße")
        val extra = File(destination, "extra").apply { writeText("remove") }
        val result = syncWithAttributes(destination) { file ->
            // Simulate a directory that retains its original spelling when listed.
            // Use an intermediate name even on a host that aliases the two spellings.
            if (file == destination) {
                val intermediate = File(destination, "temp")
                Files.move(requested.toPath(), intermediate.toPath())
                Files.move(intermediate.toPath(), listed.toPath())
            }
            val path = file.relativeTo(destination).path.replace("STRASSE", "Straße")
            readAttributes(File(destination, path))
        }

        assertEquals("payload", File(listed, "keep").readText())
        assertEquals(1, result.deleted)
        assertFalse(extra.exists())
    }

    @Test
    fun `sync keeps extras when a destination identity is missing ambiguous or changes during the scan`() {
        for (change in listOf("no-directory-key", "no-file-key", "no-extra-key", "replaced", "short", "duplicate")) {
            val destination = tmp.newFolder().canonicalFile
            val extra = File(destination, "extra").apply { writeText("another") }
            var reads = 0
            val error = assertThrows(PushWorkerException::class.java) {
                syncWithAttributes(destination) { file ->
                    val original = readAttributes(file)
                    if (file.name == "keep") reads++
                    val scanningFile = file.name == "keep" && reads == 2
                    object : BasicFileAttributes by original {
                        override fun fileKey(): Any? = when {
                            change == "no-directory-key" && file.name == "STRASSE" -> null
                            change == "no-file-key" && file.name == "keep" -> null
                            change == "no-extra-key" && file == extra -> null
                            change == "replaced" && scanningFile -> Any()
                            change == "duplicate" && file == extra ->
                                readAttributes(File(destination, "STRASSE/keep")).fileKey()
                            else -> original.fileKey()
                        }
                        override fun size() = if (change == "short" && scanningFile) 0L else original.size()
                    }
                }
            }
            assertEquals(change, "apply_recovery_failed", error.code)
            assertEquals(change, "another", extra.readText())
            assertEquals(change, "payload", File(destination, "STRASSE/keep").readText())
        }
    }

    @Test
    fun `sync rejects a directory replaced by a link after placement before reading its children`() {
        val destination = tmp.newFolder().canonicalFile
        val extra = File(destination, "extra").apply { writeText("keep") }
        val outside = tmp.newFolder().canonicalFile
        val directory = File(destination, "STRASSE")
        val error = assertThrows(PushWorkerException::class.java) {
            syncWithAttributes(destination) { file ->
                if (file == directory) {
                    Files.move(directory.toPath(), File(outside, "placed").toPath())
                    Files.createSymbolicLink(directory.toPath(), File(outside, "placed").toPath())
                }
                assertFalse("unexpected lookup through link", file.parentFile == directory)
                readAttributes(file)
            }
        }
        assertEquals("apply_recovery_failed", error.code)
        assertEquals("keep", extra.readText())
        assertEquals("payload", File(outside, "placed/keep").readText())
    }

    @Test
    fun `ZIP and manifest reject parent links even when they stay inside the destination`() {
        val destination = tmp.newFolder("linked-destination")
        val real = File(destination, "real").apply { mkdir() }
        Files.createSymbolicLink(File(destination, "link").toPath(), real.toPath())
        val staging = tmp.newFolder("zip-staging")
        File(staging, "link").mkdir()
        File(staging, "link/file").writeText("payload")

        val error = assertThrows(IllegalStateException::class.java) {
            BundleSync.apply(staging, destination, deleteExtras = false)
        }
        assertTrue(error.message.orEmpty().startsWith("invalid_destination:"))

        val manifest = manifest("link/file" to byteArrayOf())
        val (result, _) = manifest.runFresh(destination)
        assertEquals("invalid_destination", result.failureCode)
        assertFalse(File(real, "file").exists())
    }

    @Test
    fun `first placement rejects a conflict at the last path before changing the first file`() {
        val first = "first".toByteArray()
        val last = "last".toByteArray()
        val manifest = manifest("a.bin" to first, "z/last.bin" to last)
        for (conflict in listOf("directory-at-target", "file-at-parent")) {
            val destination = tmp.newFolder("last-conflict-$conflict")
            val existing = File(destination, "a.bin").apply { writeText("old") }
            if (conflict == "directory-at-target") {
                File(destination, "z/last.bin").mkdirs()
            } else {
                File(destination, "z").writeText("blocks the parent directory")
            }
            val events = mutableListOf<String>()
            val (result, _) = manifest.runFresh(destination, first + last, callbacks = workerCallbacks(events))

            assertEquals(conflict, "invalid_destination", result.failureCode)
            assertFalse(conflict, "before_apply" in events)
            assertEquals(conflict, "old", existing.readText())
            if (conflict == "directory-at-target") {
                assertTrue(File(destination, "z/last.bin").isDirectory)
            } else {
                assertEquals("blocks the parent directory", File(destination, "z").readText())
            }
        }
    }

    @Test
    fun `manifest request retries after an interrupted response body`() {
        val content = "blob".toByteArray()
        val manifest = manifest("video" to content)
        val truncatedManifest = response(
            "HTTP/1.1 200 OK\r\nContent-Length: ${manifest.bytes.size + 10}\r\nETag: ${manifest.etag}",
            manifest.bytes,
        )
        var retries = 0
        val destination = File(tmp.root, "retry-manifest-destination")
        TestHttpServer(listOf(truncatedManifest, manifest.response, manifest.blobResponse(content))).use { server ->
            val command = manifest.commandFor(server.url)
            val result = worker(
                tmp.newFolder("retry-manifest-work"),
                destinationProvider = { destination },
                retryDelay = { retries++ },
            )
                .execute(command, workerCallbacks()).completedResult()

            assertEquals(result.detail, "success", result.status)
            assertEquals(1, retries)
            assertArrayEquals(content, File(destination, "video").readBytes())
            assertEquals(3, server.requests.size)
        }
    }

    @Test
    fun `manifest request retries after a temporary server read error`() {
        val content = "blob".toByteArray()
        val manifest = manifest("video" to content)
        val busy = response("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0")
        val retries = mutableListOf<Long>()
        val destination = tmp.newFolder()
        val responses = listOf(busy, busy, manifest.response, busy, manifest.blobResponse(content))
        TestHttpServer(responses).use { server ->
            val result = worker(tmp.newFolder(), { destination }, retryDelay = { retries += it })
                .execute(manifest.commandFor(server.url), workerCallbacks()).completedResult()

            assertEquals(result.detail, "success", result.status)
            assertEquals(listOf(1_000L, 2_000L, 1_000L), retries)
            assertArrayEquals(content, File(destination, "video").readBytes())
        }
    }

    @Test
    fun `a connection lost after the last verified byte needs no further request`() {
        val content = "blob".toByteArray()
        val manifest = manifest("video" to content, "empty" to byteArrayOf())
        // The chunked body holds every byte but never sends its final chunk.
        val unfinished = response(
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nETag: ${manifest.etag}",
            "4\r\nblob\r\n".toByteArray(),
        )
        val destination = tmp.newFolder()
        TestHttpServer(listOf(manifest.response, unfinished)).use { server ->
            val result = worker(tmp.newFolder(), { destination }, retryDelay = { error("unexpected retry") })
                .execute(manifest.commandFor(server.url), workerCallbacks()).completedResult()

            assertEquals(result.detail, "success", result.status)
            assertArrayEquals(content, File(destination, "video").readBytes())
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun `unreadable resume files keep the download or placement for manual resume`() {
        val content = "content".toByteArray()
        val manifest = manifest("video" to content)
        for (name in listOf("manifest.json", "manifest-apply.json")) {
            val work = tmp.newFolder()
            val destination = tmp.newFolder()
            val placing = name == "manifest-apply.json"
            val replies = if (placing) listOf(manifest.response)
                else listOf(manifest.response, partialHttpResponse(content, 3, manifest.etag))
            TestHttpServer(replies).use { server ->
                val command = manifest.commandFor(server.url)
                if (placing) manifest.seedPlacement(work, command, destination) else manifest.seedDownload(work, command)
                File(work, "staging/video").writeBytes(if (placing) content else content.copyOfRange(0, 3))
                val receiver = worker(work, { destination })

                val failed = withReadsDenied(File(work, name)) {
                    receiver.execute(command, workerCallbacks()).interruptedOutcome()
                }
                assertEquals(name, "storage_write_failed", failed.reason)

                val resumed = receiver.execute(command, workerCallbacks()).completedResult()
                assertEquals(resumed.detail, "success", resumed.status)
                assertArrayEquals(content, File(destination, "video").readBytes())
                assertEquals(replies.size, server.requests.size)
            }
        }
    }

    @Test
    fun `a write failure keeps staged bytes even when the metadata cannot be read afterwards`() {
        val content = "content".toByteArray()
        val manifest = manifest("video" to content)
        val work = tmp.newFolder()
        val metadata = File(work, "metadata.json")
        var failing = true
        val receiver = PushFilesWorker(
            hasExternalStorageAccess = { true },
            attemptDirectoryProvider = { work },
            destinationProvider = { tmp.root },
            storageOutputFactory = { file, append ->
                if (failing) {
                    org.junit.Assume.assumeTrue("host cannot deny reads", metadata.setReadable(false, false) && !metadata.canRead())
                    throw java.io.IOException("Too many open files")
                }
                FileOutputStream(file, append)
            },
        )
        val part = partialHttpResponse(content, 3, manifest.etag)
        TestHttpServer(listOf(manifest.response, part, manifest.response, part)).use { server ->
            val command = manifest.commandFor(server.url)
            manifest.seedDownload(work, command)
            File(work, "staging/video").writeBytes(content.copyOfRange(0, 3))
            try {
                assertEquals("storage_write_failed", receiver.execute(command, workerCallbacks()).interruptedOutcome().reason)
            } finally {
                assertTrue(metadata.setReadable(true))
            }
            failing = false
            val resumed = receiver.execute(command, workerCallbacks()).completedResult()
            assertEquals(resumed.detail, "success", resumed.status)
            assertTrue(server.requests.last().contains("Range: bytes=3-"))
        }
    }

    @Test
    fun `manifest push treats queued 503 as a transient failure inside the idle deadline`() {
        val content = "blob".toByteArray()
        val manifest = manifest("video" to content)
        var now = 0L
        val retries = mutableListOf<Long>()
        TestHttpServer(
            listOf(
                manifest.response,
                response(
                    "HTTP/1.1 503 Service Unavailable\r\nX-MDM-Transfer-Status: queued\r\n" +
                        "Retry-After: 10\r\nContent-Length: 0",
                ),
            ),
        ).use { server ->
            val command = manifest.commandFor(server.url)
            val execution = worker(
                tmp.newFolder("queued-manifest-work"),
                destinationProvider = { tmp.newFolder("queued-manifest-destination") },
                retryDelay = { delay -> retries += delay; now += delay },
                monotonicMillis = { now },
                noProgressTimeoutMs = 1_000L,
            ).execute(command, workerCallbacks())

            assertEquals("download_interrupted", execution.interruptedOutcome().reason)
            assertEquals("download_failed", execution.interruptedOutcome().failureCode)
            assertEquals(listOf(1_000L), retries)
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun `revoked lease on manifest request preserves the job for manual resume`() {
        val hash = "a".repeat(64)
        var retries = 0
        val work = tmp.newFolder("revoked-manifest-work")
        val manifest = manifest("video" to "x".toByteArray())
        TestHttpServer(
            listOf(response("HTTP/1.1 409 Conflict\r\nX-Push-Lease-Status: revoked\r\nContent-Length: 0")),
        ).use { server ->
            val command = manifest.commandFor(server.url, expectedHash = hash)
            val execution = worker(
                work,
                destinationProvider = { File(tmp.root, "revoked-manifest-destination") },
                retryDelay = { retries++ },
            ).execute(command, workerCallbacks())

            val outcome = execution.interruptedOutcome()
            assertEquals("server_lease_revoked", outcome.reason)
            assertEquals("push_lease_revoked", outcome.failureCode)
            assertEquals(0, retries)
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun `manifest resume continues from a file boundary and from inside a file`() {
        val first = "first".toByteArray()
        val second = "second".toByteArray()
        val third = "third".toByteArray()
        val stream = first + second + third
        val manifest = manifest("first" to first, "second" to second, "third" to third)
        val cases = listOf(
            "between-files" to first.size,
            "inside-file" to first.size + 2,
        )
        for ((name, offset) in cases) {
            val work = File(tmp.root, "resume-$name")
            val destination = File(tmp.root, "resume-destination-$name")
            val command = manifest.commandFor("http://unused")
            manifest.seedDownload(work, command)
            File(work, "staging/first").writeBytes(first)
            if (name == "inside-file") File(work, "staging/second").writeBytes(second.copyOfRange(0, 2))
            val partial = partialHttpResponse(stream, offset, manifest.etag)
            TestHttpServer(listOf(manifest.response, partial)).use { server ->
                val result = worker(work, { destination }, retryDelay = {})
                    .execute(command.withManifestUrls(server), workerCallbacks()).completedResult()

                assertEquals(result.detail, "success", result.status)
                assertTrue(server.requests.last().contains("Range: bytes=$offset-"))
                assertArrayEquals(first, File(destination, "first").readBytes())
                assertArrayEquals(second, File(destination, "second").readBytes())
                assertArrayEquals(third, File(destination, "third").readBytes())
            }
        }
    }

    @Test
    fun `manifest restart after an ignored range never follows a new staging symlink`() {
        val destination = tmp.newFolder("restart-destination")
        val outside = tmp.newFolder("outside")
        val sentinel = File(outside, "keep.txt").apply { writeText("keep") }
        val result = restartManifestAfterIgnoredRange(destination) { work ->
            Files.createSymbolicLink(File(work, "staging/link").toPath(), outside.toPath())
        }
        assertEquals(result.detail, "success", result.status)
        assertEquals("keep", sentinel.readText())
        assertEquals("payload", File(destination, "file").readText())
    }

    @Test
    fun `manifest restart reports local reset failure without another network retry`() {
        val destination = tmp.newFolder("restart-blocked-destination")
        val result = restartManifestAfterIgnoredRange(destination) { work ->
            Files.move(work.toPath(), File(tmp.root, "saved-work").toPath())
            work.writeText("not a directory")
        }
        assertEquals("storage_write_failed", result.failureCode)
        assertFalse(File(destination, "file").exists())
    }

    private fun restartManifestAfterIgnoredRange(destination: File, beforeReset: (File) -> Unit): PushProtocol.Result {
        val data = "payload".toByteArray()
        val manifest = manifest("file" to data)
        val work = tmp.newFolder("restart-work")
        val responses = listOf(
            manifest.response,
            response("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0"),
            manifest.blobResponse(data),
        )
        TestHttpServer(responses).use { server ->
            val command = manifest.commandFor(server.url)
            manifest.seedDownload(work, command)
            File(work, "staging/file").writeText("pay")
            var retries = 0
            val result = worker(work, { destination }, retryDelay = {
                // Change the tree after reconciliation, before the server ignores the Range.
                assertEquals(1, ++retries)
                beforeReset(work)
            }).execute(command, workerCallbacks()).completedResult()
            assertEquals(1, retries)
            assertTrue(server.requests.last().contains("Range: bytes=3-"))
            return result
        }
    }

    @Test
    fun `manifest resume accepts ranges that end early at or inside a file`() {
        val first = "first".toByteArray() // stream bytes 0-4
        val second = "second".toByteArray() // stream bytes 5-10
        val third = "third".toByteArray() // stream bytes 11-15
        val stream = first + second + third
        val manifest = manifest("first" to first, "second" to second, "third" to third)
        val work = File(tmp.root, "split-range-work")
        val destination = File(tmp.root, "split-range-destination")
        val command = manifest.commandFor("http://unused")
        manifest.seedDownload(work, command)
        File(work, "staging/first").writeBytes(first.copyOfRange(0, 2))
        fun range(start: Int, end: Int) = partialHttpResponse(stream, start, manifest.etag, end)
        var retries = 0
        TestHttpServer(
            listOf(manifest.response, range(2, 4), range(5, 7), range(8, stream.lastIndex)),
        ).use { server ->
            val result = worker(work, destinationProvider = { destination }, retryDelay = { retries++ })
                .execute(command.withManifestUrls(server), workerCallbacks()).completedResult()

            assertEquals(result.detail, "success", result.status)
            assertEquals(0, retries)
            assertEquals(
                listOf("Range: bytes=2-", "Range: bytes=5-", "Range: bytes=8-"),
                server.requests.drop(1).map { request -> request.lines().single { it.startsWith("Range:") } },
            )
            assertArrayEquals(first, File(destination, "first").readBytes())
            assertArrayEquals(second, File(destination, "second").readBytes())
            assertArrayEquals(third, File(destination, "third").readBytes())
        }
    }

    @Test
    fun `manifest resume rejects invalid ranges and keeps staged bytes for manual resume`() {
        val content = "content".toByteArray()
        val manifest = manifest("video" to content)
        val suffix = content.copyOfRange(2, content.size)
        val cases = listOf(
            Triple("wrong-start", "bytes 3-${content.lastIndex}/${content.size}", content.copyOfRange(3, content.size)),
            Triple("past-the-end", "bytes 2-${content.size}/${content.size}", suffix + byteArrayOf(0)),
            Triple("length-mismatch", "bytes 2-${content.lastIndex}/${content.size}", suffix.copyOfRange(1, suffix.size)),
        )
        for ((name, contentRange, body) in cases) {
            val work = File(tmp.root, "invalid-range-$name")
            val command = manifest.commandFor("http://unused")
            manifest.seedDownload(work, command)
            File(work, "staging/video").writeBytes(content.copyOfRange(0, 2))
            var retries = 0
            val invalid = response(
                "HTTP/1.1 206 Partial Content\r\nContent-Length: ${body.size}\r\n" +
                    "Content-Range: $contentRange\r\nETag: ${manifest.etag}",
                body,
            )
            TestHttpServer(listOf(manifest.response, invalid)).use { server ->
                val outcome = worker(
                    work,
                    destinationProvider = { File(tmp.root, "invalid-range-destination-$name") },
                    retryDelay = { retries++ },
                ).execute(command.withManifestUrls(server), workerCallbacks()).interruptedOutcome()

                assertEquals(name, "download_interrupted", outcome.reason)
                assertEquals(name, "download_failed", outcome.failureCode)
                assertEquals(name, 0, retries)
                assertArrayEquals(name, content.copyOfRange(0, 2), File(work, "staging/video").readBytes())
            }
        }
    }

    @Test
    fun `manifest resume rejects an unexpected staged path before touching staged files`() {
        val first = "first".toByteArray()
        val second = "second".toByteArray()
        val manifest = manifest("first" to first, "second" to second)
        val work = File(tmp.root, "unexpected-staging-work")
        val command = manifest.commandFor("http://unused")
        manifest.seedDownload(work, command)
        // Same size with different content: reconciliation would delete it after hashing.
        File(work, "staging/first").writeText("wrong")
        File(work, "staging/unexpected").writeText("not in the manifest")
        manifest.server().use { server ->
            val result = worker(work, destinationProvider = { File(tmp.root, "unexpected-staging-destination") })
                .execute(command.withManifestUrls(server), workerCallbacks()).completedResult()

            assertEquals("fail", result.status)
            assertEquals("validation_failed", result.failureCode)
            assertEquals("wrong", File(work, "staging/first").readText())
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test
    fun `manifest placement recovery preserves the prune plan and existing extras until apply`() {
        val first = "new first".toByteArray()
        val second = "new second".toByteArray()
        val manifest = manifest("first" to first, "second" to second)
        val destination = tmp.newFolder("apply-recovery-destination")
        val firstTarget = File(destination, "first").apply { writeBytes(first) }
        val secondTarget = File(destination, "second").apply { writeText("old second") }
        val extra = File(destination, "extra").apply { writeText("keep until apply") }
        val work = File(tmp.root, "apply-recovery-work")
        val command = manifest.commandFor("http://unused", deleteExtras = true)
        manifest.seedPlacement(work, command, destination) {
            put("updated", 1)
            put("deleted", JSONObject.NULL)
        }
        File(work, "staging/second").writeBytes(second)
        manifest.server().use { server ->
            val events = mutableListOf<String>()
            val result = worker(work, destinationProvider = { destination })
                .execute(
                    command.withManifestUrls(server),
                    workerCallbacks(events, beforeApply = {
                        assertTrue(firstTarget.isFile)
                        assertEquals("old second", secondTarget.readText())
                        assertTrue(extra.isFile)
                        events += "apply"
                        true
                    }),
                ).completedResult()

            assertEquals(result.detail, "success", result.status)
            assertArrayEquals(first, firstTarget.readBytes())
            assertArrayEquals(second, secondTarget.readBytes())
            assertFalse(extra.exists())
            assertEquals(1, result.added)
            assertEquals(1, result.updated)
            assertEquals(1, result.deleted)
            assertEquals(listOf("validation_start", "transfer", "validated", "apply"), events)
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun `resumed sync counts prior deletions and new extras without counting remaining files twice`() {
        val bytes = "verified".toByteArray()
        val manifest = manifest("placed" to bytes)
        val destination = tmp.newFolder("prune-resume-destination")
        val placed = File(destination, "placed").apply { writeBytes(bytes) }
        val work = tmp.newFolder("prune-resume-work")
        TestHttpServer(List(2) { manifest.response }).use { server ->
            val command = manifest.commandFor(server.url, deleteExtras = true)
            // A was removed before interruption, B remains and C appeared while stopped.
            manifest.seedPlacement(work, command, destination) {
                put("deleted", 2)
                put("pending_deletes", JSONArray(listOf("A", "B")))
            }
            File(destination, "B").writeText("old")
            File(destination, "C").writeText("new")

            // A second restart after pruning must preserve the same total.
            repeat(2) {
                val result = worker(work, destinationProvider = { destination })
                    .execute(command, workerCallbacks()).completedResult()
                assertEquals(result.detail, "success", result.status)
                assertEquals(3, result.deleted)
                assertEquals(listOf("placed"), destination.list()!!.toList())
                assertArrayEquals(bytes, placed.readBytes())
            }
        }
    }

    @Test
    fun `resumed sync counts a recreated path again after the last deletion batch finishes`() {
        val manifest = manifest("placed" to byteArrayOf())
        val destination = tmp.newFolder("prune-batch-destination")
        val work = tmp.newFolder("prune-batch-work")
        val extras = List(257) { File(destination, "extra-$it").apply { writeText("old") } }
        TestHttpServer(List(2) { manifest.response }).use { server ->
            val command = manifest.commandFor(server.url, deleteExtras = true)
            fun runSync() = worker(work, destinationProvider = { destination })
                .execute(command, workerCallbacks()).completedResult()

            val first = runSync()
            assertEquals(first.detail, "success", first.status)
            assertEquals(extras.size, first.deleted)
            assertEquals(listOf("placed"), destination.list()!!.toList())

            // The client stopped before reporting success. New files reused the old paths.
            extras.forEach { it.writeText("new") }
            val resumed = runSync()
            assertEquals(resumed.detail, "success", resumed.status)
            assertEquals(2 * extras.size, resumed.deleted)
            assertEquals(listOf("placed"), destination.list()!!.toList())
        }
    }

    @Test
    fun `resumed placement rechecks destination conflicts that appeared while it was stopped`() {
        val first = "first".toByteArray()
        val last = "last".toByteArray()
        val manifest = manifest("a.bin" to first, "z/last.bin" to last)
        val destination = tmp.newFolder("resume-conflict-destination")
        val existing = File(destination, "a.bin").apply { writeText("old") }
        val work = File(tmp.root, "resume-conflict-work")
        val command = manifest.commandFor("http://unused")
        manifest.seedPlacement(work, command, destination) { put("updated", 1) }
        File(work, "staging/a.bin").writeBytes(first)
        File(work, "staging/z").mkdirs()
        File(work, "staging/z/last.bin").writeBytes(last)
        File(destination, "z").writeText("appeared while stopped")
        manifest.server().use { server ->
            val events = mutableListOf<String>()
            val result = worker(work, { destination })
                .execute(command.withManifestUrls(server), workerCallbacks(events)).completedResult()

            assertEquals("invalid_destination", result.failureCode)
            assertFalse("before_apply" in events)
            assertEquals("old", existing.readText())
            assertEquals("appeared while stopped", File(destination, "z").readText())
        }
    }

    @Test
    fun `manifest resume waits for a successful disk sync even if all bytes match`() {
        val data = "first".toByteArray()
        val manifest = manifest("data" to data, "empty" to byteArrayOf())
        for (failedEntry in listOf("data", "empty")) {
            val work = tmp.newFolder("sync-failure-$failedEntry")
            val destination = tmp.newFolder("sync-target-$failedEntry")
            val target = File(destination, "data").apply { writeText("old") }
            val extra = File(destination, "extra").apply { writeText("keep") }
            val staged = File(work.canonicalFile, "staging/$failedEntry")
            var attempts = 0
            val receiver = PushFilesWorker(
                hasExternalStorageAccess = { true },
                attemptDirectoryProvider = { work },
                destinationProvider = { destination },
                storageOutputFactory = { file, append ->
                    if (file != staged) FileOutputStream(file, append)
                    else object : FileOutputStream(file, append) {
                        override fun flush() {
                            super.flush()
                            // Close the real descriptor before sync on the first two attempts.
                            if (++attempts <= 2) super.close()
                        }
                    }
                },
            )
            val replies = listOf(manifest.response, manifest.blobResponse(data), manifest.response, manifest.response)
            TestHttpServer(replies).use { server ->
                val command = manifest.commandFor(server.url, deleteExtras = true)
                repeat(2) {
                    val outcome = receiver.execute(command, workerCallbacks()).interruptedOutcome()
                    assertEquals("storage_write_failed", outcome.reason)
                    assertEquals(data.size.toLong(), receiver.validatedResumeOffset(command))
                    assertEquals("old", target.readText())
                    assertEquals("keep", extra.readText())
                }
                val result = receiver.execute(command, workerCallbacks()).completedResult()
                assertEquals(result.detail, "success", result.status)
                assertEquals(3, attempts)
                assertArrayEquals(data, target.readBytes())
                assertTrue(File(destination, "empty").isFile)
                assertFalse(extra.exists())
                assertEquals(1, server.requests.count { !it.contains("/manifest") })
            }
        }
    }

    @Test
    fun `manifest apply record write failure preserves staging for manual resume`() {
        val data = "new".toByteArray()
        val manifest = manifest("data" to data)
        val work = tmp.newFolder("apply-write-failure")
        val destination = tmp.newFolder("apply-write-target")
        val target = File(destination, "data").apply { writeText("old") }
        val extra = File(destination, "extra").apply { writeText("keep") }
        val receiver = worker(work, { destination })
        TestHttpServer(listOf(manifest.response, manifest.blobResponse(data), manifest.response)).use { server ->
            val command = manifest.commandFor(server.url, deleteExtras = true)
            // A non-empty directory prevents atomic checkpoint creation on all test hosts.
            val obstruction = File(work, "manifest-apply.json.tmp/child")
            val failed = receiver.execute(command, workerCallbacks(beforeApply = {
                obstruction.parentFile!!.mkdirs()
                obstruction.writeText("busy")
                true
            })).interruptedOutcome()
            assertEquals("storage_write_failed", failed.reason)
            assertEquals(data.size.toLong(), receiver.validatedResumeOffset(command))
            assertEquals("old", target.readText())
            assertEquals("keep", extra.readText())
            assertTrue(obstruction.delete())

            val resumed = receiver.execute(command, workerCallbacks()).completedResult()
            assertEquals(resumed.detail, "success", resumed.status)
            assertArrayEquals(data, target.readBytes())
            assertFalse(extra.exists())
            assertEquals(1, resumed.updated)
            assertEquals(1, resumed.deleted)
            assertEquals(1, server.requests.count { !it.contains("/manifest") })
        }
    }

    @Test
    fun `stale work cleanup reports a storage failure without adopting stale bytes`() {
        val work = tmp.newFolder()
        val stale = File(work, "staging").apply { mkdir() }
        val data = "old".toByteArray()
        File(stale, "data").writeBytes(data)
        val manifest = manifest("data" to data)
        val receiver = worker(work, { tmp.newFolder() })
        for (directory in listOf(stale, work)) {
            manifest.server(data).use { server ->
                val command = manifest.commandFor(server.url)
                val result = withReadsDenied(directory) {
                    receiver.execute(command, workerCallbacks()).completedResult()
                }
                assertEquals("storage_write_failed", result.failureCode)
                assertFalse(File(work, "metadata.json").exists())
                assertTrue(server.requests.isEmpty())
            }
        }
    }

    @Test
    fun `manifest resume keeps progress when a staged or placed file cannot be read`() {
        val data = "verified".toByteArray()
        val manifest = manifest("data" to data)
        for (placed in listOf(false, true)) {
            val work = tmp.newFolder()
            val destination = tmp.newFolder()
            val extra = File(destination, "extra").apply { writeText("keep") }
            val target = File(destination, "data")
            val receiver = worker(work, { destination })
            val offset = if (placed) data.size else 3
            val lastReply = if (placed) manifest.response else partialHttpResponse(data, offset, manifest.etag)
            TestHttpServer(listOf(manifest.response, lastReply)).use { server ->
                val command = manifest.commandFor(server.url, deleteExtras = true)
                val file = if (placed) {
                    manifest.seedPlacement(work, command, destination)
                    target
                } else {
                    manifest.seedDownload(work, command)
                    File(work, "staging/data")
                }
                file.writeBytes(data.copyOf(offset))
                val failed = withReadsDenied(file) {
                    receiver.execute(command, workerCallbacks()).interruptedOutcome()
                }
                assertEquals("storage_write_failed", failed.reason)
                assertEquals(offset.toLong(), receiver.validatedResumeOffset(command))
                assertEquals("keep", extra.readText())
                assertEquals(if (placed) 1 else 0, server.requests.size)

                val resumed = receiver.execute(command, workerCallbacks()).completedResult()
                assertEquals(resumed.detail, "success", resumed.status)
                assertArrayEquals(data, target.readBytes())
                assertFalse(extra.exists())
                if (!placed) assertTrue(server.requests.last().contains("Range: bytes=$offset-"))
            }
        }
    }

    private fun <T> withReadsDenied(file: File, action: () -> T): T {
        org.junit.Assume.assumeTrue("host cannot deny reads", file.setReadable(false, false) && !file.canRead())
        return try {
            action()
        } finally {
            assertTrue(file.setReadable(true))
        }
    }

    @Test
    fun `placement never rereads verified content on a fresh push or either resume path`() {
        val probe = tmp.newFile()
        org.junit.Assume.assumeTrue("host cannot deny file reads", probe.setReadable(false, false) && !probe.canRead())
        val files = listOf("first", "second", "third")
        val data = "verified".toByteArray()
        val stream = data + data + data
        val manifest = manifest(*files.map { it to data }.toTypedArray())
        val offset = data.size + 2
        for (phase in listOf("fresh", "download", "placement")) {
            val work = tmp.newFolder()
            val destination = tmp.newFolder()
            val responses = mutableListOf(manifest.response)
            when (phase) {
                "fresh" -> responses.add(manifest.blobResponse(stream))
                "download" -> responses.add(partialHttpResponse(stream, offset, manifest.etag))
            }
            TestHttpServer(responses).use { server ->
                val command = manifest.commandFor(server.url)
                if (phase == "download") {
                    manifest.seedDownload(work, command)
                    File(work, "staging/first").writeBytes(data)
                    File(work, "staging/second").writeBytes(data.copyOf(2))
                } else if (phase == "placement") {
                    manifest.seedPlacement(work, command, destination) { put("added", files.size) }
                    File(destination, "first").writeBytes(data)
                    File(work, "staging/second").writeBytes(data)
                    File(work, "staging/third").writeBytes(data)
                }
                val result = worker(work, { destination }).execute(command, workerCallbacks(beforeApply = {
                    for (name in files) {
                        val file = if (phase == "placement" && name == "first") {
                            File(destination, name)
                        } else File(work, "staging/$name")
                        assertTrue(file.setReadable(false, false))
                        assertFalse(file.canRead())
                    }
                    true
                })).completedResult()
                assertEquals("$phase: ${result.detail}", "success", result.status)
                for (name in files) {
                    val target = File(destination, name)
                    assertTrue(target.setReadable(true))
                    assertArrayEquals(data, target.readBytes())
                }
            }
        }
    }

    @Test
    fun `fresh manifest sync requires a regular staged file of the expected length before placement`() {
        val data = "first".toByteArray()
        val manifest = manifest("data" to data)
        for (change in listOf("missing", "short", "directory", "symlink")) {
            val work = tmp.newFolder("fresh-work-$change")
            val destination = tmp.newFolder("fresh-target-$change")
            // Even a matching destination cannot stand in for a missing file on the first placement.
            val target = File(destination, "data").apply { writeBytes(data) }
            val extra = File(destination, "extra").apply { writeText("keep") }
            manifest.server(data).use { server ->
                val command = manifest.commandFor(server.url, deleteExtras = true)
                val result = worker(work, { destination }).execute(command, workerCallbacks(beforeApply = {
                    val staged = File(work, "staging/data")
                    assertTrue(staged.delete())
                    when (change) {
                        "short" -> staged.writeText("x")
                        "directory" -> assertTrue(staged.mkdir())
                        "symlink" -> {
                            val sibling = File(staged.parentFile, "sibling").apply { writeBytes(data) }
                            Files.createSymbolicLink(staged.toPath(), sibling.toPath())
                        }
                    }
                    true
                })).completedResult()
                assertEquals(change, "apply_recovery_failed", result.failureCode)
                assertArrayEquals(data, target.readBytes())
                assertEquals("keep", extra.readText())
            }
        }
    }

    @Test
    fun `download resume replaces a same-size corrupt staged file before placement`() {
        val data = "right".toByteArray()
        val manifest = manifest("data" to data)
        val destination = tmp.newFolder()
        val work = tmp.newFolder()
        manifest.server(data).use { server ->
            val command = manifest.commandFor(server.url)
            manifest.seedDownload(work, command)
            File(work, "staging/data").writeText("wrong")
            val result = worker(work, { destination }).execute(command, workerCallbacks()).completedResult()
            assertEquals(result.detail, "success", result.status)
            assertEquals(2, server.requests.size)
            assertArrayEquals(data, File(destination, "data").readBytes())
        }
    }

    @Test
    fun `resumed sync requires the verified location and size until placement`() {
        val data = "first".toByteArray()
        val manifest = manifest("data" to data)
        for (phase in listOf("download", "staged", "placed", "placed-short")) {
            val work = tmp.newFolder()
            val destination = tmp.newFolder()
            val target = File(destination, "data").apply { writeBytes(data) }
            val extra = File(destination, "extra").apply { writeText("keep") }
            val staged = File(work, "staging/data")
            manifest.server().use { server ->
                val command = manifest.commandFor(server.url, deleteExtras = true)
                if (phase == "download") manifest.seedDownload(work, command)
                else manifest.seedPlacement(work, command, destination)
                if (phase == "download" || phase == "staged") staged.writeBytes(data)
                val result = worker(work, { destination }).execute(command, workerCallbacks(beforeApply = {
                    // Even identical bytes at the other location must not mask a change of source.
                    when (phase) {
                        "placed" -> staged.writeBytes(data)
                        "placed-short" -> target.writeText("x")
                        else -> assertTrue(staged.delete())
                    }
                    true
                })).completedResult()
                assertEquals(phase, "apply_recovery_failed", result.failureCode)
                assertEquals(if (phase == "placed-short") "x" else "first", target.readText())
                assertEquals("keep", extra.readText())
            }
        }
    }

    @Test
    fun `placement resume checks staged and placed hashes before applying even without a cached manifest`() {
        val original = "first".toByteArray()
        val manifest = manifest("data" to original)
        for (source in listOf("staged", "placed", "uncached")) {
            val destination = tmp.newFolder()
            val work = tmp.newFolder()
            val extra = File(destination, "extra").apply { writeText("keep") }
            val events = mutableListOf<String>()
            manifest.server().use { server ->
                val command = manifest.commandFor(server.url, deleteExtras = true)
                manifest.seedPlacement(work, command, destination)
                if (source == "uncached") assertTrue(File(work, "manifest.json").delete())
                val file = if (source == "staged") File(work, "staging/data") else File(destination, "data")
                file.writeText("other")
                val result = worker(work, { destination }).execute(command, workerCallbacks(events)).completedResult()
                assertEquals(source, "apply_recovery_failed", result.failureCode)
                assertEquals(source, listOf("validation_start"), events)
                assertEquals("other", file.readText())
                assertEquals("keep", extra.readText())
            }
        }
    }

    @Test
    fun `uncached placement resume requires empty staging and never downloads the blob`() {
        val data = "first".toByteArray()
        val manifest = manifest("data" to data)
        for (empty in listOf(true, false)) {
            val work = tmp.newFolder()
            val destination = tmp.newFolder()
            manifest.server().use { server ->
                val command = manifest.commandFor(server.url)
                manifest.seedPlacement(work, command, destination)
                assertTrue(File(work, "manifest.json").delete())
                File(destination, "data").writeBytes(data)
                if (!empty) File(work, "staging/data").writeBytes(data)
                val result = worker(work, { destination }).execute(command, workerCallbacks()).completedResult()
                assertEquals(1, server.requests.size)
                if (empty) {
                    assertEquals(result.detail, "success", result.status)
                    assertArrayEquals(manifest.bytes, File(work, "manifest.json").readBytes())
                } else {
                    assertEquals("validation_failed", result.failureCode)
                    assertFalse(File(work, "manifest.json").exists())
                }
            }
        }
    }

    @Test
    fun `manifest hash and resumed blob etag are checked before destination changes`() {
        val content = "new".toByteArray()
        val manifest = manifest("video" to content)
        val actualHash = manifest.hash
        val badHash = "b".repeat(64).takeUnless { it == actualHash } ?: "c".repeat(64)
        val destination = tmp.newFolder("bad-manifest-destination")
        val old = File(destination, "video").apply { writeText("old") }
        val events = mutableListOf<String>()
        TestHttpServer(listOf(successfulHttpResponse(manifest.bytes, "\"$badHash\""))).use { server ->
            val badCommand = manifest.commandFor(server.url, expectedHash = badHash)
            val result = worker(tmp.newFolder("bad-manifest-work"), destinationProvider = { destination })
                .execute(badCommand, workerCallbacks(events, beforeApply = { events += "apply"; true }))
                .completedResult()
            assertEquals("fail", result.status)
            assertEquals("artifact_identity_mismatch", result.failureCode)
            assertEquals("old", old.readText())
            assertFalse("apply" in events)
            assertEquals(1, server.requests.size)
        }

        val work = File(tmp.root, "resumed-etag-work")
        val resumedDestination = tmp.newFolder("resumed-etag-destination")
        val resumedOld = File(resumedDestination, "video").apply { writeText("old") }
        val command = manifest.commandFor("http://unused")
        manifest.seedDownload(work, command)
        File(work, "staging/video").writeBytes(content.copyOfRange(0, 1))
        val wrongEtag = "\"${"d".repeat(64)}\""
        val wrongEtagResponse = partialHttpResponse(content, 1, wrongEtag)
        TestHttpServer(listOf(manifest.response, wrongEtagResponse)).use { server ->
            val result = worker(work, { resumedDestination }, retryDelay = {})
                .execute(command.withManifestUrls(server), workerCallbacks()).completedResult()

            assertEquals("fail", result.status)
            assertEquals("artifact_identity_mismatch", result.failureCode)
            assertTrue(server.requests.last().contains("Range: bytes=1-"))
            assertTrue(server.requests.last().contains("If-Match: \"$actualHash\""))
            assertEquals(content[0], File(work, "staging/video").readBytes()[0])
            assertEquals("old", resumedOld.readText())
        }
    }

    @Test
    fun `short oversized and same-length changed blobs never reach apply`() {
        val content = "right".toByteArray()
        val manifest = manifest("video" to content)

        for ((name, blob) in listOf("oversized" to "right!".toByteArray(), "changed" to "wrong".toByteArray())) {
            val destination = tmp.newFolder("damaged-$name-destination")
            val old = File(destination, "video").apply { writeText("old") }
            val extra = File(destination, "extra").apply { writeText("keep") }
            var applied = false
            val callbacks = workerCallbacks(beforeApply = { applied = true; true })
            val (result, _) = manifest.runFresh(destination, blob, deleteExtras = true, callbacks = callbacks)

            assertEquals("fail", result.status)
            assertEquals("artifact_identity_mismatch", result.failureCode)
            assertFalse(applied)
            assertEquals("old", old.readText())
            assertEquals("keep", extra.readText())
        }

        val destination = tmp.newFolder("damaged-short-destination")
        val old = File(destination, "video").apply { writeText("old") }
        val extra = File(destination, "extra").apply { writeText("keep") }
        val work = tmp.newFolder("damaged-short-work")
        var now = 0L
        var applied = false
        val shortBlob = response(
            "HTTP/1.1 200 OK\r\nContent-Length: ${content.size}\r\nETag: ${manifest.etag}",
            content.copyOfRange(0, 2),
        )
        TestHttpServer(listOf(manifest.response, shortBlob)).use { server ->
            val command = manifest.commandFor(server.url, deleteExtras = true)
            val execution = worker(
                work,
                destinationProvider = { destination },
                retryDelay = { now += it },
                monotonicMillis = { now },
                noProgressTimeoutMs = 100L,
            ).execute(command, workerCallbacks(beforeApply = { applied = true; true }))

            val outcome = execution.interruptedOutcome()
            assertEquals("download_interrupted", outcome.reason)
            assertFalse(applied)
            assertEquals(2L, File(work, "staging/video").length())
            assertEquals("old", old.readText())
            assertEquals("keep", extra.readText())
        }
    }

    @Test
    fun `manifest resume offset counts only the contiguous regular staged bytes`() {
        val content = "data".toByteArray()
        val manifest = manifest(
            "empty/zero" to byteArrayOf(), "one/a" to content,
            "two/b" to content, "one/c" to content,
        )
        val work = tmp.newFolder("manifest-prefix")
        val command = manifest.commandFor("http://unused")
        manifest.seedDownload(work, command)
        val firstDir = File(work, "staging/one").apply { mkdir() }
        File(firstDir, "a").writeBytes(content)
        File(firstDir, "c").writeBytes(content)
        val worker = worker(work)
        assertEquals(4L, worker.validatedResumeOffset(command))

        val secondDir = File(work, "staging/two").apply { mkdir() }
        val second = File(secondDir, "b")
        second.writeText("da")
        assertEquals(6L, worker.validatedResumeOffset(command))
        second.writeBytes(content)
        assertEquals(12L, worker.validatedResumeOffset(command))

        assertTrue(second.delete())
        Files.createSymbolicLink(second.toPath(), File(firstDir, "a").toPath())
        assertEquals(4L, worker.validatedResumeOffset(command))
    }

    @Test
    fun `manifest resume offsets span 2 and 4 GiB across staged files`() {
        val work = tmp.newFolder("large-offsets")
        val leading = byteArrayOf(1)
        val largeSize = (1L shl 32) + 4
        val files = JSONArray()
            .put(JSONObject().put("path", "first").put("size", 1).put("sha256", sha256(leading)))
            .put(JSONObject().put("path", "large").put("size", largeSize).put("sha256", "a".repeat(64)))
        val manifest = TestManifest(files, largeSize + 1)
        val command = manifest.commandFor("http://unused")
        manifest.seedDownload(work, command)
        val staging = File(work, "staging")
        File(staging, "first").writeBytes(leading)
        val worker = worker(work)
        java.io.RandomAccessFile(File(staging, "large"), "rw").use { partial ->
            for (boundary in listOf(1L shl 31, 1L shl 32)) {
                for (offset in (boundary - 1)..(boundary + 1)) {
                    partial.setLength(offset - leading.size)
                    assertEquals(offset, worker.validatedResumeOffset(command))
                }
            }
        }
    }

    private fun manifest(vararg files: Pair<String, ByteArray>): TestManifest {
        val entries = JSONArray()
        for ((path, content) in files) {
            entries.put(JSONObject().put("path", path).put("size", content.size).put("sha256", sha256(content)))
        }
        return TestManifest(entries, files.sumOf { it.second.size.toLong() })
    }

    private inner class TestManifest(entries: JSONArray, private val blobSize: Long) {
        val bytes = JSONObject().put("version", 1).put("files", entries).toString().toByteArray()
        val hash = sha256(bytes)
        val etag = "\"$hash\""
        val response = successfulHttpResponse(bytes, etag)

        fun blobResponse(blob: ByteArray) = successfulHttpResponse(blob, etag)

        fun server(blob: ByteArray? = null) = TestHttpServer(
            if (blob == null) listOf(response) else listOf(response, blobResponse(blob)),
        )

        fun commandFor(
            url: String,
            deleteExtras: Boolean = false,
            expectedHash: String = hash,
        ) = command(url, blobSize).copy(
            artifactFormat = PushProtocol.CAP_PUSH_MANIFEST_V1,
            artifactSha256 = null,
            artifactEtag = "\"$expectedHash\"",
            manifestSha256 = expectedHash,
            manifestUrl = "$url/manifest",
            deleteExtras = deleteExtras,
        )

        fun runFresh(
            destination: File,
            blob: ByteArray? = null,
            deleteExtras: Boolean = false,
            callbacks: PushFilesWorker.Callbacks = workerCallbacks(),
        ): Pair<PushProtocol.Result, Int> = server(blob).use { server ->
            val command = commandFor(server.url, deleteExtras)
            val result = worker(tmp.newFolder(), { destination }).execute(command, callbacks).completedResult()
            result to server.requests.size
        }

        fun seedDownload(work: File, command: PushProtocol.Command) {
            work.mkdirs()
            File(work, "metadata.json").writeText(command.toJson().toString())
            File(work, "manifest.json").writeBytes(bytes)
            File(work, "staging").mkdirs()
        }

        fun seedPlacement(
            work: File,
            command: PushProtocol.Command,
            destination: File,
            configure: JSONObject.() -> Unit = {},
        ) {
            seedDownload(work, command)
            val plan = JSONObject().put("manifest_sha256", hash)
                .put("destination", destination.canonicalPath)
                .put("added", 1).put("updated", 0)
                .apply(configure)
            File(work, "manifest-apply.json").writeText(plan.toString())
        }
    }

    private fun PushProtocol.Command.withManifestUrls(server: TestHttpServer) =
        copy(artifactUrl = server.url, manifestUrl = "${server.url}/manifest")

    private fun successfulHttpResponse(bytes: ByteArray, etag: String) =
        response("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nETag: $etag", bytes)
}
