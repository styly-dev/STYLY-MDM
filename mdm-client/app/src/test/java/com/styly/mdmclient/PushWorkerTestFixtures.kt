package com.styly.mdmclient

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.MessageDigest

internal object PushWorkerTestFixtures {
    fun PushFilesWorker.Execution.completedResult(): PushProtocol.Result =
        (outcome as? PushFilesWorker.Outcome.Completed)?.result
            ?: error("Expected a completed worker outcome, got $outcome")

    fun PushFilesWorker.Execution.interruptedOutcome(): PushFilesWorker.Outcome.Interrupted =
        outcome as? PushFilesWorker.Outcome.Interrupted
            ?: error("Expected an interrupted worker outcome, got $outcome")

    fun command(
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

    fun worker(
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

    fun workerCallbacks(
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

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun partialHttpResponse(
        bytes: ByteArray, start: Int, etag: String, endInclusive: Int = bytes.lastIndex,
    ) = response(
        "HTTP/1.1 206 Partial Content\r\nContent-Length: ${endInclusive - start + 1}\r\n" +
            "Content-Range: bytes $start-$endInclusive/${bytes.size}\r\nETag: $etag",
        bytes.copyOfRange(start, endInclusive + 1),
    )

    fun response(head: String, body: ByteArray = byteArrayOf()) =
        head.trimEnd('\r', '\n').toByteArray(Charsets.US_ASCII) to body

    class TestHttpServer(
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
}
