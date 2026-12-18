package com.styly.mdmclient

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
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PushFilesWorkerTest {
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
        val manifest = manifest("A/f" to "one".toByteArray(), "a/F" to "two".toByteArray())
        val destination = tmp.newFolder("case-collision-destination")
        val existing = File(destination, "keep").apply { writeText("keep") }
        val (result, requestCount) = manifest.runFresh(destination, deleteExtras = true)

        assertEquals("fail", result.status)
        assertEquals("validation_failed", result.failureCode)
        assertEquals("keep", existing.readText())
        assertEquals(1, requestCount)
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
            Triple("wrong-start", "bytes 3-${content.lastIndex}/${content.size}", suffix),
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
            val staged = File(work, "staging/$failedEntry")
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
    fun `execute stops HTTP retries when interrupted body and persistence both fail`() {
        for (failureStep in listOf("flush", "sync", "close")) {
            for (validPartial in listOf(true, false)) {
                val work = tmp.newFolder("compound-$failureStep-$validPartial")
                val prefix = "partial".toByteArray()
                val cleanupCalls = mutableListOf<String>()
                val retries = mutableListOf<Long>()
                val callbacks = mutableListOf<String>()
                // A truncated fixed-length response causes a real OkHttp read failure.
                val truncated = response("HTTP/1.1 200 OK\r\nETag: \"v1\"\r\nContent-Length: 100", prefix)
                TestHttpServer(listOf(truncated, truncated)).use { server ->
                    val worker = PushFilesWorker(
                        hasExternalStorageAccess = { true },
                        attemptDirectoryProvider = { work },
                        retryDelay = { retries += it; error("Must not retry storage failure") },
                        storageOutputFactory = { file, append ->
                            if (file.name != "artifact.part") FileOutputStream(file, append)
                            else object : FileOutputStream(file, append) {
                                override fun flush() {
                                    cleanupCalls += "flush"
                                    super.flush()
                                    if (failureStep == "flush") throw java.io.IOException("injected flush failure")
                                    // Make the real fd.sync() fail, not a replacement cleanup implementation.
                                    if (failureStep == "sync") super.close()
                                }
                                override fun close() {
                                    cleanupCalls += "close"
                                    super.close()
                                    if (!validPartial) assertTrue(File(work, "metadata.json").delete())
                                    if (failureStep == "close") throw java.io.IOException("injected close failure")
                                }
                            }
                        },
                    )
                    val command = command(artifactUrl = server.url, artifactSize = 100)
                    val execution = worker.execute(command, workerCallbacks(callbacks))
                    val detail: String?
                    if (validPartial) {
                        val outcome = execution.interruptedOutcome()
                        assertEquals("storage_write_failed", outcome.reason)
                        assertEquals("storage_write_failed", outcome.failureCode)
                        detail = outcome.detail
                        assertArrayEquals(prefix, File(work, "artifact.part").readBytes())
                        assertEquals(prefix.size.toLong(), worker.validatedResumeOffset(command))
                    } else {
                        val result = execution.completedResult()
                        assertEquals("fail", result.status)
                        assertEquals("storage_write_failed", result.failureCode)
                        detail = result.detail
                        assertFalse(File(work, "artifact.part").exists())
                    }
                    assertTrue(detail.orEmpty().contains("unexpected end of stream"))
                    assertTrue(detail.orEmpty().contains("cleanup:"))
                    if (failureStep != "sync") assertTrue(detail.orEmpty().contains("injected $failureStep failure"))
                    assertEquals(listOf("flush", "close"), cleanupCalls)
                    assertEquals(1, server.requests.size)
                    assertTrue(retries.isEmpty())
                    assertTrue(callbacks.isEmpty())
                }
            }
        }
    }

    @Test
    fun `execute preserves integrity failure over cleanup failure`() {
        val work = tmp.newFolder("compound-integrity")
        val retries = mutableListOf<Long>()
        val oversized = response("HTTP/1.1 200 OK\r\nETag: \"v1\"\r\nTransfer-Encoding: chunked",
            "3\r\nabc\r\n0\r\n\r\n".toByteArray())
        TestHttpServer(listOf(oversized, oversized)).use { server ->
            val result = PushFilesWorker(
                hasExternalStorageAccess = { true },
                attemptDirectoryProvider = { work },
                retryDelay = { retries += it; error("Must not retry integrity failure") },
                storageOutputFactory = { file, append ->
                    if (file.name != "artifact.part") FileOutputStream(file, append)
                    else object : FileOutputStream(file, append) {
                        override fun close() {
                            super.close()
                            throw java.io.IOException("injected close failure")
                        }
                    }
                },
            ).execute(command(artifactUrl = server.url, artifactSize = 1), workerCallbacks()).completedResult()
            assertEquals("fail", result.status)
            assertEquals("artifact_identity_mismatch", result.failureCode)
            assertTrue(result.detail.orEmpty().contains("HTTP body exceeded its declared range"))
            assertTrue(result.detail.orEmpty().contains("cleanup: injected close failure"))
            assertFalse(File(work, "artifact.part").exists())
            assertEquals(1, server.requests.size)
            assertTrue(retries.isEmpty())
        }
    }

    @Test
    fun `cleanup preserves network error and attempts every operation`() {
        val network = java.io.IOException("connection reset")
        val operations = mutableListOf<String>()
        finishDownloadOutput(network,
            { operations += "flush"; throw java.io.IOException("flush failed") },
            { operations += "sync"; throw java.io.IOException("sync failed") },
            { operations += "close"; throw java.io.IOException("close failed") },
        )
        assertEquals(listOf("flush", "sync", "close"), operations)
        assertEquals(3, network.suppressed.size)
        assertTrue(network.suppressed.all { (it as PushWorkerException).code == "storage_write_failed" })
        assertEquals("connection reset; cleanup: flush failed; cleanup: sync failed; cleanup: close failed",
            downloadFailureDetail(network))
    }

    @Test
    fun `cleanup alone throws first storage failure and retains later failures`() {
        val failure = assertThrows(PushWorkerException::class.java) {
            finishDownloadOutput(null,
                { throw java.io.IOException("flush failed") },
                { throw java.io.IOException("sync failed") },
                { throw java.io.IOException("close failed") },
            )
        }
        assertEquals("storage_write_failed", failure.code)
        assertEquals("flush failed", failure.message)
        assertEquals(listOf("sync failed", "close failed"), failure.suppressed.map { it.message })
    }

    @Test
    fun `cleanup failure never masks integrity failure or changes ordinary network retry`() {
        val command = command()
        val worker = worker(File(tmp.root, "integrity-work"))
        val integrity = PushWorkerException("artifact_identity_mismatch", "wrong range")
        finishDownloadOutput(integrity, { throw java.io.IOException("sync failed") })
        val policy = worker.failurePolicy(command, integrity)
        assertEquals(PushFailureRecovery.TerminalFailure, policy.recovery)
        assertFalse(policy.retainPartial)
        assertEquals("wrong range; cleanup: sync failed", downloadFailureDetail(integrity))
        assertEquals(PushFailureRecovery.RetryWithinDeadline,
            worker.failurePolicy(command, java.io.IOException("connection reset")).recovery)
    }

    @Test
    fun `connection errors interrupt resumable download at its idle deadline`() {
        val unavailablePort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use {
            it.localPort
        }
        val job = command(
            artifactUrl = "http://127.0.0.1:$unavailablePort/artifact.zip",
        )

        val execution = PushFilesWorker(
            hasExternalStorageAccess = { true },
            attemptDirectoryProvider = { File(tmp.root, "job-io") },
            noProgressTimeoutMs = 100L,
        ).execute(job, PushFilesWorker.Callbacks({}, {}, beforeApply = { true }))

        assertEquals("download_interrupted", execution.interruptedOutcome().reason)
        assertEquals("download_failed", execution.interruptedOutcome().failureCode)
    }

    @Test
    fun `deadline refreshes only for bytes and cannot be revived at expiry`() {
        var now = 0L
        ArtifactDownloadDeadline({ now }, 60_000L).use { deadline ->
            now = 59_999L
            assertEquals(1L, deadline.remaining())
            deadline.receivedBytes()
            now += 59_999L
            assertEquals(1L, deadline.remaining())
            now++
            assertThrows(PushWorkerException::class.java) { deadline.receivedBytes() }
            now = 0L
            assertThrows(PushWorkerException::class.java) { deadline.remaining() }
        }
    }

    @Test
    fun `more than six transient failures can recover inside the idle window`() {
        val archive = zip("content.txt" to "after-seven-retries").readBytes()
        var now = 0L
        retryServer(archive, failures = 7).use { server ->
            val result = PushFilesWorker(
                { true }, { File(tmp.root, "seven-work") }, { File(tmp.root, "seven-dest") },
                retryDelay = { now += it }, monotonicMillis = { now },
            ).execute(
                command(artifactUrl = server.url, artifactSize = archive.size.toLong(), artifactSha256 = sha256(archive)),
                PushFilesWorker.Callbacks({}, {}, beforeApply = { true }),
            )
            assertEquals("success", result.completedResult().status)
            assertEquals(8, server.requests.size)
            assertTrue(now < 60_000L)
        }
    }

    @Test
    fun `progress keeps a transfer alive beyond sixty seconds and validation is untimed`() {
        val content = java.util.Random(4).let { random ->
            CharArray(100_000) { (' '.code + random.nextInt(90)).toChar() }.concatToString()
        }
        val archive = zip("content.txt" to content).readBytes()
        var now = 0L
        var observedLength = 0L
        val work = File(tmp.root, "long-work")
        artifactServer(archive).use { server ->
            val result = PushFilesWorker(
                { true }, { work }, { File(tmp.root, "long-dest") },
                monotonicMillis = {
                    val length = File(work, "artifact.part").length()
                    if (length != observedLength) {
                        observedLength = length
                        now += 10_000L
                    }
                    now
                },
            ).execute(
                command(artifactUrl = server.url, artifactSize = archive.size.toLong(), artifactSha256 = sha256(archive)),
                PushFilesWorker.Callbacks(
                    onTransferComplete = { assertTrue(now > 60_000L); now += 600_000L },
                    onValidated = {}, beforeApply = { true },
                ),
            )
            assertEquals("success", result.completedResult().status)
            assertEquals(content, File(tmp.root, "long-dest/content.txt").readText())
        }
    }

    @Test
    fun `late bytes after idle expiry are not appended to the retained partial`() {
        val content = java.util.Random(5).let { random ->
            CharArray(100_000) { (' '.code + random.nextInt(90)).toChar() }.concatToString()
        }
        val archive = zip("content.txt" to content).readBytes()
        var acceptedBytes = 0L
        var observedWrite = false
        val work = File(tmp.root, "late-work")
        artifactServer(archive).use { server ->
            val result = PushFilesWorker({ true }, { work }, monotonicMillis = {
                if (observedWrite) 60_000L else {
                    acceptedBytes = File(work, "artifact.part").length()
                    observedWrite = acceptedBytes > 0L
                    0L
                }
            }).execute(
                command(artifactUrl = server.url, artifactSize = archive.size.toLong(), artifactSha256 = sha256(archive)).copy(revision = 1L),
                PushFilesWorker.Callbacks({}, {}, beforeApply = { true }),
            )
            assertEquals("download_interrupted", result.interruptedOutcome().reason)
            assertTrue(acceptedBytes in 1 until archive.size.toLong())
            assertEquals(acceptedBytes, File(work, "artifact.part").length())
        }
    }

    @Test
    fun `revoked transfer lease interrupts and preserves the exact partial without retry`() {
        val archive = zip("content.txt" to "resume-after-lease").readBytes()
        val split = archive.size / 2
        val work = File(tmp.root, "revoked-lease-work")
        val command = command(
            artifactSize = archive.size.toLong(),
            artifactSha256 = sha256(archive),
        ).copy(revision = 7L)
        val partial = archive.copyOfRange(0, split)
        seedResume(work, command, partial)
        var now = 0L
        var retryCount = 0

        OneShotServer(
            status = 409,
            headers = "X-Push-Lease-Status: revoked\r\nContent-Length: 0",
        ).use { server ->
            val execution = worker(
                work,
                retryDelay = { delay -> retryCount++; now += delay },
                monotonicMillis = { now },
            ).execute(
                command.copy(artifactUrl = server.url),
                workerCallbacks(),
            )

            val outcome = execution.interruptedOutcome()
            assertEquals("server_lease_revoked", outcome.reason)
            assertEquals("push_lease_revoked", outcome.failureCode)
            assertEquals(0, retryCount)
            assertTrue(server.request.contains("Range: bytes=$split-"))
            assertArrayEquals(partial, File(work, "artifact.part").readBytes())
        }
    }

    @Test
    fun `unexpected status on a resumed request interrupts and preserves the partial without retry`() {
        val archive = zip("content.txt" to "unexpected-resume-status").readBytes()
        val split = archive.size / 2
        val work = File(tmp.root, "unexpected-resume-status-work")
        val command = command(
            artifactSize = archive.size.toLong(),
            artifactSha256 = sha256(archive),
        ).copy(revision = 7L)
        val partial = archive.copyOfRange(0, split)
        seedResume(work, command, partial)
        var retryCount = 0

        // No ETag: the status must be classified before any validator check.
        OneShotServer(status = 403, headers = "Content-Length: 0").use { server ->
            val execution = worker(
                work,
                retryDelay = { retryCount++ },
            ).execute(
                command.copy(artifactUrl = server.url),
                workerCallbacks(),
            )

            val outcome = execution.interruptedOutcome()
            assertEquals("download_failed", outcome.failureCode)
            assertEquals("download_interrupted", outcome.reason)
            assertEquals(0, retryCount)
            assertTrue(server.request.contains("Range: bytes=$split-"))
            assertArrayEquals(partial, File(work, "artifact.part").readBytes())
        }
    }

    @Test
    fun `unexpected initial status is a download failure, not an identity mismatch`() {
        val archive = zip("content.txt" to "unexpected-initial-status").readBytes()
        val work = File(tmp.root, "unexpected-initial-status-work")
        var retryCount = 0

        OneShotServer(status = 401, headers = "Content-Length: 0").use { server ->
            val execution = worker(
                work,
                retryDelay = { retryCount++ },
            ).execute(
                command(
                    artifactUrl = server.url,
                    artifactSize = archive.size.toLong(),
                    artifactSha256 = sha256(archive),
                ).copy(revision = 7L),
                workerCallbacks(),
            )

            assertEquals("fail", execution.completedResult().status)
            assertEquals("download_failed", execution.completedResult().failureCode)
            assertTrue(execution.outcome is PushFilesWorker.Outcome.Completed)
            assertEquals(0, retryCount)
        }
    }

    @Test
    fun `invalid resumed response stops automatic recovery after a transient retry`() {
        val archive = zip("content.txt" to "manual-after-retry").readBytes()
        val split = archive.size / 2
        val prefix = archive.copyOfRange(0, split)
        val remaining = archive.copyOfRange(split, archive.size)
        val rangeHeaders = "Content-Range: bytes $split-${archive.lastIndex}/${archive.size}\r\n" +
            "Content-Length: ${remaining.size}"
        val work = File(tmp.root, "manual-after-retry-work")
        val delays = mutableListOf<Long>()
        val callbacks = mutableListOf<String>()
        var now = 0L

        TestHttpServer(
            listOf(
                response("HTTP/1.1 503 Retry\r\nContent-Length: 0"),
                // A malformed resumed response must not consume the valid response after it.
                response("HTTP/1.1 206 Partial Content\r\n$rangeHeaders", remaining),
                response("HTTP/1.1 206 Partial Content\r\nETag: \"v1\"\r\n$rangeHeaders", remaining),
            ),
        ).use { server ->
            val command = command(
                artifactUrl = server.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            )
            seedResume(work, command, prefix)
            val worker = worker(
                work,
                retryDelay = { delays += it; now += it },
                monotonicMillis = { now },
            )
            val execution = worker.execute(command, workerCallbacks(callbacks))

            assertEquals("download_interrupted", execution.interruptedOutcome().reason)
            assertEquals("download_failed", execution.interruptedOutcome().failureCode)
            assertEquals("response did not provide a strong ETag", execution.interruptedOutcome().detail)
            assertEquals(listOf(1_000L), delays)
            assertEquals(2, server.requests.size)
            assertTrue(server.requests.all { it.contains("Range: bytes=$split-") })
            assertArrayEquals(prefix, File(work, "artifact.part").readBytes())
            assertEquals(split.toLong(), worker.validatedResumeOffset(command))
            assertTrue(callbacks.isEmpty())
        }
    }

    @Test
    fun `retry backoff starts over after a retry received artifact bytes`() {
        val archive = zip("content.txt" to "backoff-reset").readBytes()
        val split = archive.size / 2
        val destination = tmp.newFolder("backoff-reset-destination")
        val work = File(tmp.root, "backoff-reset-work")
        val delays = mutableListOf<Long>()
        val unavailable = response("HTTP/1.1 503 Retry\r\nContent-Length: 0\r\n")
        val remaining = archive.copyOfRange(split, archive.size)

        TestHttpServer(
            listOf(
                unavailable,
                unavailable,
                unavailable,
                unavailable,
                // Delivers half of the body, then the connection drops.
                response(
                    "HTTP/1.1 200 OK\r\nETag: \"v1\"\r\nContent-Length: ${archive.size}\r\n",
                    archive.copyOfRange(0, split),
                ),
                unavailable,
                response(
                    "HTTP/1.1 206 Partial Content\r\nETag: \"v1\"\r\n" +
                        "Content-Range: bytes $split-${archive.lastIndex}/${archive.size}\r\n" +
                        "Content-Length: ${remaining.size}\r\n",
                    remaining,
                ),
            ),
        ).use { server ->
            val execution = PushFilesWorker(
                hasExternalStorageAccess = { true },
                attemptDirectoryProvider = { work },
                destinationProvider = { destination },
                retryDelay = { delay -> delays += delay },
            ).execute(
                command(
                    artifactUrl = server.url,
                    artifactSize = archive.size.toLong(),
                    artifactSha256 = sha256(archive),
                ),
                PushFilesWorker.Callbacks({}, {}, beforeApply = { true }),
            )

            assertEquals("success", execution.completedResult().status)
            assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 1_000L, 2_000L), delays)
            assertEquals("backoff-reset", File(destination, "content.txt").readText())
        }
    }

    @Test
    fun `partial storage open failure is nonretryable`() {
        val archive = zip("content.txt" to "storage-error").readBytes()
        val work = File(tmp.root, "storage-error-work")
        val command = command(
            artifactSize = archive.size.toLong(),
            artifactSha256 = sha256(archive),
        ).copy(revision = 7L)
        seedResume(work, command, byteArrayOf())
        val partial = File(work, "artifact.part")
        assertTrue(partial.delete())
        assertTrue(partial.mkdir())
        var now = 0L
        var retryCount = 0

        OneShotServer(
            status = 200,
            headers = "ETag: \"v1\"\r\nContent-Length: ${archive.size}",
            body = archive,
        ).use { server ->
            val execution = PushFilesWorker(
                hasExternalStorageAccess = { true },
                attemptDirectoryProvider = { work },
                retryDelay = { delay -> retryCount++; now += delay },
                monotonicMillis = { now },
            ).execute(
                command.copy(artifactUrl = server.url),
                PushFilesWorker.Callbacks({}, {}, beforeApply = { true }),
            )

            assertEquals("fail", execution.completedResult().status)
            assertEquals("storage_write_failed", execution.completedResult().failureCode)
            assertTrue(execution.outcome is PushFilesWorker.Outcome.Completed)
            assertEquals(0, retryCount)
            assertFalse(partial.exists())
        }
    }

    @Test
    fun `resumed bytes do not rewrite unchanged metadata`() {
        val archive = zip("content.txt" to "retain-nearly-complete").readBytes()
        val split = archive.size * 95 / 100
        val work = File(tmp.root, "storage-resume-work")
        val remaining = archive.copyOfRange(split, archive.size)
        OneShotServer(
            status = 206,
            headers = "ETag: \"v1\"\r\nContent-Range: bytes $split-${archive.lastIndex}/${archive.size}\r\nContent-Length: ${remaining.size}",
            body = remaining,
        ).use { server ->
            val command = command(
                artifactUrl = server.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            ).copy(revision = 7L)
            seedResume(work, command, archive.copyOfRange(0, split))
            assertTrue(File(work, "metadata.json.tmp").mkdir())
            val execution = PushFilesWorker(
                hasExternalStorageAccess = { true },
                attemptDirectoryProvider = { work },
                destinationProvider = { tmp.newFolder("storage-resume-destination") },
            ).execute(command, PushFilesWorker.Callbacks({}, {}, beforeApply = { true }))
            assertEquals("success", execution.completedResult().status)
            assertArrayEquals(archive, File(work, "artifact.zip").readBytes())
        }
    }

    @Test
    fun `real progress extends watchdog and complete body does not wait for socket close`() {
        val archive = zip("content.txt" to "slow but progressing").readBytes()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val release = java.util.concurrent.CountDownLatch(1)
        val thread = Thread {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                while (reader.readLine()?.isNotEmpty() == true) Unit
                val output = socket.getOutputStream()
                output.write(("HTTP/1.1 200 OK\r\nContent-Length: ${archive.size}\r\nETag: \"v1\"\r\n\r\n").toByteArray())
                output.flush()
                var offset = 0
                while (offset < archive.size) {
                    Thread.sleep(100L)
                    val count = minOf((archive.size + 7) / 8, archive.size - offset)
                    output.write(archive, offset, count)
                    output.flush()
                    offset += count
                }
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }.apply { start() }
        val started = System.nanoTime()
        try {
            val result = worker(
                File(tmp.root, "slow-work"), { File(tmp.root, "slow-dest") },
                noProgressTimeoutMs = 500L,
            ).execute(command(artifactUrl = "http://127.0.0.1:${server.localPort}/artifact.zip",
                artifactSize = archive.size.toLong(), artifactSha256 = sha256(archive)).copy(revision = 1L),
                workerCallbacks())
            val elapsed = (System.nanoTime() - started) / 1_000_000L
            assertEquals("success", result.completedResult().status)
            assertTrue("Progressing download took ${elapsed}ms", elapsed in 700L..3_000L)
        } finally {
            release.countDown()
            server.close()
            thread.join(5_000)
        }
    }

    private fun stalledHttpResult(sendHeaders: Boolean): Pair<PushFilesWorker.Execution, Long> {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val release = java.util.concurrent.CountDownLatch(1)
        val thread = Thread {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                while (reader.readLine()?.isNotEmpty() == true) Unit
                if (sendHeaders) {
                    socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: 42\r\nETag: \"v1\"\r\n\r\n").toByteArray())
                    socket.getOutputStream().flush()
                }
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }.apply { start() }
        val started = System.nanoTime()
        try {
            val result = worker(
                File(tmp.root, "stalled-$sendHeaders"), noProgressTimeoutMs = 250L,
            ).execute(command(artifactUrl = "http://127.0.0.1:${server.localPort}/artifact.zip").copy(revision = 1L),
                workerCallbacks())
            return result to (System.nanoTime() - started) / 1_000_000L
        } finally {
            release.countDown()
            server.close()
            thread.join(5_000)
        }
    }

    @Test
    fun `real stalled headers and stalled body are cancelled at the same deadline`() {
        for (sendHeaders in listOf(false, true)) {
            val (result, elapsed) = stalledHttpResult(sendHeaders)
            assertEquals("download_interrupted", result.interruptedOutcome().reason)
            assertTrue("Stalled HTTP took ${elapsed}ms", elapsed in 200L..2_000L)
        }
    }

    private fun zip(vararg entries: Pair<String, String>): File {
        val archive = File(tmp.root, "${System.nanoTime()}.zip")
        ZipOutputStream(FileOutputStream(archive)).use { output ->
            entries.forEach { (name, content) ->
                output.putNextEntry(ZipEntry(name))
                output.write(content.toByteArray())
                output.closeEntry()
            }
        }
        return archive
    }

    private fun PushFilesWorker.Execution.completedResult(): PushProtocol.Result =
        (outcome as? PushFilesWorker.Outcome.Completed)?.result
            ?: error("Expected a completed worker outcome, got $outcome")

    private fun PushFilesWorker.Execution.interruptedOutcome(): PushFilesWorker.Outcome.Interrupted =
        outcome as? PushFilesWorker.Outcome.Interrupted
            ?: error("Expected an interrupted worker outcome, got $outcome")

    private fun command(
        artifactUrl: String = "http://server/artifacts/value",
        artifactSize: Long = 42,
        artifactSha256: String = "a".repeat(64),
    ) = pushTestCommand(
        artifactUrl = artifactUrl,
        artifactSize = artifactSize,
        artifactSha256 = artifactSha256,
        revision = 7L,
        artifactEtag = "\"v1\"",
    )

    private fun worker(
        work: File,
        destinationProvider: ((String) -> File)? = null,
        retryDelay: (Long) -> Unit = { Thread.sleep(it) },
        monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
        noProgressTimeoutMs: Long = PushFilesWorker.DOWNLOAD_NO_PROGRESS_TIMEOUT_MS,
        digestFactory: (File) -> PartialFileDigest = ::PartialFileDigest,
    ) = PushFilesWorker(
        hasExternalStorageAccess = { true },
        attemptDirectoryProvider = { work },
        destinationProvider = destinationProvider,
        retryDelay = retryDelay,
        monotonicMillis = monotonicMillis,
        noProgressTimeoutMs = noProgressTimeoutMs,
        digestFactory = digestFactory,
    )

    private fun workerCallbacks(
        events: MutableList<String>? = null,
        onTransferComplete: (Long) -> Unit = { events?.add("transfer") },
        onValidated: () -> Unit = { events?.add("validated") },
        onValidationStart: () -> Unit = { events?.add("validation_start") },
        beforeApply: () -> Boolean = { events?.add("before_apply"); true },
    ) = PushFilesWorker.Callbacks(
        onTransferComplete = onTransferComplete,
        onValidated = onValidated,
        onValidationStart = onValidationStart,
        beforeApply = beforeApply,
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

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

    private fun partialHttpResponse(
        bytes: ByteArray, start: Int, etag: String, endInclusive: Int = bytes.lastIndex,
    ) = response(
        "HTTP/1.1 206 Partial Content\r\nContent-Length: ${endInclusive - start + 1}\r\n" +
            "Content-Range: bytes $start-$endInclusive/${bytes.size}\r\nETag: $etag",
        bytes.copyOfRange(start, endInclusive + 1),
    )

    private fun seedResume(
        work: File,
        command: PushProtocol.Command,
        bytes: ByteArray,
        etag: String = "\"v1\"",
    ) {
        work.mkdirs()
        File(work, "artifact.part").writeBytes(bytes)
        File(work, "metadata.json").writeText(
            JSONObject().apply {
                put("job_id", command.jobId)
                put("attempt", command.attempt)
                put("revision", command.revision)
                put("artifact_id", command.artifactId)
                put("artifact_size", command.artifactSize)
                put("artifact_sha256", command.artifactSha256)
                put("artifact_etag", etag)
            }.toString(),
        )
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

    @Test
    fun `validated resume offset accepts an exact partial and a refreshed locator`() {
        val work = File(tmp.root, "validated-offset-work")
        val command = command(artifactSize = 100).copy(artifactEtag = "\"v1\"")
        seedResume(work, command, ByteArray(40))
        val worker = PushFilesWorker(
            hasExternalStorageAccess = { true },
            attemptDirectoryProvider = { work },
        )

        assertEquals(40L, worker.validatedResumeOffset(command))
        assertEquals(
            40L,
            worker.validatedResumeOffset(command.copy(artifactUrl = "http://new-server/artifact.zip")),
        )
        assertTrue(File(work, "artifact.part").renameTo(File(work, "artifact.zip")))
        assertEquals(0L, worker.validatedResumeOffset(command))
        File(work, "artifact.zip").writeBytes(ByteArray(100))
        assertEquals(100L, worker.validatedResumeOffset(command))
    }

    @Test
    fun `validated resume offset rejects untrusted partial metadata and lengths`() {
        val work = File(tmp.root, "invalid-offset-work")
        val command = command(artifactSize = 100).copy(revision = 7L, artifactEtag = "\"v1\"")
        val worker = PushFilesWorker(
            hasExternalStorageAccess = { true },
            attemptDirectoryProvider = { work },
        )

        fun offsetAfter(change: (JSONObject) -> Unit): Long {
            seedResume(work, command, ByteArray(40))
            val metadataFile = File(work, "metadata.json")
            val metadata = JSONObject(metadataFile.readText())
            change(metadata)
            metadataFile.writeText(metadata.toString())
            return worker.validatedResumeOffset(command)
        }

        assertEquals(0L, offsetAfter { it.put("job_id", UUID.randomUUID().toString()) })
        assertEquals(0L, offsetAfter { it.put("attempt", 2) })
        assertEquals(0L, offsetAfter { it.put("revision", 8L) })
        assertEquals(0L, offsetAfter { it.put("artifact_id", UUID.randomUUID().toString()) })
        assertEquals(0L, offsetAfter { it.put("artifact_size", 101L) })
        assertEquals(0L, offsetAfter { it.put("artifact_sha256", "b".repeat(64)) })
        assertEquals(0L, offsetAfter { it.put("artifact_etag", "\"v2\"") })
        assertEquals(0L, offsetAfter { it.remove("artifact_etag") })
        assertEquals(0L, offsetAfter { it.put("artifact_etag", "W/\"v1\"") })
        assertEquals(0L, offsetAfter { it.put("job_id", JSONObject.NULL) })

        seedResume(work, command.copy(artifactEtag = null), ByteArray(40), etag = "")
        assertEquals(0L, worker.validatedResumeOffset(command.copy(artifactEtag = null)))
        File(work, "metadata.json").writeText("not-json")
        assertEquals(0L, worker.validatedResumeOffset(command))
        File(work, "metadata.json").delete()
        assertEquals(0L, worker.validatedResumeOffset(command))

        seedResume(work, command, ByteArray(101))
        assertEquals(0L, worker.validatedResumeOffset(command))
    }

    private fun artifactServer(content: ByteArray) = OneShotServer(
        status = 200,
        headers = "Content-Length: ${content.size}\r\nETag: \"v1\"",
        body = content,
    )

    private fun OneShotServer(
        status: Int,
        headers: String,
        body: ByteArray = byteArrayOf(),
    ) = TestHttpServer(
        listOf(response("HTTP/1.1 $status Test\r\n$headers", body)),
    )

    private fun retryServer(content: ByteArray, failures: Int) = TestHttpServer(
        buildList {
            repeat(failures) {
                add(response("HTTP/1.1 503 Retry\r\nContent-Length: 0"))
            }
            add(
                response(
                    "HTTP/1.1 200 OK\r\nContent-Length: ${content.size}\r\nETag: \"v1\"",
                    content,
                ),
            )
        },
    )

    private fun response(head: String, body: ByteArray = byteArrayOf()) =
        head.trimEnd('\r', '\n').toByteArray(Charsets.US_ASCII) to body

    private class TestHttpServer(
        private val responses: List<Pair<ByteArray, ByteArray>>,
    ) : AutoCloseable {
        private val server = ServerSocket(0, responses.size, InetAddress.getLoopbackAddress())
        val url = "http://127.0.0.1:${server.localPort}/artifact.zip"
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val request: String get() = requests.firstOrNull().orEmpty()
        @Volatile var responseBytesWritten = 0
            private set

        private val thread = Thread({
            try {
                responses.forEach { (head, body) ->
                    server.accept().use { client ->
                        val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
                        requests += buildList {
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                add(line)
                            }
                        }.joinToString("\n")
                        client.getOutputStream().use { output ->
                            output.write(head)
                            output.write("\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            output.write(body)
                            output.flush()
                            responseBytesWritten += body.size
                        }
                    }
                }
            } catch (error: SocketException) {
                if (!server.isClosed) throw error
            }
        }, "push-worker-test-http").apply { start() }

        override fun close() {
            server.close()
            thread.join(5_000)
        }
    }

    @Test
    fun `missing all-files access returns a stable permission failure before file work`() {
        val work = File(tmp.root, "permission-denied")
        var callbackInvoked = false
        val execution = PushFilesWorker(
            hasExternalStorageAccess = { false },
            attemptDirectoryProvider = { work },
        ).execute(
            command(),
            PushFilesWorker.Callbacks(
                onTransferComplete = { callbackInvoked = true },
                onValidated = { callbackInvoked = true },
                beforeApply = { callbackInvoked = true; true },
            ),
        )

        assertEquals("fail", execution.completedResult().status)
        assertEquals(
            PushFilesWorker.EXTERNAL_STORAGE_PERMISSION_FAILURE,
            execution.completedResult().failureCode,
        )
        assertEquals(
            PushFilesWorker.EXTERNAL_STORAGE_PERMISSION_DETAIL,
            execution.completedResult().detail,
        )
        assertFalse(callbackInvoked)
        assertFalse(work.exists())
    }

    @Test
    fun `validation starts before verified completion and apply`() {
        val archive = zip("content.txt" to "verified").readBytes()
        val destination = tmp.newFolder("sha-match-destination")
        val work = File(tmp.root, "sha-match-work")
        val callbacks = mutableListOf<String>()

        artifactServer(archive).use { server ->
            val execution = worker(work, { destination }).execute(
                command(
                    artifactUrl = server.url,
                    artifactSize = archive.size.toLong(),
                    artifactSha256 = sha256(archive).uppercase(),
                ),
                workerCallbacks(callbacks),
            )

            assertEquals("success", execution.completedResult().status)
        }
        assertEquals(listOf("validation_start", "transfer", "validated", "before_apply"), callbacks)
        assertEquals("verified", File(destination, "content.txt").readText())
    }

    @Test
    fun `validated partial resumes with a strict range and if-match request`() {
        val archive = zip("content.txt" to "resume-proof").readBytes()
        val split = archive.size / 2
        val destination = tmp.newFolder("resume-destination")
        val work = File(tmp.root, "resume-work")
        val remaining = archive.copyOfRange(split, archive.size)
        OneShotServer(
            status = 206,
            headers = "ETag: \"v1\"\r\nContent-Range: bytes $split-${archive.lastIndex}/${archive.size}\r\nContent-Length: ${remaining.size}",
            body = remaining,
        ).use { server ->
            val command = command(
                artifactUrl = server.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            )
            seedResume(work, command, archive.copyOfRange(0, split))
            val execution = worker(work, { destination }).execute(command, workerCallbacks())
            assertEquals("success", execution.completedResult().status)
            assertTrue(server.request.contains("Range: bytes=$split-"))
            assertTrue(server.request.contains("If-Match: \"v1\""))
            assertEquals(remaining.size, server.responseBytesWritten)
            assertEquals("resume-proof", File(destination, "content.txt").readText())
        }
    }

    @Test
    fun `ZIP resume completes when a range ends before the artifact`() {
        val archive = zip("content.txt" to "split-range-proof").readBytes()
        val firstSplit = archive.size / 3
        val secondSplit = archive.size * 2 / 3
        val destination = tmp.newFolder("zip-split-range-destination")
        val work = File(tmp.root, "zip-split-range-work")
        val responses = listOf(
            partialHttpResponse(archive, firstSplit, "\"v1\"", secondSplit - 1),
            partialHttpResponse(archive, secondSplit, "\"v1\""),
        )
        TestHttpServer(responses).use { server ->
            val command = command(
                artifactUrl = server.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            )
            seedResume(work, command, archive.copyOfRange(0, firstSplit))
            val result = worker(work, { destination }, retryDelay = {})
                .execute(command, workerCallbacks()).completedResult()

            assertEquals(result.detail, "success", result.status)
            assertTrue(server.requests[0].contains("Range: bytes=$firstSplit-"))
            assertTrue(server.requests[1].contains("Range: bytes=$secondSplit-"))
            assertEquals("split-range-proof", File(destination, "content.txt").readText())
        }
    }

    @Test
    fun `fresh locator resumes an exact partial after server authority changes`() {
        val archive = zip("content.txt" to "new-authority").readBytes()
        val split = archive.size / 2
        val destination = tmp.newFolder("new-authority-destination")
        val work = File(tmp.root, "new-authority-work")
        val oldCommand = command(
            artifactUrl = "http://old-server/artifact.zip",
            artifactSize = archive.size.toLong(),
            artifactSha256 = sha256(archive),
        ).copy(revision = 7, artifactEtag = "\"v1\"")
        seedResume(work, oldCommand, archive.copyOfRange(0, split))
        val remaining = archive.copyOfRange(split, archive.size)

        OneShotServer(
            status = 206,
            headers = "ETag: \"v1\"\r\nContent-Range: bytes $split-${archive.lastIndex}/${archive.size}\r\nContent-Length: ${remaining.size}",
            body = remaining,
        ).use { server ->
            val command = oldCommand.copy(artifactUrl = server.url)
            val execution = worker(work, { destination }).execute(command, workerCallbacks())

            assertEquals("success", execution.completedResult().status)
            assertTrue(server.request.contains("Range: bytes=$split-"))
            assertEquals("new-authority", File(destination, "content.txt").readText())
            // The locator always comes from the command, so metadata never stores it.
            assertFalse(JSONObject(File(work, "metadata.json").readText()).has("artifact_url"))
        }
    }

    @Test
    fun `transient server failures use bounded exponential retries`() {
        val archive = zip("content.txt" to "retried").readBytes()
        val destination = tmp.newFolder("retry-destination")
        val work = File(tmp.root, "retry-work")
        val delays = mutableListOf<Long>()

        retryServer(archive, failures = 3).use { server ->
            val execution = worker(
                work,
                { destination },
                retryDelay = { delay -> delays += delay },
            ).execute(
                command(
                    artifactUrl = server.url,
                    artifactSize = archive.size.toLong(),
                    artifactSha256 = sha256(archive),
                ),
                workerCallbacks(),
            )

            assertEquals("success", execution.completedResult().status)
            assertEquals(4, server.requests.size)
            assertEquals(listOf(1_000L, 2_000L, 4_000L), delays)
            assertEquals("retried", File(destination, "content.txt").readText())
        }
    }

    @Test
    fun `in-execution range retry keeps the incremental digest without rereading`() {
        val content = java.util.Random(6).let { random ->
            CharArray(100_000) { (' '.code + random.nextInt(90)).toChar() }.concatToString()
        }
        val archive = zip("content.txt" to content).readBytes()
        val split = archive.size / 2
        val destination = tmp.newFolder("digest-retry-destination")
        val digests = mutableListOf<PartialFileDigest>()

        TestHttpServer(
            listOf(
                response("HTTP/1.1 200 OK\r\nETag: \"v1\"\r\nContent-Length: ${archive.size}", archive.copyOfRange(0, split)),
                response(
                    "HTTP/1.1 206 Partial Content\r\nETag: \"v1\"\r\n" +
                        "Content-Range: bytes $split-${archive.lastIndex}/${archive.size}\r\n" +
                        "Content-Length: ${archive.size - split}",
                    archive.copyOfRange(split, archive.size),
                ),
            ),
        ).use { server ->
            val execution = worker(
                File(tmp.root, "digest-retry-work"),
                { destination },
                retryDelay = {},
                digestFactory = { file -> PartialFileDigest(file).also { digests += it } },
            ).execute(
                command(
                    artifactUrl = server.url,
                    artifactSize = archive.size.toLong(),
                    artifactSha256 = sha256(archive),
                ),
                workerCallbacks(),
            )

            assertEquals("success", execution.completedResult().status)
            assertTrue(server.requests[1].contains("Range: bytes=$split-"))
            assertEquals(archive.size, server.responseBytesWritten)
            assertEquals(1, digests.size)
            assertEquals(0L, digests.single().rehashedBytes)
            assertEquals(content, File(destination, "content.txt").readText())
        }
    }

    @Test
    fun `metadata written with earlier locator and timestamp fields still resumes`() {
        val archive = zip("content.txt" to "coordinator-authorized").readBytes()
        val split = archive.size / 2
        val destination = tmp.newFolder("expired-metadata-destination")
        val work = File(tmp.root, "expired-metadata-work")
        val remaining = archive.copyOfRange(split, archive.size)
        OneShotServer(
            status = 206,
            headers = "ETag: \"v1\"\r\nContent-Range: bytes $split-${archive.lastIndex}/${archive.size}\r\nContent-Length: ${remaining.size}",
            body = remaining,
        ).use { server ->
            val command = command(
                artifactUrl = server.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            ).copy(revision = 7L)
            seedResume(work, command, archive.copyOfRange(0, split))
            val metadata = JSONObject(File(work, "metadata.json").readText())
            metadata.put("artifact_url", "http://old-server/artifact.zip")
            metadata.put("created_at", 1L)
            metadata.put("updated_at", 1L)
            metadata.put("retention_deadline", System.currentTimeMillis() - 1)
            File(work, "metadata.json").writeText(metadata.toString())

            val execution = worker(work, { destination }).execute(command, workerCallbacks())

            assertEquals("success", execution.completedResult().status)
            assertTrue(server.request.contains("Range: bytes=$split-"))
            assertEquals("coordinator-authorized", File(destination, "content.txt").readText())
        }
    }

    @Test
    fun `retry budget exhaustion retains a partial for later exact range authorization`() {
        val archive = zip("content.txt" to "resumed-after-outage").readBytes()
        val split = archive.size / 2
        val destination = tmp.newFolder("retry-exhausted-destination")
        val work = File(tmp.root, "retry-exhausted-work")
        val delays = mutableListOf<Long>()
        var now = 0L

        retryServer(archive, failures = 10).use { unavailable ->
            val command = command(
                artifactUrl = unavailable.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            ).copy(revision = 7L)
            seedResume(work, command, archive.copyOfRange(0, split))
            val execution = worker(
                work,
                { destination },
                retryDelay = { delay -> delays += delay; now += delay },
                monotonicMillis = { now },
            ).execute(command, workerCallbacks())

            val interrupted = execution.interruptedOutcome()
            assertEquals("download_failed", interrupted.failureCode)
            assertEquals("download_interrupted", interrupted.reason)
            assertEquals(split.toLong(), File(work, "artifact.part").length())
            assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L, 8_000L, 8_000L, 8_000L, 8_000L, 5_000L), delays)
        }

        val remaining = archive.copyOfRange(split, archive.size)
        OneShotServer(
            status = 206,
            headers = "ETag: \"v1\"\r\nContent-Range: bytes $split-${archive.lastIndex}/${archive.size}\r\nContent-Length: ${remaining.size}",
            body = remaining,
        ).use { resumed ->
            val resumedCommand = command(
                artifactUrl = resumed.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            ).copy(revision = 7L)
            // Keep the exact durable identity while refreshing only its locator.
            val original = JSONObject(File(work, "metadata.json").readText())
            resumedCommand.copy(
                jobId = original.getString("job_id"),
                artifactId = original.getString("artifact_id"),
            ).also { exact ->
                val execution = worker(work, { destination }).execute(exact, workerCallbacks())
                assertEquals("success", execution.completedResult().status)
            }
            assertTrue(resumed.request.contains("Range: bytes=$split-"))
            assertEquals("resumed-after-outage", File(destination, "content.txt").readText())
        }
    }

    @Test
    fun `complete metadata bound partial validates and applies without HTTP`() {
        val archive = zip("content.txt" to "complete-local").readBytes()
        val destination = tmp.newFolder("complete-local-destination")
        val work = File(tmp.root, "complete-local-work")
        val callbacks = mutableListOf<String>()
        val digests = mutableListOf<PartialFileDigest>()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val command = command(
                artifactUrl = "http://127.0.0.1:${server.localPort}/artifact.zip",
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            )
            seedResume(work, command, archive)
            val execution = worker(
                work,
                { destination },
                noProgressTimeoutMs = 250L,
                digestFactory = { file -> PartialFileDigest(file).also { digests += it } },
            ).execute(command, workerCallbacks(callbacks))

            assertEquals("success", execution.completedResult().status)
            assertTrue(execution.outcome is PushFilesWorker.Outcome.Completed)
            server.soTimeout = 100
            assertThrows(SocketTimeoutException::class.java) { server.accept().use {} }
            assertEquals(listOf("validation_start", "transfer", "validated", "before_apply"), callbacks)
            assertEquals(archive.size.toLong(), digests.single().rehashedBytes)
            assertFalse(File(work, "artifact.part").exists())
            assertArrayEquals(archive, File(work, "artifact.zip").readBytes())
            assertEquals("complete-local", File(destination, "content.txt").readText())
        }
    }

    @Test
    fun `same size corrupt complete partial fails SHA before extraction without HTTP`() {
        val archive = zip("content.txt" to "complete-corrupt").readBytes()
        val work = File(tmp.root, "complete-corrupt-work")
        val callbacks = mutableListOf<String>()
        val command = command(
            artifactSize = archive.size.toLong(),
            artifactSha256 = sha256(archive),
        )
        seedResume(work, command, archive.clone().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
        val execution = worker(
            work,
            monotonicMillis = { error("A complete partial must not start an HTTP deadline") },
        ).execute(command, workerCallbacks(callbacks))

        assertEquals("artifact_identity_mismatch", execution.completedResult().failureCode)
        assertTrue(execution.outcome is PushFilesWorker.Outcome.Completed)
        assertEquals(listOf("validation_start"), callbacks)
        assertFalse(File(work, "artifact.part").exists())
        assertFalse(File(work, "metadata.json").exists())
        assertFalse(File(work, "artifact.zip").exists())
        assertFalse(File(work, "staging").exists())
    }

    @Test
    fun `complete saved bytes at idle expiry validate without retry or Resume`() {
        val archive = zip("content.txt" to "complete-at-expiry").readBytes()
        for (corrupt in listOf(false, true)) {
            val work = File(tmp.root, "complete-at-expiry-work-$corrupt")
            val destination = tmp.newFolder("complete-at-expiry-destination-$corrupt")
            val callbacks = mutableListOf<String>()
            val delays = mutableListOf<Long>()
            val body = archive.clone().apply {
                if (corrupt) this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte()
            }
            OneShotServer(200, "ETag: \"v1\"\r\nContent-Length: ${body.size}", body).use { server ->
                val command = command(
                    artifactUrl = server.url,
                    artifactSize = archive.size.toLong(),
                    artifactSha256 = sha256(archive),
                )
                val execution = worker(
                    work, { destination },
                    monotonicMillis = {
                        if (File(work, "artifact.part").length() == archive.size.toLong()) 60_000L else 0L
                    },
                    retryDelay = { delays += it },
                ).execute(command, workerCallbacks(callbacks))

                assertTrue(execution.outcome is PushFilesWorker.Outcome.Completed)
                assertTrue(delays.isEmpty())
                assertFalse(File(work, "artifact.part").exists())
                if (corrupt) {
                    assertEquals("artifact_identity_mismatch", execution.completedResult().failureCode)
                    assertEquals(listOf("validation_start"), callbacks)
                    assertFalse(File(work, "metadata.json").exists())
                    assertFalse(File(work, "artifact.zip").exists())
                    assertFalse(File(destination, "content.txt").exists())
                } else {
                    assertEquals("success", execution.completedResult().status)
                    assertEquals(listOf("validation_start", "transfer", "validated", "before_apply"), callbacks)
                    assertEquals("complete-at-expiry", File(destination, "content.txt").readText())
                }
            }
        }
    }

    @Test
    fun `incomplete saved bytes at idle expiry remain interrupted`() {
        val archive = zip("content.txt" to "incomplete-at-expiry").readBytes()
        val prefix = archive.copyOfRange(0, archive.size / 2)
        val work = File(tmp.root, "incomplete-at-expiry-work")
        val callbacks = mutableListOf<String>()
        val delays = mutableListOf<Long>()
        OneShotServer(200, "ETag: \"v1\"\r\nContent-Length: ${archive.size}", prefix).use { server ->
            val execution = worker(
                work, { tmp.newFolder("incomplete-at-expiry-destination") },
                monotonicMillis = { if (File(work, "artifact.part").length() > 0L) 60_000L else 0L },
                retryDelay = { delays += it },
            ).execute(
                command(artifactUrl = server.url, artifactSize = archive.size.toLong(), artifactSha256 = sha256(archive)),
                workerCallbacks(callbacks),
            )
            assertEquals("download_interrupted", execution.interruptedOutcome().reason)
            assertTrue(callbacks.isEmpty())
            assertTrue(delays.isEmpty())
            assertArrayEquals(prefix, File(work, "artifact.part").readBytes())
            assertFalse(File(work, "artifact.zip").exists())
        }
    }

    @Test
    fun `complete bytes after framing IO failure validate without retry or backoff`() {
        val archive = zip("content.txt" to "complete-before-framing-error").readBytes()
        val work = File(tmp.root, "complete-framing-work")
        val destination = tmp.newFolder("complete-framing-destination")
        val delays = mutableListOf<Long>()
        val callbacks = mutableListOf<String>()
        for (corrupt in listOf(false, true)) {
            val body = archive.clone().apply {
                if (corrupt) this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte()
            }
            val framed = (body.size.toString(16) + "\r\n").toByteArray() + body + "\r\ninvalid-chunk\r\n".toByteArray()
            OneShotServer(200, "ETag: \"v1\"\r\nTransfer-Encoding: chunked", framed).use { server ->
                val execution = worker(work, { destination }, retryDelay = { delays += it }).execute(
                    command(artifactUrl = server.url, artifactSize = archive.size.toLong(), artifactSha256 = sha256(archive)),
                    workerCallbacks(callbacks),
                )

                assertTrue(delays.isEmpty())
                assertTrue(execution.outcome is PushFilesWorker.Outcome.Completed)
                if (corrupt) {
                    assertEquals("artifact_identity_mismatch", execution.completedResult().failureCode)
                    assertEquals(listOf("validation_start"), callbacks)
                    assertFalse(File(work, "artifact.part").exists())
                    assertFalse(File(work, "metadata.json").exists())
                    assertEquals("complete-before-framing-error", File(destination, "content.txt").readText())
                } else {
                    assertEquals("success", execution.completedResult().status)
                    assertEquals(listOf("validation_start", "transfer", "validated", "before_apply"), callbacks)
                }
                callbacks.clear()
            }
        }
    }

    @Test
    fun `complete partial with stale metadata is redownloaded rather than reused`() {
        val archive = zip("content.txt" to "fresh-assignment").readBytes()
        val work = File(tmp.root, "complete-stale-work")
        val destination = tmp.newFolder("complete-stale-destination")
        artifactServer(archive).use { server ->
            val command = command(
                artifactUrl = server.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            )
            seedResume(work, command.copy(revision = command.revision + 1), archive)
            val execution = worker(work, { destination }).execute(command, workerCallbacks())

            assertEquals("success", execution.completedResult().status)
            assertTrue(server.request.contains("GET /artifact.zip"))
            assertFalse(server.request.contains("Range:"))
            assertEquals("fresh-assignment", File(destination, "content.txt").readText())
        }
    }

    @Test
    fun `ETag mismatch rejects a resumed response and discards the partial`() {
        val archive = zip("content.txt" to "etag-mismatch").readBytes()
        val split = archive.size / 2
        val remaining = archive.copyOfRange(split, archive.size)
        val work = File(tmp.root, "etag-mismatch-work")
        OneShotServer(
            status = 206,
            headers = "ETag: \"v2\"\r\nContent-Range: bytes $split-${archive.lastIndex}/${archive.size}\r\nContent-Length: ${remaining.size}",
            body = remaining,
        ).use { server ->
            val command = command(
                artifactUrl = server.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            ).copy(revision = 7L)
            seedResume(work, command, archive.copyOfRange(0, split))
            val execution = worker(work).execute(command, workerCallbacks())

            assertEquals("fail", execution.completedResult().status)
            assertEquals("artifact_identity_mismatch", execution.completedResult().failureCode)
            assertTrue(execution.outcome is PushFilesWorker.Outcome.Completed)
            assertFalse(File(work, "artifact.part").exists())
        }
    }

    @Test
    fun `verified completed artifact resumes apply without another download`() {
        val archive = zip("content.txt" to "already-complete").readBytes()
        val destination = tmp.newFolder("completed-artifact-destination")
        val work = File(tmp.root, "completed-artifact-work")
        val command = command(
            artifactUrl = "http://127.0.0.1:1/must-not-connect",
            artifactSize = archive.size.toLong(),
            artifactSha256 = sha256(archive),
        )
        seedResume(work, command, byteArrayOf())
        File(work, "artifact.part").delete()
        File(work, "artifact.zip").writeBytes(archive)

        val execution = worker(work, { destination }).execute(command, workerCallbacks())

        assertEquals("success", execution.completedResult().status)
        assertEquals("already-complete", File(destination, "content.txt").readText())
    }

    @Test
    fun `ignored range response replaces rather than appends to the partial`() {
        val archive = zip("content.txt" to "range-ignored").readBytes()
        val split = archive.size / 2
        val destination = tmp.newFolder("ignored-range-destination")
        val work = File(tmp.root, "ignored-range-work")
        OneShotServer(
            status = 200,
            headers = "ETag: \"v1\"\r\nContent-Length: ${archive.size}",
            body = archive,
        ).use { server ->
            val command = command(
                artifactUrl = server.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            )
            seedResume(work, command, archive.copyOfRange(0, split))
            val execution = worker(work, { destination }).execute(command, workerCallbacks())

            assertEquals("success", execution.completedResult().status)
            assertTrue(server.request.contains("Range: bytes=$split-"))
            assertEquals("range-ignored", File(destination, "content.txt").readText())
        }
    }

    @Test
    fun `precondition failure rejects and discards the partial`() {
        val archive = zip("content.txt" to "old").readBytes()
        val split = archive.size / 2
        val work = File(tmp.root, "precondition-work")
        OneShotServer(status = 412, headers = "ETag: \"v2\"\r\nContent-Length: 0").use { server ->
            val command = command(
                artifactUrl = server.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            ).copy(revision = 7L)
            seedResume(work, command, archive.copyOfRange(0, split))
            val execution = worker(work).execute(command, workerCallbacks())

            assertEquals("fail", execution.completedResult().status)
            assertEquals("artifact_identity_mismatch", execution.completedResult().failureCode)
            assertTrue(execution.outcome is PushFilesWorker.Outcome.Completed)
            assertFalse(File(work, "artifact.part").exists())
            // A new worker after an unsaved terminal result must not report these bytes.
            assertEquals(0L, PushFilesWorker({ true }, { work }).validatedResumeOffset(command))
        }
    }

    @Test
    fun `unavailable bytes wait for terminal cleanup while revoked lease remains interrupted`() {
        val archive = zip("content.txt" to "retained-prefix").readBytes()
        val prefix = archive.copyOfRange(0, archive.size / 2)
        for (status in listOf(404, 410, 409)) {
            val work = File(tmp.root, "retained-$status")
            val headers = "Content-Length: 0" +
                if (status == 409) "\r\nX-Push-Lease-Status: revoked" else ""
            OneShotServer(status, headers).use { server ->
                val command = command(
                    artifactUrl = server.url,
                    artifactSize = archive.size.toLong(),
                    artifactSha256 = sha256(archive),
                )
                seedResume(work, command, prefix)
                val worker = PushFilesWorker({ true }, { work })
                val execution = worker.execute(command, PushFilesWorker.Callbacks({}, {}, beforeApply = { true }))

                assertArrayEquals(prefix, File(work, "artifact.part").readBytes())
                assertEquals(prefix.size.toLong(), worker.validatedResumeOffset(command))
                if (status == 409) {
                    val interrupted = execution.interruptedOutcome()
                    assertEquals("server_lease_revoked", interrupted.reason)
                    assertEquals("push_lease_revoked", interrupted.failureCode)
                } else {
                    assertEquals("fail", execution.completedResult().status)
                    assertEquals("artifact_unavailable", execution.completedResult().failureCode)
                    assertTrue(execution.outcome is PushFilesWorker.Outcome.Completed)
                    worker.cleanup(execution.workDirectory)
                    assertFalse(work.exists())
                    assertEquals(0L, worker.validatedResumeOffset(command))
                }
            }
        }
    }

    @Test
    fun `invalid resume responses retain the exact prefix and require manual resume`() {
        val archive = zip("content.txt" to "invalid-response-headers").readBytes()
        val split = archive.size / 2
        val prefix = archive.copyOfRange(0, split)
        val remaining = archive.copyOfRange(split, archive.size)
        val etag = "ETag: \"v1\""
        val range = "Content-Range: bytes $split-${archive.lastIndex}/${archive.size}"
        val length = "Content-Length: ${remaining.size}"
        data class Case(val name: String, val status: Int, val headers: String, val body: ByteArray)
        fun invalid(name: String, status: Int, headers: String, body: ByteArray = remaining) =
            Case(name, status, headers, body)
        val cases = listOf(
            invalid("missing ETag", 206, "$range\r\n$length"),
            invalid("weak ETag", 206, "ETag: W/\"v1\"\r\n$range\r\n$length"),
            invalid("encoded body", 206, "$etag\r\n$range\r\n$length\r\nContent-Encoding: gzip"),
            invalid("missing length", 206, "$etag\r\n$range"),
            invalid("wrong length", 206, "$etag\r\n$range\r\nContent-Length: ${remaining.size + 1}"),
            invalid("wrong range start", 206, "$etag\r\nContent-Range: bytes 0-${remaining.lastIndex}/${archive.size}\r\n$length"),
            invalid("wrong range total", 206, "$etag\r\nContent-Range: bytes $split-${archive.lastIndex}/${archive.size + 1}\r\n$length"),
            invalid("range ignored", 200, "$etag\r\n$length"),
            invalid("malformed range", 206, "$etag\r\nContent-Range: bytes invalid\r\n$length"),
            invalid(
                "range ends at total",
                206,
                "$etag\r\nContent-Range: bytes $split-${archive.size}/${archive.size}\r\nContent-Length: ${remaining.size + 1}",
                remaining + byteArrayOf(0),
            ),
            invalid(
                "416 for incomplete prefix",
                416,
                "$etag\r\nContent-Range: bytes */${archive.size}\r\nContent-Length: 0",
                byteArrayOf(),
            ),
            invalid("malformed 416 range", 416, "$etag\r\nContent-Range: bytes invalid\r\nContent-Length: 0", byteArrayOf()),
        )
        cases.forEach { case ->
            val work = File(tmp.root, "invalid-resume-${case.name.replace(' ', '-')}")
            val command = command(
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            ).copy(revision = 7L, artifactEtag = "\"v1\"")
            seedResume(work, command, prefix)
            val retryDelays = mutableListOf<Long>()
            OneShotServer(status = case.status, headers = case.headers, body = case.body).use { server ->
                val execution = PushFilesWorker(
                    hasExternalStorageAccess = { true },
                    attemptDirectoryProvider = { work },
                    retryDelay = { retryDelays += it },
                ).execute(
                    command.copy(artifactUrl = server.url),
                    PushFilesWorker.Callbacks({}, {}, beforeApply = { true }),
                )

                val interrupted = execution.interruptedOutcome()
                assertEquals(case.name, "download_interrupted", interrupted.reason)
                assertEquals(case.name, "download_failed", interrupted.failureCode)
                assertArrayEquals(case.name, prefix, File(work, "artifact.part").readBytes())
                assertTrue(case.name, File(work, "metadata.json").isFile)
                assertTrue(case.name, retryDelays.isEmpty())
                assertTrue(case.name, server.request.contains("Range: bytes=$split-"))
            }
        }
    }

    @Test
    fun `non identity content encoding is rejected before downloading`() {
        val archive = zip("content.txt" to "encoded").readBytes()
        val work = File(tmp.root, "encoded-response-work")
        OneShotServer(
            status = 200,
            headers = "ETag: \"v1\"\r\nContent-Encoding: gzip\r\nContent-Length: ${archive.size}",
            body = archive,
        ).use { server ->
            val command = command(
                artifactUrl = server.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            )
            val execution = worker(work).execute(command, workerCallbacks())

            assertEquals("artifact_identity_mismatch", execution.completedResult().failureCode)
            assertFalse(File(work, "artifact.part").exists())
        }
    }

    @Test
    fun `initial job response without a strong etag is rejected`() {
        val archive = zip("content.txt" to "missing-etag").readBytes()
        val work = File(tmp.root, "missing-etag-work")
        OneShotServer(
            status = 200,
            headers = "Content-Length: ${archive.size}",
            body = archive,
        ).use { server ->
            val command = command(
                artifactUrl = server.url,
                artifactSize = archive.size.toLong(),
                artifactSha256 = sha256(archive),
            )
            val execution = worker(work).execute(command, workerCallbacks())

            assertEquals("fail", execution.completedResult().status)
            assertEquals("artifact_identity_mismatch", execution.completedResult().failureCode)
            assertFalse(File(work, "artifact.part").exists())
        }
    }

    @Test
    fun `artifact download is not limited by the extracted byte ceiling`() {
        val archive = zip("content.txt" to "larger-than-extracted-limit").readBytes()
        val callbacks = mutableListOf<String>()

        artifactServer(archive).use { server ->
            val execution = PushFilesWorker(
                hasExternalStorageAccess = { true },
                attemptDirectoryProvider = { File(tmp.root, "artifact-over-extracted-limit") },
                destinationProvider = { throw AssertionError("validation must fail before apply") },
                maxExtractedBytes = 1,
            ).execute(
                command(
                    artifactUrl = server.url,
                    artifactSize = archive.size.toLong(),
                    artifactSha256 = sha256(archive),
                ),
                PushFilesWorker.Callbacks(
                    onTransferComplete = { callbacks += "transfer" },
                    onValidated = { callbacks += "validated" },
                    beforeApply = { callbacks += "apply_checkpoint"; true },
                    onValidationStart = { callbacks += "validation_start" },
                ),
            )

            assertEquals("fail", execution.completedResult().status)
            assertEquals("validation_failed", execution.completedResult().failureCode)
        }
        assertEquals(listOf("validation_start", "transfer"), callbacks)
    }

    @Test
    fun `failed applying checkpoint prevents destination mutation`() {
        val archive = zip("content.txt" to "verified-but-not-applied").readBytes()
        val destination = tmp.newFolder("apply-checkpoint-destination")
        val sentinel = File(destination, "existing.txt").apply { writeText("unchanged") }
        val checkpointCalls = mutableListOf<String>()

        artifactServer(archive).use { server ->
            val execution = worker(
                File(tmp.root, "apply-checkpoint-work"),
                { destination },
            ).execute(
                command(
                    artifactUrl = server.url,
                    artifactSize = archive.size.toLong(),
                    artifactSha256 = sha256(archive),
                ),
                PushFilesWorker.Callbacks(
                    onTransferComplete = {},
                    onValidated = {},
                    beforeApply = { checkpointCalls += "checkpoint"; false },
                ),
            )

            assertEquals("fail", execution.completedResult().status)
            assertEquals("client_persistence_unavailable", execution.completedResult().failureCode)
            assertTrue(execution.outcome is PushFilesWorker.Outcome.Completed)
        }
        assertEquals(listOf("checkpoint"), checkpointCalls)
        assertEquals("unchanged", sentinel.readText())
        assertFalse(File(destination, "content.txt").exists())
    }

    @Test
    fun `mismatched artifact SHA stops before callbacks and destination changes`() {
        val archive = zip("content.txt" to "untrusted").readBytes()
        val destination = tmp.newFolder("sha-mismatch-destination")
        val sentinel = File(destination, "existing.txt").apply { writeText("unchanged") }
        val work = File(tmp.root, "sha-mismatch-work")
        var callbackInvoked = false

        artifactServer(archive).use { server ->
            val execution = worker(work, { destination }).execute(
                command(
                    artifactUrl = server.url,
                    artifactSize = archive.size.toLong(),
                    artifactSha256 = "0".repeat(64),
                ).copy(revision = 7L),
                PushFilesWorker.Callbacks(
                    onTransferComplete = { callbackInvoked = true },
                    onValidated = { callbackInvoked = true },
                    beforeApply = { callbackInvoked = true; true },
                ),
            )

            assertEquals("fail", execution.completedResult().status)
            assertEquals("artifact_identity_mismatch", execution.completedResult().failureCode)
            assertTrue(execution.outcome is PushFilesWorker.Outcome.Completed)
        }
        assertFalse(callbackInvoked)
        assertEquals("unchanged", sentinel.readText())
        assertFalse(File(work, "artifact.part").exists())
        assertFalse(File(work, "artifact.zip").exists())
        assertFalse(File(work, "metadata.json").exists())
    }

    @Test
    fun `invalid destination is rejected after validation without applying callback`() {
        val archive = zip("content.txt" to "verified").readBytes()
        val destination = tmp.newFolder("invalid-destination")
        val sentinel = File(destination, "existing.txt").apply { writeText("unchanged") }
        val callbacks = mutableListOf<String>()

        artifactServer(archive).use { server ->
            val execution = worker(
                File(tmp.root, "invalid-destination-work"),
                destinationProvider = {
                    throw PushWorkerException("invalid_destination", "destination rejected")
                },
            ).execute(
                command(
                    artifactUrl = server.url,
                    artifactSize = archive.size.toLong(),
                    artifactSha256 = sha256(archive),
                ),
                workerCallbacks(callbacks),
            )

            assertEquals("fail", execution.completedResult().status)
            assertEquals("invalid_destination", execution.completedResult().failureCode)
        }
        assertEquals(listOf("validation_start", "transfer", "validated"), callbacks)
        assertEquals("unchanged", sentinel.readText())
    }

    @Test
    fun `basic validation extracts ordinary files`() {
        val staging = File(tmp.root, "staging")
        PushFilesWorker().validateAndExtract(
            zip("a/b.txt" to "payload"),
            staging,
        )
        assertEquals("payload", File(staging, "a/b.txt").readText())
    }

    @Test
    fun `ZIP extraction replaces a staging symlink without clearing its target`() {
        val outside = tmp.newFolder("zip-outside")
        val sentinel = File(outside, "keep.txt").apply { writeText("keep") }
        val staging = File(tmp.root, "zip-staging")
        Files.createSymbolicLink(staging.toPath(), outside.toPath())

        PushFilesWorker().validateAndExtract(zip("new.txt" to "payload"), staging)

        assertEquals("keep", sentinel.readText())
        assertFalse(Files.isSymbolicLink(staging.toPath()))
        assertEquals("payload", File(staging, "new.txt").readText())
    }

    @Test
    fun `ZIP staging reset failures are validation errors`() {
        val staging = File(tmp.newFile("blocked-parent"), "staging")
        val error = assertThrows(PushWorkerException::class.java) {
            PushFilesWorker().validateAndExtract(zip("new.txt" to "payload"), staging)
        }
        assertEquals("validation_failed", error.code)
    }

    @Test
    fun `basic validation rejects zip slip`() {
        val staging = File(tmp.root, "slip")
        assertThrows(PushWorkerException::class.java) {
            PushFilesWorker().validateAndExtract(
                zip("../outside.txt" to "payload"),
                staging,
            )
        }
        assertEquals(false, File(tmp.root, "outside.txt").exists())
    }

    @Test
    fun `basic validation rejects file directory conflicts`() {
        val staging = File(tmp.root, "conflict")
        assertThrows(PushWorkerException::class.java) {
            PushFilesWorker().validateAndExtract(
                zip("a" to "file", "a/b.txt" to "payload"),
                staging,
            )
        }
    }

    @Test
    fun `destination validation rejects a symbolic link component`() {
        val root = tmp.newFolder("shared")
        val real = File(root, "real").apply { mkdirs() }
        val link = File(root, "link")
        java.nio.file.Files.createSymbolicLink(link.toPath(), real.toPath())

        // Use the protocol alias so the symlink check runs on any host JVM, not an
        // earlier "not absolute" rejection of a Windows drive path.
        val error = assertThrows(PushWorkerException::class.java) {
            PushFilesWorker().validateDestinationAgainstRoot("/sdcard/link/content", root)
        }
        assertEquals("destination path contains a symbolic link", error.message)
    }

    @Test
    fun `destination validation accepts an ordinary shared storage child`() {
        val root = tmp.newFolder("ordinary-shared")
        val target = PushFilesWorker().validateDestinationAgainstRoot(
            "/sdcard/safe/content",
            root,
        )
        assertEquals(File(root, "safe/content").canonicalFile, target)
    }
}
