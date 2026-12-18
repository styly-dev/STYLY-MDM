package com.styly.mdmclient

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.pvr.tobservice.enums.PBS_ScreenOffDelayTimeEnum
import com.pvr.tobservice.enums.PBS_SleepDelayTimeEnum
import com.pvr.tobservice.enums.PBS_SwitchEnum.S_OFF
import com.pvr.tobservice.enums.PBS_SwitchEnum.S_ON
import com.pvr.tobservice.enums.PBS_SystemFunctionSwitchEnum
import com.pvr.tobservice.enums.PBS_SystemFunctionSwitchEnum.*
import com.pvr.tobservice.interfaces.IBoolCallback
import com.pvr.tobservice.interfaces.IIntCallback
import com.pvr.tobservice.interfaces.IStringCallback
import com.pvr.tobservice.interfaces.IToBServiceProxy
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.function.Consumer

internal data class PicoShutdownSchedule(
    val enabled: Boolean,
    val hour: Int = 0,
    val minute: Int = 0,
    val repeat: Int = 0,
) {
    fun toJson() = JSONObject()
        .put("enabled", enabled)
        .put("hour", hour)
        .put("minute", minute)
        .put("repeat", repeat)

    companion object {
        fun requested(json: JSONObject): PicoShutdownSchedule {
            if (!json.getBoolean("enabled")) return PicoShutdownSchedule(false)
            return PicoShutdownSchedule(true, json.getInt("hour"), json.getInt("minute"), json.getInt("repeat"))
                .also { require(it.hour in 0..23 && it.minute in 0..59 && it.repeat in 1..127) }
        }

        fun read(service: IToBServiceProxy): PicoShutdownSchedule {
            return parsePicoShutdownScheduleStatus(service.pbsGetTimingShutDownStatusTwo(0))
        }
    }
}

/** Parses the status payload returned by `pbsGetTimingShutDownStatusTwo`. */
internal fun parsePicoShutdownScheduleStatus(raw: String): PicoShutdownSchedule {
    val state = JSONObject(raw)
    val enabled = when (state.get("open")) {
        0, 0L -> false
        1, 1L -> true
        else -> state.getBoolean("open")
    }
    if (!enabled) return PicoShutdownSchedule(false)

    val fields = state.getString("time").split(':')
    require(fields.size in 2..3) { "Shutdown status time must use HH:mm or HH:mm:ss" }
    fun timeField(value: String, maximum: Int): Int {
        require(value.length in 1..2 && value.all { it in '0'..'9' })
        return value.toInt().also { require(it in 0..maximum) }
    }
    val hour = timeField(fields[0], 23)
    val minute = timeField(fields[1], 59)
    if (fields.size == 3) timeField(fields[2], 59)
    // Keep numeric-string compatibility from getInt while rejecting fractional values.
    val repeat = state.get("repeatMode").toString().toInt()
    require(repeat in 0..127) { "Shutdown status repeatMode must be in 0..127" }
    return PicoShutdownSchedule(true, hour, minute, repeat)
}

internal fun settingOutcome(
    status: String,
    value: Any? = null,
    reason: String? = null,
) = JSONObject().apply {
    put("status", status)
    if (value != null) put("value", value)
    if (reason != null) put("reason", reason)
}

internal fun normalizeIpd(value: Any?): Double {
    val millimeters = (value as? Number)?.toDouble() ?: throw IllegalArgumentException("IPD must be numeric")
    require(millimeters in 62.0..72.0 && millimeters % 0.5 == 0.0) {
        "IPD must be 62.0–72.0 mm in 0.5 mm steps"
    }
    return millimeters
}

internal enum class LbeMapImportResult {
    ACCEPTED, FAILED, CALLBACK_TIMEOUT,
}

internal enum class ActiveLbeMap { MATCH, DIFFERENT, MODE_OFF, UNKNOWN, UNRECOGNIZED_RESULT }

internal fun inspectActiveLbeMap(readMode: () -> Boolean, compareZip: () -> Int): ActiveLbeMap = try {
    if (!readMode()) ActiveLbeMap.MODE_OFF else when (compareZip()) {
        0 -> ActiveLbeMap.MATCH
        1 -> ActiveLbeMap.DIFFERENT
        else -> ActiveLbeMap.UNRECOGNIZED_RESULT
    }
} catch (_: Exception) {
    ActiveLbeMap.UNKNOWN
} catch (_: LinkageError) {
    ActiveLbeMap.UNKNOWN
}

internal fun awaitStableAvailability(
    isAvailable: () -> Boolean,
    nowElapsed: () -> Long = SystemClock::elapsedRealtime,
    sleep: (Long) -> Unit = Thread::sleep,
    stableMillis: Long = 800L,
    timeoutMillis: Long = 10_000L,
    pollMillis: Long = 100L,
): Boolean {
    require(stableMillis > 0 && timeoutMillis >= stableMillis && pollMillis > 0)
    val deadline = nowElapsed() + timeoutMillis
    var stableSince: Long? = null
    while (true) {
        val available = try {
            isAvailable()
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw failure
        } catch (failure: PicoDeviceSettings.SettingFailure) {
            if (failure.reason != "READ_FAILED") throw failure
            false
        } catch (_: TimeoutException) {
            false
        }
        val observedAt = nowElapsed()
        if (observedAt > deadline) return false
        if (available) {
            val since = stableSince ?: observedAt.also { stableSince = it }
            if (observedAt - since >= stableMillis) return true
        } else {
            stableSince = null
        }
        val remaining = deadline - nowElapsed()
        if (remaining <= 0) return false
        val stableRemaining = stableSince?.let { stableMillis - (nowElapsed() - it) } ?: pollMillis
        sleep(minOf(pollMillis, remaining, stableRemaining.coerceAtLeast(1L)))
    }
}

internal fun settingsFailureOutcome(failure: Throwable, fallback: String): JSONObject {
    val reason = when (failure) {
        is PicoDeviceSettings.SettingFailure -> failure.reason
        is SecurityException -> "PERMISSION_DENIED"
        is TimeoutException -> "CALLBACK_TIMEOUT"
        is IllegalArgumentException -> "INVALID_VALUE"
        else -> fallback
    }
    return settingOutcome(if (reason == "UNSUPPORTED") "unsupported" else "failed", reason = reason)
}

internal class ScalarBindingLost(
    val results: JSONObject,
    val attemptedWrites: Set<String>,
    cause: Throwable,
) : Exception("TobService disconnected while applying package settings", cause)

private fun Throwable.hasDeadObjectCause(): Boolean {
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    var failure: Throwable? = this
    while (failure != null && seen.add(failure)) {
        if (failure is DeadObjectException) return true
        failure = failure.cause
    }
    return false
}

internal fun safetyZoneFailureOutcome(failure: Throwable, fallback: String): JSONObject {
    // Map acquisition has its own rebind path. Safety zone is re-read before each write.
    if (failure.hasDeadObjectCause()) throw ScalarBindingLost(JSONObject(), emptySet(), failure)
    return settingsFailureOutcome(failure, fallback)
}

internal fun applyPicoLauncher(
    packageName: String?,
    appEnabled: (String) -> Boolean?,
    setLauncher: (String?) -> Int,
): JSONObject {
    if (packageName == null || packageName.length > 255) return settingOutcome("failed", reason = "INVALID_VALUE")
    return try {
        var missing = false
        if (packageName.isNotEmpty()) {
            if (!packageName.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))) {
                return settingOutcome("failed", reason = "INVALID_VALUE")
            }
            when (appEnabled(packageName)) {
                null -> missing = true
                false -> return settingOutcome("failed", packageName, "APP_DISABLED")
                true -> Unit
            }
        }
        when (setLauncher(packageName.takeUnless { missing || it.isEmpty() })) {
            0 -> if (missing) settingOutcome("waiting", packageName, "APP_NOT_INSTALLED")
                else settingOutcome("applied", packageName)
            -2 -> settingOutcome("unsupported", reason = "UNSUPPORTED")
            else -> settingOutcome("failed", reason = "WRITE_FAILED")
        }
    } catch (failure: LinkageError) {
        if (failure.hasDeadObjectCause()) throw failure
        settingOutcome("unsupported", reason = "UNSUPPORTED")
    } catch (failure: Exception) {
        if (failure.hasDeadObjectCause()) throw failure
        settingsFailureOutcome(failure, "WRITE_FAILED")
    }
}

internal fun picoHomeAppEnabled(context: Context, packageName: String): Boolean? = try {
    context.packageManager.getApplicationInfo(packageName, 0).enabled
} catch (_: PackageManager.NameNotFoundException) {
    null
}

internal fun pollBluetoothState(
    target: Boolean?,
    nowElapsed: () -> Long = SystemClock::elapsedRealtime,
    sleep: (Long) -> Unit = Thread::sleep,
    readState: () -> Boolean?,
): Boolean? {
    val deadline = nowElapsed() + 2_000L
    var actual: Boolean? = null
    while (nowElapsed() < deadline) {
        actual = readState()
        if (actual != null && (target == null || actual == target)) return actual
        val remaining = deadline - nowElapsed()
        if (remaining > 0) sleep(minOf(remaining, 100L))
    }
    return actual
}

private fun awaitBluetooth(context: Context, target: Boolean?): Boolean? {
    val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        ?: throw PicoDeviceSettings.SettingFailure("UNSUPPORTED")
    return pollBluetoothState(target) {
        when (adapter.state) {
            BluetoothAdapter.STATE_OFF -> false
            BluetoothAdapter.STATE_ON -> true
            else -> null
        }
    }
}

private fun duration(seconds: Int): Int = if (seconds == -1) Int.MAX_VALUE else seconds

internal fun shouldWriteScreenOffFirst(requestedSleep: Int, currentSleep: Int, currentScreenOff: Int): Boolean {
    val requested = duration(requestedSleep)
    return requested < minOf(duration(currentSleep), duration(currentScreenOff))
}

/** Blocking adapter for the two asynchronous Large Space mode calls on TobService. */
internal class PicoLbeMode(
    val readStatus: () -> String,
    val setEnabled: (Boolean) -> Boolean,
) {
    constructor(service: IToBServiceProxy) : this(
        readStatus = {
            val result = CompletableFuture<String>()
            service.pbsGetSwitchLargeSpaceStatus(object : IStringCallback.Stub() {
                override fun callback(value: String) { result.complete(value) }
            }, 0)
            result.get(2, TimeUnit.SECONDS)
        },
        setEnabled = { target ->
            val result = CompletableFuture<Boolean>()
            service.pbsSwitchLargeSpaceScene(object : IBoolCallback.Stub() {
                override fun callBack(value: Boolean) { result.complete(value) }
            }, target, 0)
            result.get(30, TimeUnit.SECONDS)
        },
    )

    fun isEnabled(): Boolean = when (readStatus()) {
        "0" -> false
        "1" -> true
        else -> throw PicoDeviceSettings.SettingFailure("READ_FAILED")
    }
}

private fun awaitCallback(register: (IIntCallback) -> Unit): Int {
    val result = CompletableFuture<Int>()
    register(object : IIntCallback.Stub() {
        override fun callback(value: Int) { result.complete(value) }
    })
    return result.get(2, TimeUnit.SECONDS)
}

/** Applies persistent PUI settings off the main thread and reads them back after all writes. */
internal class PicoDeviceSettings(
    private val context: Context,
    private val service: IToBServiceProxy,
    private val lbeMode: PicoLbeMode = PicoLbeMode(service),
    private val readSwitchStatus: (PBS_SystemFunctionSwitchEnum) -> Int = { key ->
        awaitCallback { service.pbsGetSwitchSystemFunctionStatus(key, it, 0) }
    },
    private val pollBluetooth: (Boolean?) -> Boolean? = { target -> awaitBluetooth(context, target) },
    private val bindingIsCurrent: () -> Boolean = { true },
    private val nowElapsed: () -> Long = SystemClock::elapsedRealtime,
) {
    companion object {
        internal val switches: Map<String, PBS_SystemFunctionSwitchEnum> = mapOf(
            "autoSleep" to SFS_AUTOSLEEP,
            "showDock" to SFS_NAVGATION_SWITCH,
            "bluetooth" to SFS_BLUE_TOOTH,
            "wifiPower" to SFS_POWER_CTRL_WIFI_ENABLE,
            "controllerUI" to SFS_CONTROLLER_UI,
            "gesture" to SFS_GESTURE_RECOGNITION,
            "gestureHome" to SFS_GESTURE_RECOGNITION_HOME_ENABLE,
            "gestureReset" to SFS_GESTURE_RECOGNITION_RESET_ENABLE,
            "volumeUI" to SFS_VOLUME_UI,
            "securityZone" to SFS_SECURITY_ZONE_PERMANENTLY,
            "boundaryConfirmation" to SFS_BOUNDARY_CONFIRMATION_SCREEN,
            "proximity" to SFS_PSENSOR,
            "seeThrough" to SFS_QUICK_SEETHROUGH_MODE,
            "usbBoot" to SFS_USB_BOOT,
            "appUpdateAllowed" to SFS_SYSTEM_UPDATE_APP,
            "systemUpdateAllowed" to SFS_SYSTEM_UPDATE_OTA,
            "usb" to SFS_USB,
            "wirelessAdb" to SFS_WIRELESS_USB_ADB,
            "usbCopy" to SFS_AUTO_COPY_FILES_FROM_USB_DEVICE,
        )
        private val sleepDelays = PBS_SleepDelayTimeEnum.values().associateBy { it.index }
        private val screenOffDelays = PBS_ScreenOffDelayTimeEnum.values().associateBy { it.index }
        private const val DISABLE_DOZE = "pico_tob_disable_doze"
        private const val DEVELOPER_MENU_VISIBLE = "tab_key_developerextra_item_visible"
    }

    fun apply(
        values: JSONObject,
        overwrite: Boolean,
        previouslyWritten: Set<String> = emptySet(),
    ): JSONObject {
        val results = JSONObject()
        val written = linkedMapOf<String, Any>()
        val attemptedWrites = mutableSetOf<String>()

        fun throwIfBindingLost(failure: Throwable? = null) {
            if (failure is ScalarBindingLost) throw failure
            if (failure?.hasDeadObjectCause() != true && bindingIsCurrent()) return
            val cause = failure ?: IllegalStateException("TobService binding is no longer current")
            throw ScalarBindingLost(results, attemptedWrites, cause)
        }

        fun configure(key: String) {
            if (!values.has(key)) return
            var error = "READ_FAILED"
            try {
                throwIfBindingLost()
                val target = requested(key, values)
                if (key == "ipd") {
                    applyIpd(target as Double) { results.put(key, it) }
                    throwIfBindingLost()
                    return
                }
                val current = read(key)
                throwIfBindingLost()
                // Repeating the LBE switch can bring the PICO app to the foreground.
                if ((overwrite && key != "lbeMode" && key !in previouslyWritten) ||
                    !matches(key, current, target)) {
                    error = "WRITE_FAILED"
                    throwIfBindingLost()
                    attemptedWrites += key
                    write(key, target)
                    throwIfBindingLost()
                    // Dependent settings such as screen-off delay read the current
                    // sleep delay, so let the firmware finish each write.
                    if (key != "lbeMode" || target != true) awaitValue(key, target)
                    throwIfBindingLost()
                }
                written[key] = target
            } catch (failure: LinkageError) {
                throwIfBindingLost(failure)
                results.put(key, settingsFailureOutcome(failure, error))
            } catch (failure: Exception) {
                throwIfBindingLost(failure)
                results.put(key, settingsFailureOutcome(failure, error))
            }
        }

        fun verify(key: String, target: Any): JSONObject = try {
            throwIfBindingLost()
            if (key == "lbeMode" && target == true) {
                val stable = awaitStableAvailability(isAvailable = lbeMode::isEnabled, nowElapsed = nowElapsed)
                val actual = lbeMode.isEnabled()
                val result = if (stable && actual) settingOutcome("applied", true)
                else settingOutcome("failed", actual, "READBACK_MISMATCH")
                throwIfBindingLost()
                result
            } else {
                val actual = read(key)
                val value = if (actual is PicoShutdownSchedule) actual.toJson() else actual
                val result = if (matches(key, actual, target)) settingOutcome("applied", value)
                else settingOutcome("failed", value, "READBACK_MISMATCH")
                throwIfBindingLost()
                result
            }
        } catch (failure: LinkageError) {
            throwIfBindingLost(failure)
            settingsFailureOutcome(failure, "READ_FAILED")
        } catch (failure: Exception) {
            throwIfBindingLost(failure)
            settingsFailureOutcome(failure, "READ_FAILED")
        }

        // PICO may reject a request to stop LBE once Safety zone is off.
        val disableSafetyZone = values.opt("securityZone") == false
        val stopLbeFirst = disableSafetyZone && values.opt("lbeMode") == false
        if (stopLbeFirst) {
            configure("lbeMode")
            written.remove("lbeMode")?.let { results.put("lbeMode", verify("lbeMode", it)) }
        }
        if (disableSafetyZone) {
            val lbeResult = if (stopLbeFirst) results.optJSONObject("lbeMode") else verify("lbeMode", false)
            if (lbeResult?.optString("status") == "applied") {
                configure("securityZone")
            } else {
                results.put("securityZone", settingOutcome("failed", reason = "LBE_MODE_OFF_REQUIRED"))
            }
        }

        switches.keys.forEach { key ->
            if (!disableSafetyZone || key != "securityZone") configure(key)
        }
        configure("brightness")
        configure("developerMenu")

        // Increase sleep first when extending the window. If reducing it below
        // the current screen-off delay, reduce the screen-off delay first.
        throwIfBindingLost()
        val screenFirst = values.has("sleepDelay") && values.has("screenOff") && try {
            val requested = values.getInt("sleepDelay")
            val currentSleep = readSleepDelay()
            // An unchanged or longer sleep delay needs no screen-off query to select the order.
            val currentScreenOff = if (duration(requested) < duration(currentSleep)) readScreenOffDelay() else currentSleep
            shouldWriteScreenOffFirst(requested, currentSleep, currentScreenOff)
        } catch (failure: Throwable) {
            throwIfBindingLost(failure)
            false
        }
        if (screenFirst) configure("screenOff")
        configure("sleepDelay")
        if (!screenFirst) configure("screenOff")
        configure("shutdown")
        configure("ipd")
        if (!stopLbeFirst) configure("lbeMode")

        if (values.has("startupApp")) {
            try {
                throwIfBindingLost()
                val outcome = applyPicoLauncher(
                    values.opt("startupApp") as? String,
                    appEnabled = { packageName -> picoHomeAppEnabled(context, packageName) },
                    setLauncher = service::setLauncher,
                )
                if (outcome.optString("status") == "failed") throwIfBindingLost()
                results.put("startupApp", outcome)
                throwIfBindingLost()
            } catch (failure: LinkageError) {
                throwIfBindingLost(failure)
                throw failure
            } catch (failure: Exception) {
                throwIfBindingLost(failure)
                throw failure
            }
        }

        for ((key, target) in written) results.put(key, verify(key, target))
        return results
    }

    private fun requested(key: String, values: JSONObject): Any = when (key) {
        "brightness" -> values.getInt(key).also { require(it in 1..100) }
        "sleepDelay" -> values.getInt(key).also { require(it in sleepDelays) }
        "screenOff" -> values.getInt(key).also { require(it in screenOffDelays) }
        "shutdown" -> PicoShutdownSchedule.requested(values.getJSONObject(key))
        "ipd" -> normalizeIpd(values.opt(key))
        else -> values.getBoolean(key)
    }

    private fun read(key: String): Any = when (key) {
        "brightness" -> {
            val raw = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            (raw * 100 + 127) / 255
        }
        "sleepDelay" -> readSleepDelay()
        "screenOff" -> readScreenOffDelay()
        "shutdown" -> synchronized(PowerCycleTimers) { PicoShutdownSchedule.read(service) }
        "lbeMode" -> lbeMode.isEnabled()
        "bluetooth" -> pollBluetooth(null) ?: throw SettingFailure("READ_FAILED")
        "developerMenu" -> {
            if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
                throw SettingFailure("PERMISSION_DENIED")
            }
            when (Settings.Global.getInt(context.contentResolver, DEVELOPER_MENU_VISIBLE, -1)) {
                0 -> false
                1 -> true
                else -> throw SettingFailure("UNSUPPORTED")
            }
        }
        else -> when (readSwitchStatus(switches.getValue(key))) {
            0 -> false
            1 -> true
            2, -2 -> throw SettingFailure("UNSUPPORTED")
            else -> throw SettingFailure("READ_FAILED")
        }
    }

    private fun write(key: String, target: Any) {
        when (key) {
            "brightness" -> {
                val raw = ((target as Int) * 255 + 50) / 100
                checkWrite(service.setScreenBrightness(raw, 0))
            }
            "sleepDelay" -> {
                val seconds = target as Int
                if (duration(seconds) < duration(readScreenOffDelay())) throw SettingFailure("DELAY_CONFLICT")
                // This overload sends -1 for Never, which also disables PICO doze.
                checkWrite(service.setSystemAutoSleepTime(sleepDelays.getValue(seconds)))
            }
            "screenOff" -> {
                val seconds = target as Int
                if (duration(seconds) > duration(readSleepDelay())) throw SettingFailure("DELAY_CONFLICT")
                checkWrite(awaitCallback { service.pbsPropertySetScreenOffDelay(screenOffDelays.getValue(seconds), it) })
            }
            "shutdown" -> synchronized(PowerCycleTimers) {
                if (UpdateJournal.powerCycleTimersSet(context)) throw SettingFailure("UPDATE_TIMER_ACTIVE")
                val schedule = target as PicoShutdownSchedule
                checkWrite(if (schedule.enabled) {
                    service.openTimingShutdown(schedule.hour, schedule.minute, schedule.repeat)
                } else {
                    service.closeTimingShutdown()
                })
            }
            "lbeMode" -> {
                val opened = lbeMode.setEnabled(target as Boolean)
                if (!opened) throw SettingFailure("WRITE_FAILED")
            }
            "developerMenu" -> {
                if (!Settings.Global.putInt(context.contentResolver, DEVELOPER_MENU_VISIBLE, if (target as Boolean) 1 else 0)) {
                    throw SettingFailure("WRITE_FAILED")
                }
            }
            else -> service.pbsSwitchSystemFunction(switches.getValue(key), if (target as Boolean) S_ON else S_OFF, 0)
        }
    }

    private fun readSleepDelay(): Int = service.pbsPropertyGetSleepDelay(0).index
    private fun readScreenOffDelay(): Int = service.pbsPropertyGetScreenOffDelay(0).index

    private fun applyIpd(target: Double, recordOutcome: (JSONObject) -> Unit) {
        val callback = CompletableFuture<Int>()
        fun recordCallback(code: Int) {
            recordOutcome(when (code) {
                0 -> settingOutcome("applied", target, "ACCEPTED_UNVERIFIED")
                -2 -> settingOutcome("unsupported", reason = "UNSUPPORTED")
                else -> settingOutcome("failed", target, "WRITE_FAILED")
            })
        }
        try {
            service.pbsSetIPD(target.toFloat(), Consumer { callback.complete(it) })
            recordCallback(callback.get(15, TimeUnit.SECONDS))
        } catch (failure: Throwable) {
            if (failure !is Exception && failure !is LinkageError) throw failure
            if (failure.hasDeadObjectCause() || !bindingIsCurrent()) {
                // An acknowledgement can arrive before the setter reports a dead Binder.
                if (callback.isDone) recordCallback(callback.get())
                throw failure
            }
            if (failure is LinkageError) recordOutcome(settingOutcome("unsupported", reason = "UNSUPPORTED"))
            else recordOutcome(settingsFailureOutcome(failure, "WRITE_FAILED"))
        }
    }

    fun importLbeMap(path: String): LbeMapImportResult = try {
        val result = awaitMapImportCallback { callback -> service.importMapByPath(path, callback, 0) }
        Log.i("ConfigurationPackages", "LBE map import callback code=$result")
        if (result == 0) LbeMapImportResult.ACCEPTED else LbeMapImportResult.FAILED
    } catch (_: TimeoutException) {
        LbeMapImportResult.CALLBACK_TIMEOUT
    } catch (_: LinkageError) {
        LbeMapImportResult.FAILED
    } catch (_: Exception) {
        LbeMapImportResult.FAILED
    }

    fun activeLbeMap(path: String): ActiveLbeMap = inspectActiveLbeMap(lbeMode::isEnabled) {
        awaitCallback { service.isMapInEffect(path, it, 0) }
    }

    fun readSafetyZone(): Boolean = read("securityZone") as Boolean

    fun enableSafetyZoneForLbe(isCurrent: () -> Boolean): JSONObject {
        fun checkCurrent() {
            if (!isCurrent()) throw StaleConfigurationException()
        }

        var failureReason = "READ_FAILED"
        return try {
            checkCurrent()
            val enabled = readSafetyZone()
            checkCurrent()
            if (enabled) return settingOutcome("applied", true)

            failureReason = "WRITE_FAILED"
            write("securityZone", true)
            awaitValue("securityZone", true)
            failureReason = "READ_FAILED"
            checkCurrent()
            val actual = readSafetyZone()
            checkCurrent()
            if (actual) settingOutcome("applied", true)
            else settingOutcome("failed", false, "READBACK_MISMATCH")
        } catch (failure: StaleConfigurationException) {
            throw failure
        } catch (failure: LinkageError) {
            safetyZoneFailureOutcome(failure, failureReason)
        } catch (failure: Exception) {
            safetyZoneFailureOutcome(failure, failureReason)
        }
    }

    fun readTemporaryPlayBoundary(): Boolean = when (
        readSwitchStatus(SFS_ALLOW_RESET_BOUNDARY)
    ) {
        0 -> false
        1 -> true
        else -> throw SettingFailure("READ_FAILED")
    }

    fun writeTemporaryPlayBoundary(target: Boolean) {
        service.pbsSwitchSystemFunction(SFS_ALLOW_RESET_BOUNDARY, if (target) S_ON else S_OFF, 0)
    }

    private fun awaitMapImportCallback(register: (IIntCallback) -> Unit): Int {
        val result = CompletableFuture<Int>()
        register(object : IIntCallback.Stub() {
            override fun callback(value: Int) { result.complete(value) }
        })
        return result.get(60, TimeUnit.SECONDS)
    }

    private fun awaitValue(key: String, target: Any) {
        if (key == "bluetooth") {
            // A transition at this deadline is resolved by the final readback.
            pollBluetooth(target as Boolean)
            return
        }
        val deadline = nowElapsed() + 2_000L
        while (!matches(key, read(key), target) && nowElapsed() < deadline) {
            Thread.sleep(100)
        }
    }

    private fun matches(key: String, actual: Any, target: Any): Boolean =
        actual == target && (key != "sleepDelay" || target != -1 ||
            Settings.Global.getInt(context.contentResolver, DISABLE_DOZE, 0) == 1)

    private fun checkWrite(code: Int) {
        if (code != 0) throw SettingFailure(if (code == -2) "UNSUPPORTED" else "WRITE_FAILED")
    }

    internal class SettingFailure(val reason: String) : Exception()
}
