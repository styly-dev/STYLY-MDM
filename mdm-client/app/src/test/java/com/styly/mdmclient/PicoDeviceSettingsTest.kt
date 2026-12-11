package com.styly.mdmclient

import android.content.ContextWrapper
import android.os.DeadObjectException
import com.pvr.tobservice.enums.PBS_SystemFunctionSwitchEnum.SFS_ALLOW_RESET_BOUNDARY
import com.pvr.tobservice.enums.PBS_SystemFunctionSwitchEnum.SFS_BOUNDARY_CONFIRMATION_SCREEN
import com.pvr.tobservice.enums.PBS_SystemFunctionSwitchEnum.SFS_NAVGATION_SWITCH
import com.pvr.tobservice.enums.PBS_SystemFunctionSwitchEnum.SFS_SECURITY_ZONE_PERMANENTLY
import com.pvr.tobservice.enums.PBS_SystemFunctionSwitchEnum.SFS_SYSTEM_UPDATE_APP
import com.pvr.tobservice.enums.PBS_SystemFunctionSwitchEnum.SFS_SYSTEM_UPDATE_OTA
import com.pvr.tobservice.enums.PBS_SystemFunctionSwitchEnum
import com.pvr.tobservice.enums.PBS_SwitchEnum.S_OFF
import com.pvr.tobservice.enums.PBS_SwitchEnum.S_ON
import com.pvr.tobservice.interfaces.IIntCallback
import com.pvr.tobservice.interfaces.IToBServiceProxy
import org.json.JSONObject
import java.lang.reflect.Proxy
import java.util.concurrent.TimeoutException
import java.util.function.Consumer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PicoDeviceSettingsTest {
    @Test
    fun `a dead SDK binder stops later scalar writes and the next binding reads before retry`() {
        val switches = mutableMapOf<PBS_SystemFunctionSwitchEnum, Boolean>()
        val writes = mutableListOf<PBS_SystemFunctionSwitchEnum>()
        var disconnect = true
        val sdk = IToBServiceProxy::class.java
        val service = Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, method, args ->
            when (method.name) {
                "pbsSwitchSystemFunction" -> {
                    val key = args[0] as PBS_SystemFunctionSwitchEnum
                    writes += key
                    switches[key] = args[1] == S_ON
                    if (disconnect) throw DeadObjectException()
                    null
                }
                else -> error("Unexpected TobService call: ${method.name}")
            }
        } as IToBServiceProxy
        val values = JSONObject().put("showDock", true).put("boundaryConfirmation", false)

        fun settings() = PicoDeviceSettings(
            ContextWrapper(null), service,
            lbeMode = PicoLbeMode({ "0" }, { false }),
            readSwitchStatus = { key -> if (switches[key] == true) 1 else 0 },
        )

        val lost = assertThrows(ScalarBindingLost::class.java) { settings().apply(values, overwrite = false) }
        assertEquals(setOf("showDock"), lost.attemptedWrites)
        assertFalse(lost.results.has("showDock"))
        assertEquals(listOf(SFS_NAVGATION_SWITCH), writes)

        disconnect = false
        settings().apply(values, overwrite = true, previouslyWritten = lost.attemptedWrites)
        assertEquals(listOf(SFS_NAVGATION_SWITCH, SFS_BOUNDARY_CONFIRMATION_SCREEN), writes)
    }

    @Test
    fun `ordinary scalar errors still report per setting and allow later writes`() {
        var launcherCalls = 0
        val sdk = IToBServiceProxy::class.java
        val service = Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, method, args ->
            when (method.name) {
                "setLauncher" -> { launcherCalls++; 0 }
                else -> error("Unexpected TobService call: ${method.name}")
            }
        } as IToBServiceProxy
        val lbe = PicoLbeMode({ "0" }) { throw IllegalStateException("ordinary write failure") }
        val settings = PicoDeviceSettings(
            ContextWrapper(null), service, lbe,
        )

        val results = settings.apply(JSONObject().put("lbeMode", true).put("startupApp", ""), overwrite = false)

        assertEquals("failed", results.getJSONObject("lbeMode").getString("status"))
        assertEquals("WRITE_FAILED", results.getJSONObject("lbeMode").getString("reason"))
        assertEquals("applied", results.getJSONObject("startupApp").getString("status"))
        assertEquals(1, launcherCalls)
    }

    @Test
    fun `an expired binding stops after a write that returned normally`() {
        val switches = mutableMapOf<PBS_SystemFunctionSwitchEnum, Boolean>()
        val writes = mutableListOf<PBS_SystemFunctionSwitchEnum>()
        var bindingCurrent = true
        val sdk = IToBServiceProxy::class.java
        val service = Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, method, args ->
            when (method.name) {
                "pbsSwitchSystemFunction" -> {
                    val key = args[0] as PBS_SystemFunctionSwitchEnum
                    writes += key
                    switches[key] = args[1] == S_ON
                    bindingCurrent = false
                    null
                }
                else -> error("Unexpected TobService call: ${method.name}")
            }
        } as IToBServiceProxy
        val settings = PicoDeviceSettings(
            ContextWrapper(null), service,
            lbeMode = PicoLbeMode({ "0" }, { false }),
            readSwitchStatus = { key -> if (switches[key] == true) 1 else 0 },
            bindingIsCurrent = { bindingCurrent },
        )

        val lost = assertThrows(ScalarBindingLost::class.java) {
            settings.apply(JSONObject().put("showDock", true).put("boundaryConfirmation", true), overwrite = false)
        }

        assertEquals(setOf("showDock"), lost.attemptedWrites)
        assertFalse(lost.results.has("showDock"))
        assertEquals(listOf(SFS_NAVGATION_SWITCH), writes)
    }

    @Test
    fun `an accepted IPD callback is retained when a wrapped binder failure follows`() {
        var ipdCalls = 0
        var launcherCalls = 0
        val sdk = IToBServiceProxy::class.java
        val service = Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, method, args ->
            when (method.name) {
                "pbsSetIPD" -> {
                    ipdCalls++
                    @Suppress("UNCHECKED_CAST")
                    (args[1] as Consumer<Int>).accept(0)
                    throw IllegalStateException("SDK wrapper", DeadObjectException())
                }
                "setLauncher" -> { launcherCalls++; 0 }
                else -> error("Unexpected TobService call: ${method.name}")
            }
        } as IToBServiceProxy
        val request = JSONObject().put("ipd", 62.5).put("startupApp", "")

        val lost = assertThrows(ScalarBindingLost::class.java) {
            PicoDeviceSettings(ContextWrapper(null), service).apply(request, overwrite = false)
        }

        assertEquals(1, ipdCalls)
        assertEquals(0, launcherCalls)
        assertEquals("applied", lost.results.getJSONObject("ipd").getString("status"))
        assertEquals("ACCEPTED_UNVERIFIED", lost.results.getJSONObject("ipd").getString("reason"))
        assertFalse(lost.results.has("startupApp"))
    }

    @Test
    fun `an IPD timeout after its SDK binding expires is left unresolved`() {
        var bindingCurrent = true
        var ipdCalls = 0
        val sdk = IToBServiceProxy::class.java
        val service = Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, method, _ ->
            if (method.name == "pbsSetIPD") {
                ipdCalls++
                bindingCurrent = false
                throw TimeoutException("IPD callback did not arrive")
            } else {
                error("Unexpected TobService call: ${method.name}")
            }
        } as IToBServiceProxy

        val lost = assertThrows(ScalarBindingLost::class.java) {
            PicoDeviceSettings(
                ContextWrapper(null), service,
                bindingIsCurrent = { bindingCurrent },
            ).apply(JSONObject().put("ipd", 62.5), overwrite = false)
        }

        assertEquals(1, ipdCalls)
        assertFalse(lost.results.has("ipd"))
    }

    @Test
    fun `an accepted IPD callback is retained when the binding expires on return`() {
        var bindingCurrent = true
        var launcherCalls = 0
        val sdk = IToBServiceProxy::class.java
        val service = Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, method, args ->
            when (method.name) {
                "pbsSetIPD" -> {
                    @Suppress("UNCHECKED_CAST")
                    (args[1] as Consumer<Int>).accept(0)
                    bindingCurrent = false
                    null
                }
                "setLauncher" -> { launcherCalls++; 0 }
                else -> error("Unexpected TobService call: ${method.name}")
            }
        } as IToBServiceProxy

        val lost = assertThrows(ScalarBindingLost::class.java) {
            PicoDeviceSettings(
                ContextWrapper(null), service,
                bindingIsCurrent = { bindingCurrent },
            ).apply(JSONObject().put("ipd", 62.5).put("startupApp", ""), overwrite = false)
        }

        assertEquals(0, launcherCalls)
        assertEquals("applied", lost.results.getJSONObject("ipd").getString("status"))
        assertEquals("ACCEPTED_UNVERIFIED", lost.results.getJSONObject("ipd").getString("reason"))
        assertFalse(lost.results.has("startupApp"))
    }

    @Test
    fun `dock visibility maps to the PICO navigation bar switch`() {
        assertEquals(SFS_NAVGATION_SWITCH, PicoDeviceSettings.switches["showDock"])
    }

    @Test
    fun `update permissions and map retrieval confirmation use their own PICO switches`() {
        assertEquals(SFS_SYSTEM_UPDATE_APP, PicoDeviceSettings.switches["appUpdateAllowed"])
        assertEquals(SFS_SYSTEM_UPDATE_OTA, PicoDeviceSettings.switches["systemUpdateAllowed"])
        assertEquals(SFS_BOUNDARY_CONFIRMATION_SCREEN, PicoDeviceSettings.switches["boundaryConfirmation"])
    }

    @Test
    fun `the rebooting temporary boundary switch is excluded from automatic writes`() {
        assertFalse(PicoDeviceSettings.switches.containsValue(SFS_ALLOW_RESET_BOUNDARY))
    }

    @Test
    fun `apply owns the LBE switch and reports the IPD callback without reading a lens position`() {
        var ipdCode = 0
        val lensRequests = mutableListOf<Float>()
        val sdk = IToBServiceProxy::class.java
        val service = Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, method, args ->
            check(method.name == "pbsSetIPD") { method.name }
            lensRequests += args[0] as Float
            @Suppress("UNCHECKED_CAST")
            (args[1] as Consumer<Int>).accept(ipdCode)
            null
        } as IToBServiceProxy
        var mode = false
        val switchCalls = mutableListOf<Boolean>()
        val lbe = PicoLbeMode(
            readStatus = { if (mode) "1" else "0" },
            setEnabled = { target -> switchCalls += target; mode = target; true },
        )
        var elapsed = 0L
        val settings = PicoDeviceSettings(ContextWrapper(null), service, lbe) { elapsed += 200L; elapsed }
        val request = JSONObject().put("lbeMode", true).put("ipd", 62.5)
        val applied = settings.apply(request, overwrite = false)
        assertEquals("applied", applied.getJSONObject("lbeMode").getString("status"))
        assertEquals(true, applied.getJSONObject("lbeMode").getBoolean("value"))
        assertEquals("ACCEPTED_UNVERIFIED", applied.getJSONObject("ipd").getString("reason"))
        assertEquals(62.5, applied.getJSONObject("ipd").getDouble("value"), 0.0)

        ipdCode = -2
        val overwrite = settings.apply(request, overwrite = true)
        assertEquals("applied", overwrite.getJSONObject("lbeMode").getString("status"))
        assertEquals("unsupported", overwrite.getJSONObject("ipd").getString("status"))
        assertEquals(listOf(true), switchCalls)
        assertEquals(listOf(62.5f, 62.5f), lensRequests)

        val disabled = settings.apply(JSONObject().put("lbeMode", false), overwrite = false)
        assertEquals(false, disabled.getJSONObject("lbeMode").getBoolean("value"))
        assertEquals(listOf(true, false), switchCalls)
    }

    @Test
    fun `turning safety zone off stops LBE first`() {
        var lbeEnabled = true
        var safetyZoneEnabled = true
        val events = mutableListOf<String>()
        val sdk = IToBServiceProxy::class.java
        val service = Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, method, args ->
            when (method.name) {
                "pbsGetSwitchSystemFunctionStatus" -> {
                    (args[1] as IIntCallback).callback(if (safetyZoneEnabled) 1 else 0)
                    null
                }
                "pbsSwitchSystemFunction" -> {
                    val target = args[1]
                    events += if (target == S_OFF) "safety-off" else "safety-on"
                    safetyZoneEnabled = target == S_ON
                    null
                }
                else -> error("Unexpected TobService call: ${method.name}")
            }
        } as IToBServiceProxy
        val lbe = PicoLbeMode(
            readStatus = { if (lbeEnabled) "1" else "0" },
            setEnabled = { target ->
                events += if (target) "lbe-on" else "lbe-off"
                lbeEnabled = target
                true
            },
        )
        var elapsed = 0L
        val settings = PicoDeviceSettings(
            ContextWrapper(null), service, lbe,
            readSwitchStatus = { if (safetyZoneEnabled) 1 else 0 },
            nowElapsed = { elapsed += 200L; elapsed },
        )

        val applied = settings.apply(JSONObject().put("lbeMode", false).put("securityZone", false), overwrite = false)

        assertEquals(applied.toString(), "applied", applied.getJSONObject("lbeMode").getString("status"))
        assertEquals(applied.toString(), "applied", applied.getJSONObject("securityZone").getString("status"))
        assertFalse(lbeEnabled)
        assertFalse(safetyZoneEnabled)
        assertTrue(events.indexOf("lbe-off") < events.indexOf("safety-off"))
    }

    @Test
    fun `failed LBE stop blocks safety zone off`() {
        var lbeEnabled = true
        val service = Proxy.newProxyInstance(
            IToBServiceProxy::class.java.classLoader,
            arrayOf(IToBServiceProxy::class.java),
        ) { _, method, _ -> error("Unexpected TobService call: ${method.name}") } as IToBServiceProxy
        val lbe = PicoLbeMode(
            readStatus = { if (lbeEnabled) "1" else "0" },
            setEnabled = { target ->
                if (!target) false else true
            },
        )
        val settings = PicoDeviceSettings(ContextWrapper(null), service, lbe)

        val applied = settings.apply(JSONObject().put("lbeMode", false).put("securityZone", false), overwrite = false)

        assertEquals("failed", applied.getJSONObject("lbeMode").getString("status"))
        assertEquals("WRITE_FAILED", applied.getJSONObject("lbeMode").getString("reason"))
        assertEquals("failed", applied.getJSONObject("securityZone").getString("status"))
        assertEquals("LBE_MODE_OFF_REQUIRED", applied.getJSONObject("securityZone").getString("reason"))
        assertTrue(lbeEnabled)
    }

    @Test
    fun `safety zone off requires LBE off even when LBE is unmanaged`() {
        for (status in listOf("1", null, "0")) {
            var safetyZoneEnabled = true
            var dockVisible = true
            val sdk = IToBServiceProxy::class.java
            val service = Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, method, args ->
                check(method.name == "pbsSwitchSystemFunction") { method.name }
                when (args[0]) {
                    SFS_SECURITY_ZONE_PERMANENTLY -> safetyZoneEnabled = args[1] == S_ON
                    SFS_NAVGATION_SWITCH -> dockVisible = args[1] == S_ON
                    else -> error("Unexpected PICO switch: ${args[0]}")
                }
                null
            } as IToBServiceProxy
            val lbe = PicoLbeMode(
                readStatus = { status ?: throw TimeoutException() },
                setEnabled = { throw AssertionError("Unmanaged LBE must not be written") },
            )
            var elapsed = 0L
            val settings = PicoDeviceSettings(
                ContextWrapper(null), service, lbe,
                readSwitchStatus = { key ->
                    val enabled = when (key) {
                        SFS_SECURITY_ZONE_PERMANENTLY -> safetyZoneEnabled
                        SFS_NAVGATION_SWITCH -> dockVisible
                        else -> error("Unexpected PICO switch: $key")
                    }
                    if (enabled) 1 else 0
                },
                nowElapsed = { elapsed += 2_000L; elapsed },
            )

            val request = JSONObject().put("securityZone", false).put("showDock", false)
            val applied = settings.apply(request, overwrite = false)
            val safety = applied.getJSONObject("securityZone")
            if (status == "0") {
                assertEquals("applied", safety.getString("status"))
                assertFalse(safetyZoneEnabled)
            } else {
                assertEquals("LBE status $status", "failed", safety.getString("status"))
                assertEquals("LBE_MODE_OFF_REQUIRED", safety.getString("reason"))
                assertTrue(safetyZoneEnabled)
            }
            assertFalse(applied.has("lbeMode"))
            assertEquals("applied", applied.getJSONObject("showDock").getString("status"))
            assertFalse(dockVisible)
        }
    }

    @Test
    fun `enabling safety zone is idempotent and stops before a stale request writes`() {
        var safetyZoneEnabled = false
        var writes = 0
        val sdk = IToBServiceProxy::class.java
        val service = Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, method, args ->
            when (method.name) {
                "pbsGetSwitchSystemFunctionStatus" -> {
                    (args[1] as IIntCallback).callback(if (safetyZoneEnabled) 1 else 0)
                    null
                }
                "pbsSwitchSystemFunction" -> {
                    writes++
                    safetyZoneEnabled = args[1] == S_ON
                    null
                }
                else -> error("Unexpected TobService call: ${method.name}")
            }
        } as IToBServiceProxy
        var elapsed = 0L
        val settings = PicoDeviceSettings(
            ContextWrapper(null), service,
            readSwitchStatus = { if (safetyZoneEnabled) 1 else 0 },
            nowElapsed = { elapsed += 200L; elapsed },
        )

        val first = settings.enableSafetyZoneForLbe { true }
        val repeated = settings.enableSafetyZoneForLbe { true }

        assertEquals(first.toString(), "applied", first.getString("status"))
        assertEquals("applied", repeated.getString("status"))
        assertEquals(true, safetyZoneEnabled)
        assertEquals(1, writes)
        assertThrows(StaleConfigurationException::class.java) {
            settings.enableSafetyZoneForLbe { false }
        }
        assertEquals(1, writes)
    }

    @Test
    fun `only the SDK match code while LBE is On verifies a venue ZIP`() {
        assertEquals(ActiveLbeMap.MODE_OFF, inspectActiveLbeMap({ false }) { error("unexpected comparison") })
        assertEquals(ActiveLbeMap.MATCH, inspectActiveLbeMap({ true }) { 0 })
        assertEquals(ActiveLbeMap.DIFFERENT, inspectActiveLbeMap({ true }) { 1 })
        assertEquals(ActiveLbeMap.UNRECOGNIZED_RESULT, inspectActiveLbeMap({ true }) { -2 })
        assertEquals(ActiveLbeMap.UNKNOWN, inspectActiveLbeMap({ true }) { throw NoSuchMethodError() })
        assertEquals(ActiveLbeMap.UNKNOWN, inspectActiveLbeMap({ throw java.util.concurrent.TimeoutException() }) { 0 })
    }

    @Test
    fun `IPD accepts half-millimeter steps from 62 to 72`() {
        assertEquals(62.0, normalizeIpd(62), 0.0)
        assertEquals(62.5, normalizeIpd(62.5), 0.0)
        assertEquals(72.0, normalizeIpd(72L), 0.0)
    }

    @Test
    fun `IPD rejects off-grid and out-of-range values`() {
        for (value in listOf(61.9, 72.5, 63.1, Double.NaN, Double.POSITIVE_INFINITY, "62.5")) {
            try {
                normalizeIpd(value)
                throw AssertionError("Expected IPD $value to be rejected")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
        }
    }

    @Test
    fun `LBE map availability must stay active for the full observation window`() {
        var now = 0L
        val stable = awaitStableAvailability(
            isAvailable = { now >= 600L },
            nowElapsed = { now },
            sleep = { now += it },
            stableMillis = 800L,
            timeoutMillis = 2_000L,
            pollMillis = 100L,
        )

        assertTrue(stable)
        assertEquals(1_400L, now)
    }

    @Test
    fun `flapping LBE map availability times out`() {
        var now = 0L
        val stable = awaitStableAvailability(
            isAvailable = { (now / 200L) % 2L == 0L },
            nowElapsed = { now },
            sleep = { now += it },
            stableMillis = 800L,
            timeoutMillis = 1_500L,
            pollMillis = 100L,
        )

        assertFalse(stable)
        assertEquals(1_500L, now)
    }

    @Test
    fun `a transient LBE read timeout resets stability and keeps polling`() {
        var now = 0L
        var reads = 0
        val stable = awaitStableAvailability(
            isAvailable = {
                reads++
                if (reads == 1) throw java.util.concurrent.TimeoutException()
                true
            },
            nowElapsed = { now },
            sleep = { now += it },
            stableMillis = 200L,
            timeoutMillis = 1_000L,
            pollMillis = 100L,
        )

        assertTrue(stable)
        assertEquals(300L, now)
        assertEquals(4, reads)
    }

    @Test
    fun `a permanent security failure stops LBE observation immediately`() {
        var reads = 0
        var now = 0L
        try {
            awaitStableAvailability(
                isAvailable = {
                    reads++
                    throw SecurityException("permission denied")
                },
                nowElapsed = { now },
                sleep = { now += it },
            )
            throw AssertionError("Expected the permanent read failure to escape")
        } catch (_: SecurityException) {
            assertEquals(1, reads)
        }
    }

    @Test
    fun `SDK linkage errors use the existing failed setting reason`() {
        val outcome = settingsFailureOutcome(NoSuchMethodError("missing SDK method"), "WRITE_FAILED")

        assertEquals("failed", outcome.getString("status"))
        assertEquals("WRITE_FAILED", outcome.getString("reason"))
    }

    @Test
    fun `startup app applies a package through the PICO launcher API`() {
        var requested: String? = null

        val result = applyPicoLauncher("com.example.app", { true }, { packageName ->
            requested = packageName
            0
        })

        assertEquals("com.example.app", requested)
        assertEquals("applied", result.getString("status"))
        assertEquals("com.example.app", result.getString("value"))
    }

    @Test
    fun `empty startup app restores the default PICO launcher`() {
        var requested: String? = "unexpected"

        val result = applyPicoLauncher(
            "",
            { error("The default launcher does not require an installed package") },
        ) { packageName ->
            requested = packageName
            0
        }

        assertNull(requested)
        assertEquals("applied", result.getString("status"))
        assertEquals("", result.getString("value"))
    }

    @Test
    fun `startup app reports launcher API failure`() {
        val result = applyPicoLauncher("com.example.app", { true }) { 1 }

        assertEquals("failed", result.getString("status"))
        assertEquals("WRITE_FAILED", result.getString("reason"))
    }

    @Test
    fun `missing startup app restores the default before waiting and invalid values do not write`() {
        val launcherCalls = mutableListOf<String?>()

        val missing = applyPicoLauncher("com.example.missing", { null }) { target ->
            launcherCalls += target
            0
        }
        val disabled = applyPicoLauncher("com.example.disabled", { false }) { target ->
            launcherCalls += target
            0
        }
        // The installed Android framework package is outside the home app package-name format.
        val malformed = applyPicoLauncher("android", { true }) { target ->
            launcherCalls += target
            0
        }

        assertEquals("waiting", missing.getString("status"))
        assertEquals("APP_NOT_INSTALLED", missing.getString("reason"))
        assertEquals("com.example.missing", missing.getString("value"))
        assertEquals("failed", disabled.getString("status"))
        assertEquals("APP_DISABLED", disabled.getString("reason"))
        assertEquals("com.example.disabled", disabled.getString("value"))
        assertEquals("failed", malformed.getString("status"))
        assertEquals("INVALID_VALUE", malformed.getString("reason"))
        assertEquals(listOf<String?>(null), launcherCalls)
    }

    @Test
    fun `a failed default home reset is retryable instead of reporting waiting`() {
        val rejected = applyPicoLauncher("com.example.missing", { null }) { 1 }
        assertEquals("failed", rejected.getString("status"))
        assertEquals("WRITE_FAILED", rejected.getString("reason"))
    }

    @Test
    fun `Bluetooth apply verifies a transition that finishes after the write wait`() {
        var now = 0L
        var writes = 0
        val sdk = IToBServiceProxy::class.java
        val service = Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, method, _ ->
            check(method.name == "pbsSwitchSystemFunction")
            writes++
            null
        } as IToBServiceProxy
        val settings = PicoDeviceSettings(ContextWrapper(null), service, pollBluetooth = { target ->
            pollBluetoothState(target, nowElapsed = { now }, sleep = { now += it }) {
                when {
                    writes == 0 -> false
                    now < 2_000L -> null
                    else -> true
                }
            }
        })

        val result = settings.apply(JSONObject().put("bluetooth", true), overwrite = false).getJSONObject("bluetooth")
        assertEquals("applied", result.getString("status"))
        assertTrue(result.getBoolean("value"))
        assertEquals(1, writes)
        assertEquals(2_000L, now)
    }

    @Test
    fun `delay write order handles changes across the current screen-off boundary`() {
        data class Case(val requestedSleep: Int, val currentSleep: Int, val currentScreenOff: Int, val screenFirst: Boolean)
        val cases = listOf(
            Case(600, 300, 300, false),
            Case(600, 600, 300, false),
            Case(300, 600, 60, false),
            Case(300, 600, 300, false),
            Case(300, 600, 600, true),
            Case(300, -1, -1, true),
            Case(300, -1, 300, false),
            Case(-1, 600, 300, false),
        )
        for (case in cases) {
            assertEquals(case.toString(), case.screenFirst,
                shouldWriteScreenOffFirst(case.requestedSleep, case.currentSleep, case.currentScreenOff))
        }
    }

    @Test
    fun `Bluetooth transition near the deadline does not start another wait`() {
        var now = 0L
        var lastRead = 0L
        val actual = pollBluetoothState(target = true, nowElapsed = { now }, sleep = { now += it }) {
            lastRead = now
            if (now < 1_900L) false else null
        }

        assertNull(actual)
        assertEquals(1_900L, lastRead)
        assertEquals(2_000L, now)
    }

    @Test
    fun `Bluetooth polling stops when the requested state is available`() {
        var now = 0L
        val actual = pollBluetoothState(target = false, nowElapsed = { now }, sleep = { now += it }) {
            when {
                now < 100L -> true
                now < 300L -> null
                else -> false
            }
        }

        assertEquals(false, actual)
        assertEquals(300L, now)
    }

    @Test
    fun `Bluetooth polling retains a stable mismatch and caps the final sleep`() {
        var now = 0L
        val actual = pollBluetoothState(target = true, nowElapsed = { now }, sleep = { now += it }) {
            now += 37L
            false
        }

        assertEquals(false, actual)
        assertEquals(2_000L, now)
    }
}
