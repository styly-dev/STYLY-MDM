package com.styly.mdmclient

import android.os.Environment
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

internal data class LbeMapDescriptor(
    val sha256: String,
    val name: String,
    val size: Long,
) {
    fun toJson() = org.json.JSONObject()
        .put("sha256", sha256)
        .put("name", name)
        .put("size", size)

    companion object {
        const val MAX_BYTES = 512L * 1024L * 1024L

        fun parse(value: Any?): LbeMapDescriptor? {
            val json = value as? org.json.JSONObject ?: return null
            val sha256 = json.opt("sha256") as? String ?: return null
            val name = json.opt("name") as? String ?: return null
            val sizeNumber = json.opt("size") as? Number ?: return null
            val sizeValue = sizeNumber.toDouble()
            if (!sizeValue.isFinite() || sizeValue % 1.0 != 0.0 || sizeValue !in 1.0..MAX_BYTES.toDouble()) return null
            val size = sizeValue.toLong()
            if (!sha256.matches(Regex("[a-f0-9]{64}")) ||
                name.isBlank() || name.length > 255 || name == "." || name == ".." ||
                name.contains('/') || name.contains('\\') || name.contains('\u0000') ||
                !name.endsWith(".zip", ignoreCase = true)
            ) return null
            return LbeMapDescriptor(sha256, name, size)
        }
    }
}

internal class LbeMapTransfer(
    val path: String,
    val token: String?,
    val serverOrigin: String?,
    val expectedDeviceId: String?,
)

internal data class LbeMapAcquisition(
    val file: File,
    val verifiedCacheHit: Boolean,
)

/** The next live policy delivery can provide a usable network route or a fresh token. */
internal class RetryableMapDownloadException(
    message: String,
    cause: Throwable? = null,
    val awaitsFreshCredential: Boolean = false,
) : IOException(message, cause)

internal fun validatedLbeMapUrl(
    serverOrigin: String,
    path: String,
    descriptor: LbeMapDescriptor,
    revision: ConfigurationVersion,
    expectedDeviceId: String?,
): HttpUrl? {
    val origin = serverOrigin.toHttpUrlOrNull() ?: return null
    if (origin.encodedPath != "/" || origin.encodedQuery != null || origin.encodedFragment != null ||
        origin.username.isNotEmpty() || origin.password.isNotEmpty()
    ) return null
    if (!path.startsWith('/') || path.startsWith("//")) return null
    val url = origin.resolve(path) ?: return null
    if (url.scheme != origin.scheme || url.host != origin.host || url.port != origin.port ||
        url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.encodedPath != "/api/lbe-maps/${descriptor.sha256}/download" ||
        url.encodedFragment != null || url.queryParameterNames != setOf("device_id", "revision") ||
        url.queryParameterValues("device_id").size != 1 || url.queryParameterValues("revision").size != 1 ||
        url.queryParameter("revision") != revision.revision
    ) return null
    val deviceId = url.queryParameter("device_id") ?: return null
    if (!DeviceIdentityResolver.isCanonicalDeviceId(deviceId)) return null
    if (deviceId != expectedDeviceId) return null
    return url
}

internal class LbeMapArtifactStore(
    private val directory: File = File(Environment.getExternalStorageDirectory(), "maps/styly-mdm"),
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build(),
    private val cacheState: File = File(directory, ".cache-state"),
    private val syncStateDirectory: (File) -> Unit = {},
) {
    private data class TransferSession(
        val revision: ConfigurationVersion,
        val cancellation: ArtifactDownloadCancellation,
    )

    private val activeRecord = File(cacheState, "active")
    private val transferLock = Any()
    private val activeTransfers = linkedSetOf<TransferSession>()

    fun cancelLbeMapTransfer(keepVersion: ConfigurationVersion?) {
        val cancelled = synchronized(transferLock) {
            activeTransfers.filter { keepVersion == null || it.revision != keepVersion }
                .map(TransferSession::cancellation)
        }
        cancelled.forEach(ArtifactDownloadCancellation::cancel)
    }

    fun acquire(
        descriptor: LbeMapDescriptor,
        transfer: LbeMapTransfer?,
        revision: ConfigurationVersion,
        isCurrent: () -> Boolean,
    ): LbeMapAcquisition {
        val session = TransferSession(revision, ArtifactDownloadCancellation())
        synchronized(transferLock) { activeTransfers += session }
        try {
            return acquire(descriptor, transfer, revision, isCurrent, session.cancellation)
        } finally {
            synchronized(transferLock) { activeTransfers -= session }
        }
    }

    private fun acquire(
        descriptor: LbeMapDescriptor,
        transfer: LbeMapTransfer?,
        revision: ConfigurationVersion,
        isCurrent: () -> Boolean,
        cancellation: ArtifactDownloadCancellation,
    ): LbeMapAcquisition {
        fun checkCurrent() {
            if (!isCurrent() || cancellation.isCancelled()) throw StaleConfigurationException()
        }
        val transferIsCurrent = { isCurrent() && !cancellation.isCancelled() }
        checkCurrent()
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Map cache directory is unavailable")
        val target = File(directory, descriptor.sha256 + ".zip")
        val partial = File(directory, descriptor.sha256 + ".part")
        val staged = stagedZip(descriptor.sha256)
        prune(descriptor.sha256)
        verifiedCachedFile(descriptor, transferIsCurrent)?.let { return LbeMapAcquisition(it, verifiedCacheHit = true) }
        removeOwnedZip(descriptor.sha256)
        if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Map cache path contains an unrecognized file")
        }
        if (partial.length() > descriptor.size) Files.delete(partial.toPath())
        // A staged ZIP that no longer matches its digest is discarded and downloaded again.
        if (staged.isFile && !matchesArtifactIdentity(staged, descriptor.size, descriptor.sha256, transferIsCurrent)) {
            Files.delete(staged.toPath())
        }
        var downloadUrl: String? = null
        var authorization: String? = null
        // A staged ZIP left by an interrupted install is verified again without a transfer.
        if (partial.length() < descriptor.size && !staged.isFile) {
            val details = transfer ?: throw RetryableMapDownloadException("Map transfer awaits a live policy")
            val origin = details.serverOrigin ?: throw IOException("Map server origin is unavailable")
            val token = details.token?.takeIf { it.isNotBlank() && it.length <= 4096 }
                ?: throw IOException("Map download token is invalid")
            if (token.any { it !in '!'..'~' }) throw IOException("Map download token is invalid")
            downloadUrl = validatedLbeMapUrl(origin, details.path, descriptor, revision, details.expectedDeviceId)
                ?.toString() ?: throw IOException("Map download route is invalid")
            authorization = "Bearer $token"
        }

        try {
            downloadArtifact(ArtifactDownloadRequest(
                url = downloadUrl,
                partialFile = partial,
                completedFile = staged,
                expectedSize = descriptor.size,
                expectedSha256 = descriptor.sha256,
                expectedEtag = "\"${descriptor.sha256}\"",
                client = client,
                authorization = authorization,
                accept = "application/zip",
                isCurrent = transferIsCurrent,
                supportsQueuedResponse = true,
                retryDelay = cancellation::await,
                cancellation = cancellation,
                failurePolicy = ::mapDownloadFailurePolicy,
                onValidationStart = {
                    if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        throw IOException("Map cache path is already occupied")
                    }
                },
            ))
        } catch (failure: PushWorkerException) {
            if (failure.httpStatus == 401 || failure.httpStatus == 403) {
                throw RetryableMapDownloadException("Map transfer needs a fresh credential", failure,
                    awaitsFreshCredential = true)
            }
            if (failure.recovery == PushFailureRecovery.RetryWithinDeadline) {
                throw RetryableMapDownloadException("Map transfer interrupted", failure)
            }
            throw IOException(failure.message ?: "Map transfer failed", failure)
        }

        if (!hasZipEntries(staged)) {
            Files.deleteIfExists(staged.toPath())
            checkCurrent()
            throw IOException("Downloaded map is not a valid ZIP archive")
        }
        // The ZIP gets its public name only after its ownership record exists, so an
        // interruption leaves a staged ZIP that pruning removes, never an unrecorded ZIP.
        writeAtomicStateFile(ownershipRecord(descriptor.sha256), VERIFIED_ZIP, syncStateDirectory)
        if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Map cache path is already occupied")
        }
        atomicMoveArtifact(staged, target)
        checkCurrent()
        return LbeMapAcquisition(target, verifiedCacheHit = false)
    }

    private fun verifiedCachedFile(descriptor: LbeMapDescriptor, isCurrent: () -> Boolean): File? {
        if (!isCurrent()) throw StaleConfigurationException()
        val target = File(directory, "${descriptor.sha256}.zip")
        val verified = try {
            matchesArtifactIdentity(target, descriptor.size, descriptor.sha256, isCurrent) && hasZipEntries(target)
        } catch (stale: StaleConfigurationException) {
            throw stale
        } catch (error: IOException) {
            if (!isCurrent()) throw StaleConfigurationException()
            if (!target.isFile) return null
            throw error
        }
        if (!verified || !target.isFile) return null
        if (!isCurrent()) throw StaleConfigurationException()
        return target
    }

    private fun ownershipRecord(sha256: String) = File(cacheState, "$sha256.owned")

    private fun stagedZip(sha256: String) = File(directory, "$sha256.staged")

    private fun removeOwnedZip(sha256: String) {
        val record = ownershipRecord(sha256)
        if (!record.isFile) return
        // Older clients could leave an empty record without ever installing a ZIP.
        // A remaining staged ZIP means MDM never installed the public ZIP, so any ZIP there is not ours.
        val installed = record.readText() == VERIFIED_ZIP && !stagedZip(sha256).exists()
        Files.delete(record.toPath())
        if (installed) Files.deleteIfExists(File(directory, "$sha256.zip").toPath())
    }

    // Called on the serial map worker only after PICO reports this exact ZIP active.
    fun recordActiveMap(descriptor: LbeMapDescriptor) {
        if (!activeRecord.exists() || activeRecord.readText() != descriptor.sha256) {
            writeAtomicStateFile(activeRecord, descriptor.sha256, syncStateDirectory)
        }
        // Commit the new protection first. A restart can finish any interrupted cleanup.
        prune(descriptor.sha256)
    }

    private fun prune(requested: String) {
        val activeSha = if (activeRecord.exists()) activeRecord.readText() else null
        if (activeSha != null && !SHA256.matches(activeSha)) throw IOException("Invalid active map record")
        if (cacheState.exists()) {
            val records = cacheState.listFiles() ?: throw IOException("Map cache state could not be listed")
            for (record in records) {
                if (!record.name.endsWith(".owned")) continue
                val sha = record.name.removeSuffix(".owned")
                if (!SHA256.matches(sha) || sha == requested || sha == activeSha) continue
                removeOwnedZip(sha)
            }
        }
        // Remove staged ZIPs only after the records above, which check whether one remains.
        // Keep the staged ZIP of every record kept above, since it shows MDM never installed that ZIP.
        val files = directory.listFiles() ?: throw IOException("Map cache directory could not be listed")
        for (file in files) {
            if (file.name == "$requested.part" || file.name == "$requested.staged" ||
                file.name == "$activeSha.staged") continue
            if ((PART_NAME.matches(file.name) || STAGED_NAME.matches(file.name)) && file.isFile) {
                Files.delete(file.toPath())
            }
        }
    }

    private fun mapDownloadFailurePolicy(error: Throwable): ArtifactDownloadFailurePolicy {
        return when (error) {
            is PushWorkerException -> when {
                error.httpStatus == 401 || error.httpStatus == 403 -> ArtifactDownloadFailurePolicy(false, true)
                error.code == "artifact_unavailable" -> ArtifactDownloadFailurePolicy(false, true)
                error.code == "download_failed" && error.recovery == PushFailureRecovery.RetryWithinDeadline ->
                    ArtifactDownloadFailurePolicy(true, true)
                error.recovery == PushFailureRecovery.AwaitOperatorResume -> ArtifactDownloadFailurePolicy(false, true)
                else -> ArtifactDownloadFailurePolicy(false, false)
            }
            is IOException -> ArtifactDownloadFailurePolicy(true, true)
            else -> ArtifactDownloadFailurePolicy(false, false)
        }
    }

    private fun hasZipEntries(file: File): Boolean = try {
        ZipFile(file).use { it.entries().hasMoreElements() }
    } catch (_: java.util.zip.ZipException) {
        false
    }

    companion object {
        private const val VERIFIED_ZIP = "verified"
        private val SHA256 = Regex("[a-f0-9]{64}")
        private val PART_NAME = Regex("[a-f0-9]{64}\\.part")
        private val STAGED_NAME = Regex("[a-f0-9]{64}\\.staged")
    }
}

private fun String.toHttpUrlOrNull(): HttpUrl? = runCatching { toHttpUrl() }.getOrNull()
