package com.styly.mdmclient

import android.content.Context
import android.util.Log
import com.pvr.tobservice.ToBServiceHelper
import com.pvr.tobservice.interfaces.IToBServiceProxy
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException

internal data class TemporaryPlayBoundaryRecord(
    val packageId: String,
    val revision: String,
    val target: Boolean,
    val setterBoot: Int?,
    val setterReturned: Boolean,
    val reservedBeforeWrite: Boolean = false,
)

internal data class TemporaryPlayBoundaryLedger(
    val revisions: Map<String, TemporaryPlayBoundaryRecord> = emptyMap(),
)

internal interface TemporaryPlayBoundaryStore {
    fun read(): TemporaryPlayBoundaryLedger?
    fun write(ledger: TemporaryPlayBoundaryLedger)
}

internal class TemporaryPlayBoundaryFileStore(
    private val file: File,
    private val syncDirectory: (File) -> Unit,
) : TemporaryPlayBoundaryStore {
    @Synchronized
    override fun read(): TemporaryPlayBoundaryLedger? {
        val encoded = try {
            Files.readAllBytes(file.toPath()).toString(Charsets.UTF_8)
        } catch (_: NoSuchFileException) {
            return null
        }
        val root = JSONObject(encoded)
        if (root.keys().asSequence().toSet() != setOf("schema", "revisions")) {
            throw JSONException("Invalid temporary boundary ledger fields")
        }
        val schema = root.opt("schema") as? Number
            ?: throw JSONException("Invalid temporary boundary ledger schema")
        val fields = setOf("package_id", "revision", "target", "setter_boot", "setter_returned")
        val recordFields = when (schema.toDouble()) {
            2.0 -> fields
            3.0 -> fields + "reserved_before_write"
            else -> throw JSONException("Invalid temporary boundary ledger schema")
        }
        val encodedRevisions = root.optJSONObject("revisions")
            ?: throw JSONException("Missing temporary boundary revisions")
        val revisions = linkedMapOf<String, TemporaryPlayBoundaryRecord>()
        for (key in encodedRevisions.keys()) {
            val value = encodedRevisions.getJSONObject(key)
            if (value.keys().asSequence().toSet() != recordFields) {
                throw JSONException("Invalid temporary boundary record fields")
            }
            val packageId = value.getString("package_id")
            val revision = value.getString("revision")
            if (!WifiSettingsProtocol.isValidUuid(packageId) || !WifiSettingsProtocol.isValidUuid(revision) ||
                key != revisionKey(packageId, revision)
            ) {
                throw JSONException("Invalid temporary boundary revision identity")
            }
            val target = value.opt("target") as? Boolean
                ?: throw JSONException("Invalid temporary boundary target")
            val setterBoot = when (val boot = value.opt("setter_boot")) {
                JSONObject.NULL -> null
                is Number -> boot.toInt().takeIf { it >= 0 && it.toDouble() == boot.toDouble() }
                    ?: throw JSONException("Invalid temporary boundary setter boot")
                else -> throw JSONException("Missing temporary boundary setter boot")
            }
            val setterReturned = value.opt("setter_returned") as? Boolean
                ?: throw JSONException("Invalid temporary boundary setter result")
            if (setterBoot == null && setterReturned) {
                throw JSONException("Temporary boundary setter result has no boot")
            }
            // Schema 2 also used a null boot for a consumed, already-matching revision.
            val reserved = if (value.has("reserved_before_write")) {
                value.opt("reserved_before_write") as? Boolean
                    ?: throw JSONException("Invalid temporary boundary reservation")
            } else false
            if (reserved && setterBoot != null) throw JSONException("Reserved boundary has a setter boot")
            revisions[key] = TemporaryPlayBoundaryRecord(
                packageId,
                revision,
                target,
                setterBoot,
                setterReturned,
                reserved,
            )
        }
        return TemporaryPlayBoundaryLedger(revisions.toMap())
    }

    @Synchronized
    override fun write(ledger: TemporaryPlayBoundaryLedger) {
        val revisions = JSONObject()
        for ((key, record) in ledger.revisions) {
            if (key != revisionKey(record.packageId, record.revision) ||
                !WifiSettingsProtocol.isValidUuid(record.packageId) ||
                !WifiSettingsProtocol.isValidUuid(record.revision) ||
                record.setterBoot == null && record.setterReturned ||
                record.reservedBeforeWrite && record.setterBoot != null
            ) {
                throw IllegalArgumentException("Invalid temporary boundary ledger record")
            }
            revisions.put(key, JSONObject()
                .put("package_id", record.packageId)
                .put("revision", record.revision)
                .put("target", record.target)
                .put("setter_boot", record.setterBoot ?: JSONObject.NULL)
                .put("setter_returned", record.setterReturned)
                .put("reserved_before_write", record.reservedBeforeWrite))
        }
        writeAtomicStateFile(
            file,
            JSONObject().put("schema", 3).put("revisions", revisions).toString(),
            syncDirectory,
        )
    }

    private fun revisionKey(packageId: String, revision: String) = "$packageId:$revision"
}

internal interface TemporaryPlayBoundaryDevice {
    fun activeMap(path: String): ActiveLbeMap
    fun readBoundary(): Boolean
    fun writeBoundary(target: Boolean)
}

internal enum class BoundaryWrite { FIRST_ASSIGNMENT, CONFIRMED_RETRY, REQUIRE_RETRY, VERIFY_RECEIPT }

/** Applies PICO's reboot-delayed temporary play-boundary switch at most once per package revision. */
internal class TemporaryPlayBoundary(
    private val store: TemporaryPlayBoundaryStore,
    private val device: TemporaryPlayBoundaryDevice,
    private val logPreWriteFailure: (String) -> Unit = {},
) {
    constructor(context: Context) : this(
        TemporaryPlayBoundaryFileStore(
            File(context.noBackupFilesDir, "temporary-play-boundary.json"),
            ::syncDirectory,
        ),
        PicoTemporaryPlayBoundaryDevice(context),
        { reason -> Log.w("ConfigurationPackages", "Temporary play boundary was not written: $reason") },
    )

    /** Only an acknowledged SDK call can still be waiting on this same boot after a process restart. */
    fun restorePendingRestart(version: ConfigurationVersion, boot: Int): JSONObject = synchronized(LOCK) {
        val record = try {
            store.read()?.revisions?.get(revisionKey(version))
        } catch (_: Exception) {
            null
        }
        when {
            record == null -> settingOutcome("failed", reason = "STORAGE_ERROR")
            record.reservedBeforeWrite -> settingOutcome("failed", reason = "BOUNDARY_RETRY_REQUIRED")
            record.setterBoot == boot && record.setterReturned -> settingOutcome("waiting", record.target, "BOUNDARY_RESTART_PENDING")
            else -> settingOutcome("failed", reason = "WRITE_FAILED")
        }
    }

    fun apply(
        version: ConfigurationVersion,
        boot: Int,
        target: Boolean,
        mapPath: String,
        write: BoundaryWrite,
        isCurrent: () -> Boolean,
        onRestartPending: () -> Boolean,
    ): JSONObject = synchronized(LOCK) {
        if (boot < 0) return@synchronized settingOutcome("failed", reason = "READ_FAILED")
        if (mapPath.isBlank()) return@synchronized settingOutcome("failed", reason = "BOUNDARY_MAP_REQUIRED")
        if (!isCurrentSafely(isCurrent)) return@synchronized settingOutcome("failed", reason = "READ_FAILED")

        val ledger = try {
            store.read() ?: TemporaryPlayBoundaryLedger()
        } catch (_: Exception) {
            return@synchronized settingOutcome("failed", reason = "STORAGE_ERROR")
        }
        val key = revisionKey(version)
        val existing = ledger.revisions[key]
        if (existing == null && write == BoundaryWrite.VERIFY_RECEIPT) {
            return@synchronized settingOutcome("failed", reason = "STORAGE_ERROR")
        }
        if (existing != null && existing.target != target) {
            return@synchronized settingOutcome("failed", reason = "BOUNDARY_READBACK_MISMATCH")
        }
        if (existing?.setterBoot?.let { boot < it } == true) {
            return@synchronized settingOutcome("failed", reason = "READ_FAILED")
        }
        if (!mapIsActive(mapPath)) {
            return@synchronized settingOutcome("failed", reason = "BOUNDARY_MAP_REQUIRED")
        }

        if (existing != null && !existing.reservedBeforeWrite) {
            val actual = readBoundaryOrNull()
                ?: return@synchronized settingOutcome("failed", reason = "READ_FAILED")
            if (!mapIsActive(mapPath)) {
                return@synchronized settingOutcome("failed", actual, "BOUNDARY_MAP_REQUIRED")
            }
            if (!isCurrentSafely(isCurrent)) {
                return@synchronized settingOutcome("failed", actual, "READ_FAILED")
            }
            if (existing.setterBoot == boot) {
                return@synchronized if (existing.setterReturned) {
                    // The SDK call returned, but this switch is not verified until a later boot.
                    settingOutcome("waiting", target, "BOUNDARY_RESTART_PENDING")
                } else {
                    // An intent was persisted, but no successful SDK return was recorded. Never retry it.
                    settingOutcome("failed", actual, "WRITE_FAILED")
                }
            }
            return@synchronized if (actual == target) {
                settingOutcome("applied", actual)
            } else {
                settingOutcome("failed", actual, "BOUNDARY_READBACK_MISMATCH")
            }
        }

        val before = readBoundaryOrNull()
            ?: return@synchronized settingOutcome("failed", reason = "READ_FAILED")
        if (!mapIsActive(mapPath)) {
            return@synchronized settingOutcome("failed", before, "BOUNDARY_MAP_REQUIRED")
        }
        if (!isCurrentSafely(isCurrent)) return@synchronized settingOutcome("failed", before, "READ_FAILED")

        val consumed = TemporaryPlayBoundaryRecord(version.packageId, version.revision, target, null, false)
        if (before == target) {
            if (!save(ledger.withRecord(key, consumed))) {
                return@synchronized settingOutcome("failed", before, "STORAGE_ERROR")
            }
            return@synchronized settingOutcome("applied", before)
        }
        if (write == BoundaryWrite.REQUIRE_RETRY || write == BoundaryWrite.VERIFY_RECEIPT ||
            (existing != null && write == BoundaryWrite.FIRST_ASSIGNMENT)
        ) {
            return@synchronized settingOutcome("failed", before, "BOUNDARY_RETRY_REQUIRED")
        }

        fun abortBeforeWrite(reason: String, actual: Boolean? = null): JSONObject {
            logPreWriteFailure(reason)
            // Restore the ledger as it was before this attempt, while the SDK call is still ahead.
            val restored = save(ledger)
            return settingOutcome("failed", actual, if (restored) "BOUNDARY_RETRY_REQUIRED" else "STORAGE_ERROR")
        }

        // A crash around the checkpoint or SDK call must leave a durable record.
        if (!save(ledger.withRecord(key, consumed.copy(reservedBeforeWrite = true)))) {
            return@synchronized settingOutcome("failed", before, "STORAGE_ERROR")
        }
        val checkpointed = try {
            isCurrentSafely(isCurrent) && onRestartPending()
        } catch (_: Exception) {
            false
        }
        if (!checkpointed) return@synchronized abortBeforeWrite("STORAGE_ERROR", before)

        if (!isCurrentSafely(isCurrent)) {
            return@synchronized abortBeforeWrite("READ_FAILED")
        }
        if (!mapIsActive(mapPath)) {
            return@synchronized abortBeforeWrite("BOUNDARY_MAP_REQUIRED")
        }
        val immediatelyBeforeWrite = readBoundaryOrNull()
            ?: return@synchronized abortBeforeWrite("READ_FAILED")
        if (!mapIsActive(mapPath)) {
            return@synchronized abortBeforeWrite("BOUNDARY_MAP_REQUIRED", immediatelyBeforeWrite)
        }
        if (!isCurrentSafely(isCurrent)) {
            return@synchronized abortBeforeWrite("READ_FAILED", immediatelyBeforeWrite)
        }
        if (immediatelyBeforeWrite == target) {
            if (!save(ledger.withRecord(key, consumed))) {
                return@synchronized settingOutcome("failed", immediatelyBeforeWrite, "STORAGE_ERROR")
            }
            return@synchronized settingOutcome("applied", immediatelyBeforeWrite)
        }

        val intent = consumed.copy(setterBoot = boot)
        if (!save(ledger.withRecord(key, intent))) {
            return@synchronized abortBeforeWrite("STORAGE_ERROR", immediatelyBeforeWrite)
        }
        if (!mapIsActive(mapPath)) {
            return@synchronized abortBeforeWrite("BOUNDARY_MAP_REQUIRED", immediatelyBeforeWrite)
        }
        if (!isCurrentSafely(isCurrent)) {
            return@synchronized abortBeforeWrite("READ_FAILED", immediatelyBeforeWrite)
        }
        try {
            device.writeBoundary(target)
        } catch (_: Exception) {
            return@synchronized settingOutcome("failed", reason = "WRITE_FAILED")
        } catch (_: LinkageError) {
            return@synchronized settingOutcome("failed", reason = "WRITE_FAILED")
        }
        if (!save(ledger.withRecord(key, intent.copy(setterReturned = true)))) {
            return@synchronized settingOutcome("failed", target, "STORAGE_ERROR")
        }
        settingOutcome("waiting", target, "BOUNDARY_RESTART_PENDING")
    }

    private fun mapIsActive(path: String): Boolean = try {
        device.activeMap(path) == ActiveLbeMap.MATCH
    } catch (_: Exception) {
        false
    } catch (_: LinkageError) {
        false
    }

    private fun readBoundaryOrNull(): Boolean? = try {
        device.readBoundary()
    } catch (_: Exception) {
        null
    } catch (_: LinkageError) {
        null
    }

    private fun isCurrentSafely(isCurrent: () -> Boolean): Boolean = try {
        isCurrent()
    } catch (_: Exception) {
        false
    } catch (_: LinkageError) {
        false
    }

    private fun save(ledger: TemporaryPlayBoundaryLedger): Boolean = try {
        store.write(ledger)
        true
    } catch (_: Exception) {
        false
    }

    private fun TemporaryPlayBoundaryLedger.withRecord(
        key: String,
        record: TemporaryPlayBoundaryRecord,
    ) = TemporaryPlayBoundaryLedger(revisions + (key to record))

    private fun revisionKey(version: ConfigurationVersion) = "${version.packageId}:${version.revision}"

    private companion object {
        val LOCK = Any()
    }
}

private class PicoTemporaryPlayBoundaryDevice(context: Context) : TemporaryPlayBoundaryDevice {
    private val appContext = context.applicationContext

    override fun activeMap(path: String): ActiveLbeMap = settings().activeLbeMap(path)

    override fun readBoundary(): Boolean = settings().readTemporaryPlayBoundary()

    override fun writeBoundary(target: Boolean) = settings().writeTemporaryPlayBoundary(target)

    private fun settings(): PicoDeviceSettings {
        val service = ToBServiceHelper.getInstance().serviceBinder as? IToBServiceProxy
            ?: throw PicoDeviceSettings.SettingFailure("READ_FAILED")
        return PicoDeviceSettings(appContext, service)
    }
}
