package com.styly.mdmclient

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** A byte-progress deadline shared by Push/Sync and LBE artifact transfers. */
internal class ArtifactDownloadDeadline(
    private val clock: () -> Long,
    private val timeoutMs: Long,
) : AutoCloseable {
    companion object {
        private val timer = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "artifact-download-deadline").apply { isDaemon = true }
        }
    }

    private var lastProgress = clock()
    private var retryIndex = 0
    private var expired = false
    private var closed = false
    private var call: Call? = null
    private var wakeup: ScheduledFuture<*>? = null

    init {
        require(timeoutMs > 0L)
        schedule(timeoutMs)
    }

    @Synchronized fun remaining(): Long = remainingAt(clock())

    private fun remainingAt(now: Long): Long {
        val elapsed = now - lastProgress
        if (expired || elapsed >= timeoutMs) {
            expired = true
            call?.cancel()
            throw PushWorkerException(
                "download_failed", "No download data received for ${timeoutMs}ms",
                recovery = PushFailureRecovery.RetryWithinDeadline,
            )
        }
        return timeoutMs - elapsed
    }

    @Synchronized fun receivedBytes() {
        val now = clock()
        remainingAt(now)
        lastProgress = now
        retryIndex = 0
    }

    /** Returns the backoff before the next request. Received bytes start it over. */
    @Synchronized fun nextRetryDelay(): Long =
        artifactRetryDelayMillis(retryIndex).coerceAtMost(remaining()).also {
            retryIndex = (retryIndex + 1).coerceAtMost(3)
        }

    // Waiting for an explicit slot offer consumes no transfer time. Preserve the
    // budget already spent on failed HTTP requests and network backoff.
    @Synchronized fun excludeQueueTime(requestStarted: Long, waitMs: Long) {
        val now = clock()
        remainingAt(now)
        lastProgress += now - requestStarted + waitMs
    }

    @Synchronized fun attach(value: Call?) {
        if (value != null) remaining()
        call = value
    }

    private fun schedule(delay: Long) {
        wakeup = timer.schedule({
            synchronized(this) {
                if (!closed) {
                    try { schedule(remaining()) }
                    catch (_: PushWorkerException) { /* remaining cancels the blocked call. */ }
                }
            }
        }, delay.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
    }

    @Synchronized override fun close() {
        closed = true
        wakeup?.cancel(false)
        call = null
    }
}

/**
 * Incremental SHA-256 for bytes written during a transfer. An existing prefix is
 * rehashed only after the response ends, outside the network progress deadline.
 */
internal class PartialFileDigest(private val file: File) {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var length = 0L
    private var tracking = true
    var rehashedBytes = 0L
        private set

    fun beginWrite(append: Boolean) {
        if (!append) restart()
        else if (!tracking || file.length() != length) tracking = false
    }

    fun update(buffer: ByteArray, offset: Int, count: Int) {
        if (!tracking) return
        digest.update(buffer, offset, count)
        length += count
    }

    fun finishHex(isCurrent: () -> Boolean = { true }): String {
        val actual = if (file.isFile) file.length() else 0L
        if (!tracking || actual != length) {
            digest.reset()
            if (actual > 0L) digest.updateWithFile(file, isCurrent)
            rehashedBytes += actual
        }
        return digest.hexDigest().also { restart() }
    }

    private fun restart() {
        digest.reset()
        length = 0L
        tracking = true
    }
}

internal fun MessageDigest.updateWithFile(
    file: File,
    isCurrent: () -> Boolean = { true },
    buffer: ByteArray = ByteArray(64 * 1024),
) {
    file.inputStream().use { input ->
        while (true) {
            if (!isCurrent()) throw StaleConfigurationException()
            val read = input.read(buffer)
            if (read < 0) break
            update(buffer, 0, read)
        }
    }
}

internal fun MessageDigest.hexDigest(): String {
    val bytes = digest()
    val digits = "0123456789abcdef"
    return buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            append(digits[value ushr 4])
            append(digits[value and 15])
        }
    }
}

enum class PushFailureRecovery {
    RetryWithinDeadline,
    AwaitOperatorResume,
    TerminalFailure,
}

class PushWorkerException(
    val code: String,
    message: String,
    cause: Throwable? = null,
    val recovery: PushFailureRecovery = PushFailureRecovery.TerminalFailure,
) : Exception(message, cause) {
    internal var httpStatus: Int? = null
}

internal class StaleConfigurationException : IOException()

internal class ArtifactDownloadCancellation {
    private val cancelledSignal = CountDownLatch(1)
    private val callLock = Any()
    private var call: Call? = null

    fun attach(value: Call?) {
        synchronized(callLock) {
            call = value
            if (isCancelled()) value?.cancel()
        }
    }

    fun cancel() {
        synchronized(callLock) {
            call?.cancel()
            call = null
            cancelledSignal.countDown()
        }
    }

    fun isCancelled(): Boolean = cancelledSignal.count == 0L

    fun await(delayMs: Long) {
        if (cancelledSignal.await(delayMs, TimeUnit.MILLISECONDS)) throw StaleConfigurationException()
        ensureActive()
    }

    fun ensureActive() {
        if (isCancelled()) throw StaleConfigurationException()
    }
}

internal class ArtifactDownloadFailurePolicy(
    val retryWithinDeadline: Boolean,
    val retainPartial: Boolean,
)

/** All byte transfer, HTTP range handling, retries, size checks and SHA checks live here. */
internal class ArtifactDownloadRequest(
    val url: String?,
    val partialFile: File,
    val completedFile: File,
    val expectedSize: Long,
    val expectedSha256: String,
    val expectedEtag: String,
    val client: OkHttpClient,
    val authorization: String? = null,
    val accept: String? = null,
    val isCurrent: () -> Boolean = { true },
    val onValidationStart: () -> Unit = {},
    val supportsQueuedResponse: Boolean = false,
    val noProgressTimeoutMs: Long = 60_000L,
    val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    val retryDelay: (Long) -> Unit = { Thread.sleep(it) },
    val digestFactory: (File) -> PartialFileDigest = ::PartialFileDigest,
    val storageOutputFactory: (File, Boolean) -> FileOutputStream = ::FileOutputStream,
    val failurePolicy: (Throwable) -> ArtifactDownloadFailurePolicy,
    val cancellation: ArtifactDownloadCancellation? = null,
    val onIntegrityFailure: () -> Unit = {},
)

internal fun artifactRetryDelayMillis(retryIndex: Int): Long {
    require(retryIndex >= 0)
    var delay = 1_000L
    repeat(retryIndex.coerceAtMost(3)) { delay = (delay * 2).coerceAtMost(8_000L) }
    return delay
}

internal fun downloadArtifact(request: ArtifactDownloadRequest): File {
    require(request.expectedSize > 0L)
    require(PushProtocol.isStrongEtag(request.expectedEtag))
    require(request.expectedSha256.matches(Regex("[a-fA-F0-9]{64}")))
    ensureCurrent(request)

    if (request.completedFile.isFile) {
        request.onValidationStart()
        if (matchesArtifactIdentity(request.completedFile, request.expectedSize, request.expectedSha256, request.isCurrent)) {
            return request.completedFile
        }
        request.completedFile.delete()
        request.onIntegrityFailure()
        throw PushWorkerException("artifact_identity_mismatch", "completed artifact SHA-256 did not match")
    }

    if (request.partialFile.isFile && request.partialFile.length() > request.expectedSize) {
        request.partialFile.delete()
        throw PushWorkerException("artifact_identity_mismatch", "partial exceeds expected size")
    }

    val digest = request.digestFactory(request.partialFile)
    if (request.partialFile.isFile && request.partialFile.length() == request.expectedSize) {
        request.onValidationStart()
        return verifyAndFinalize(request, digest)
    }

    ArtifactDownloadDeadline(request.monotonicMillis, request.noProgressTimeoutMs).use { deadline ->
        while (true) {
            deadline.remaining()
            try {
                val offset = request.partialFile.takeIf { it.isFile }?.length() ?: 0L
                val requestStarted = request.monotonicMillis()
                val queuedDelay = downloadArtifactOnce(request, offset, deadline, digest)
                if (queuedDelay != null) {
                    deadline.excludeQueueTime(requestStarted, queuedDelay)
                    request.retryDelay(queuedDelay)
                    continue
                }
                if (request.partialFile.length() == request.expectedSize) break
                throw PushWorkerException(
                    "download_failed", "artifact response ended before declared size",
                    recovery = PushFailureRecovery.RetryWithinDeadline,
                )
            } catch (error: StaleConfigurationException) {
                throw error
            } catch (error: Exception) {
                ensureCurrent(request)
                val classifiedError = error.classifyArtifactCleanupFailure()
                val policy = request.failurePolicy(classifiedError)
                if (!policy.retainPartial) request.partialFile.delete()
                if (!policy.retryWithinDeadline) throw classifiedError
            }
            if (request.partialFile.isFile && request.partialFile.length() == request.expectedSize) break
            request.retryDelay(deadline.nextRetryDelay())
        }
    }

    request.onValidationStart()
    return verifyAndFinalize(request, digest)
}

internal fun Response.checkPushLease() {
    if (code == 409 && header("X-Push-Lease-Status").equals("revoked", ignoreCase = true)) {
        throw PushWorkerException("push_lease_revoked", "server revoked the Push/Sync transfer lease")
    }
}

/** The bytes an accepted artifact response carries. A 200 response always starts at byte 0. */
internal data class ArtifactResponseRange(val start: Long, val length: Long)

/** Classify a response outside the statuses allowed by this GET. */
internal fun rejectArtifactStatus(status: Int, resuming: Boolean): Nothing {
    if (status == HttpURLConnection.HTTP_PRECON_FAILED) {
        throw httpFailure(status, "artifact_identity_mismatch", "artifact precondition failed (HTTP 412)")
    }
    if (status == HttpURLConnection.HTTP_NOT_FOUND || status == HttpURLConnection.HTTP_GONE) {
        throw httpFailure(status, "artifact_unavailable", "artifact is unavailable (HTTP $status)")
    }
    if (status == 408 || status == 429 || status >= 500) {
        throw httpFailure(
            status,
            "download_failed", "artifact download returned HTTP $status",
            PushFailureRecovery.RetryWithinDeadline,
        )
    }
    val recovery = if (resuming) PushFailureRecovery.AwaitOperatorResume else PushFailureRecovery.TerminalFailure
    throw httpFailure(status, "download_failed", "artifact download returned unexpected HTTP $status", recovery)
}

private fun rejectInvalidResponse(resuming: Boolean, detail: String): Nothing {
    if (resuming) {
        throw PushWorkerException("download_failed", detail, recovery = PushFailureRecovery.AwaitOperatorResume)
    }
    throw PushWorkerException("artifact_identity_mismatch", detail)
}

/** A malformed resumed response can be retried manually. A changed ETag always invalidates it. */
internal fun checkArtifactIdentity(response: Response, expectedEtag: String, resuming: Boolean) {
    val etag = response.header("ETag")
    if (etag == null || !PushProtocol.isStrongEtag(etag)) {
        rejectInvalidResponse(resuming, "response did not provide a strong ETag")
    }
    if (etag != expectedEtag) {
        throw PushWorkerException("artifact_identity_mismatch", "response ETag does not match the job")
    }
    val encoding = response.header("Content-Encoding")?.trim()
    if (!encoding.isNullOrEmpty() && !encoding.equals("identity", ignoreCase = true)) {
        rejectInvalidResponse(resuming, "artifact response used non-identity Content-Encoding")
    }
}

/**
 * Checks the status, identity, Content-Range and Content-Length of an artifact response before
 * its body is read. Callers handle queued (503) and revoked-lease (409) responses first.
 *
 * A resumed request ([offset] > 0) accepts a 206 that ends before the last byte; the caller
 * then requests the rest. A rejected resumed response keeps the saved bytes for operator
 * Resume, while a rejected first response is an identity failure.
 */
internal fun checkArtifactResponse(
    response: Response,
    offset: Long,
    expectedSize: Long,
    expectedEtag: String,
): ArtifactResponseRange {
    val status = response.code
    val resuming = offset > 0L
    val rangeResponse = resuming && (status == HttpURLConnection.HTTP_PARTIAL || status == 416)
    if (status != HttpURLConnection.HTTP_OK && !rangeResponse) rejectArtifactStatus(status, resuming)

    checkArtifactIdentity(response, expectedEtag, resuming)
    val declaredLength = response.body?.contentLength() ?: -1L
    return when (status) {
        HttpURLConnection.HTTP_PARTIAL -> {
            val range = parseArtifactContentRange(response.header("Content-Range"))
                ?: rejectInvalidResponse(resuming, "missing or malformed Content-Range")
            if (range.start != offset || range.totalLength != expectedSize ||
                range.endInclusive < range.start || range.endInclusive >= range.totalLength
            ) rejectInvalidResponse(resuming, "Content-Range does not match the requested offset or expected size")
            val rangeLength = range.endInclusive - range.start + 1L
            if (declaredLength != rangeLength) {
                rejectInvalidResponse(resuming, "Content-Length does not match Content-Range")
            }
            ArtifactResponseRange(offset, rangeLength)
        }
        HttpURLConnection.HTTP_OK -> {
            if (declaredLength >= 0L && declaredLength != expectedSize) {
                rejectInvalidResponse(resuming, "HTTP body length does not match the expected range")
            }
            ArtifactResponseRange(0L, expectedSize)
        }
        else -> rejectInvalidResponse(resuming, "416 range cannot describe an incomplete local artifact")
    }
}

internal fun artifactRequestBuilder(url: String, etag: String, offset: Long): Request.Builder =
    Request.Builder().url(url).header("Accept-Encoding", "identity").header("If-Match", etag)
        .apply { if (offset > 0L) header("Range", "bytes=$offset-") }

private fun downloadArtifactOnce(
    request: ArtifactDownloadRequest,
    offset: Long,
    deadline: ArtifactDownloadDeadline,
    digest: PartialFileDigest,
): Long? {
    ensureCurrent(request)
    val url = requireNotNull(request.url) { "artifact transfer URL is unavailable" }
    val builder = artifactRequestBuilder(url, request.expectedEtag, offset)
    request.authorization?.let { builder.header("Authorization", it) }
    request.accept?.let { builder.header("Accept", it) }
    val call = request.client.newCall(builder.build())
    request.cancellation?.attach(call)
    deadline.attach(call)
    val response = try {
        call.execute()
    } catch (error: IOException) {
        deadline.attach(null)
        request.cancellation?.attach(null)
        ensureCurrent(request)
        throw error
    }

    try {
        ensureCurrent(request)
        deadline.remaining()
        val status = response.code
        if (status == 503 && request.supportsQueuedResponse &&
            response.header("X-MDM-Transfer-Status")?.equals("queued", ignoreCase = true) == true
        ) {
            val retryAfterSeconds = response.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 10L) ?: 1L
            return retryAfterSeconds * 1_000L
        }
        response.checkPushLease()
        val range = checkArtifactResponse(response, offset, request.expectedSize, request.expectedEtag)
        val body = response.body ?: throw IOException("artifact response body is empty")
        writeArtifactBody(
            body.byteStream(), request, append = range.start > 0L, range.length, digest, deadline,
        )
    } finally {
        deadline.attach(null)
        response.close()
        request.cancellation?.attach(null)
    }
    return null
}

private fun writeArtifactBody(
    input: InputStream,
    request: ArtifactDownloadRequest,
    append: Boolean,
    expectedLength: Long,
    digest: PartialFileDigest,
    deadline: ArtifactDownloadDeadline,
) {
    var received = 0L
    input.use {
        val output = try {
            request.storageOutputFactory(request.partialFile, append)
        } catch (error: IOException) {
            throw PushWorkerException("storage_write_failed", error.message ?: "Could not write artifact data", error)
        }
        var primaryFailure: Throwable? = null
        try {
            digest.beginWrite(append)
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                ensureCurrent(request)
                deadline.remaining()
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                ensureCurrent(request)
                if (read.toLong() > Long.MAX_VALUE - received) {
                    throw PushWorkerException("artifact_identity_mismatch", "artifact body length overflow")
                }
                received += read
                if (received > expectedLength) {
                    throw PushWorkerException("artifact_identity_mismatch", "HTTP body exceeded its declared range")
                }
                try {
                    output.write(buffer, 0, read)
                } catch (error: IOException) {
                    throw PushWorkerException("storage_write_failed", error.message ?: "Could not write artifact data", error)
                }
                digest.update(buffer, 0, read)
                deadline.receivedBytes()
            }
            if (received != expectedLength) {
                throw PushWorkerException(
                    "download_failed", "HTTP body ended before its declared range",
                    recovery = PushFailureRecovery.RetryWithinDeadline,
                )
            }
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            finishDownloadOutput(primaryFailure, { output.flush() }, { output.fd.sync() }, { output.close() })
        }
    }
}

internal data class ArtifactContentRange(val start: Long, val endInclusive: Long, val totalLength: Long)

internal fun parseArtifactContentRange(value: String?): ArtifactContentRange? {
    val match = Regex("^bytes ([0-9]+)-([0-9]+)/([0-9]+)$").matchEntire(value ?: "") ?: return null
    return try {
        ArtifactContentRange(match.groupValues[1].toLong(), match.groupValues[2].toLong(), match.groupValues[3].toLong())
    } catch (_: NumberFormatException) {
        null
    }
}

private fun verifyAndFinalize(
    request: ArtifactDownloadRequest,
    digest: PartialFileDigest,
): File {
    ensureCurrent(request)
    if (!request.partialFile.isFile || request.partialFile.length() != request.expectedSize) {
        discardIntegrityFailure(request)
        throw PushWorkerException("artifact_identity_mismatch", "received size did not match the declared size")
    }
    if (!digest.finishHex(request.isCurrent).equals(request.expectedSha256, ignoreCase = true)) {
        discardIntegrityFailure(request)
        throw PushWorkerException("artifact_identity_mismatch", "artifact SHA-256 did not match its declared identity")
    }
    ensureCurrent(request)
    atomicMoveArtifact(request.partialFile, request.completedFile)
    return request.completedFile
}

internal fun matchesArtifactIdentity(file: File, expectedSize: Long, sha256: String, isCurrent: () -> Boolean): Boolean {
    if (!file.isFile || file.length() != expectedSize) return false
    val digest = MessageDigest.getInstance("SHA-256").apply { updateWithFile(file, isCurrent) }
    return digest.hexDigest().equals(sha256, ignoreCase = true)
}

private fun discardIntegrityFailure(request: ArtifactDownloadRequest) {
    request.partialFile.delete()
    request.completedFile.delete()
    request.onIntegrityFailure()
}

private fun ensureCurrent(request: ArtifactDownloadRequest) {
    request.cancellation?.ensureActive()
    if (!request.isCurrent()) throw StaleConfigurationException()
}

private fun httpFailure(
    status: Int,
    code: String,
    detail: String,
    recovery: PushFailureRecovery = PushFailureRecovery.TerminalFailure,
): PushWorkerException = PushWorkerException(code, detail, recovery = recovery).also {
    it.httpStatus = status
}

internal fun atomicMoveArtifact(source: File, destination: File) {
    val options = arrayOf(java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    try {
        java.nio.file.Files.move(source.toPath(), destination.toPath(), *options)
    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
        java.nio.file.Files.move(source.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
}

/** Preserves the body failure while attempting every output persistence/close step. */
internal fun finishDownloadOutput(primaryFailure: Throwable?, vararg operations: () -> Unit) {
    var failure = primaryFailure
    for (operation in operations) {
        try {
            operation()
        } catch (error: IOException) {
            val storageFailure = PushWorkerException(
                "storage_write_failed", error.message ?: "Could not persist download data", error,
            )
            if (failure == null) failure = storageFailure else failure.addSuppressed(storageFailure)
        }
    }
    if (primaryFailure == null && failure != null) throw failure
}

internal fun downloadFailureDetail(error: Throwable): String = buildString {
    append(error.message ?: error.javaClass.simpleName)
    error.suppressed.forEach {
        append("; cleanup: ")
        append(it.message ?: it.javaClass.simpleName)
    }
}

internal fun Throwable.hasStorageCleanupFailure(): Boolean = suppressed.any {
    it is PushWorkerException && it.code == "storage_write_failed"
}

internal fun Throwable.isRecoverableDownloadFailure(): Boolean = this is IOException ||
    this is PushWorkerException && recovery != PushFailureRecovery.TerminalFailure

internal fun Exception.classifyArtifactCleanupFailure(): Exception =
    if (isRecoverableDownloadFailure() && hasStorageCleanupFailure()) {
        PushWorkerException("storage_write_failed", downloadFailureDetail(this), this)
    } else this
