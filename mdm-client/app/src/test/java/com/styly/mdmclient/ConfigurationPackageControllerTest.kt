package com.styly.mdmclient

import android.content.ContextWrapper
import android.os.DeadObjectException
import com.pvr.tobservice.interfaces.IToBServiceProxy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy

class ConfigurationPackageControllerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `a missing home app waits and installation applies only the launcher`() {
        val packages = PackageHarness()
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("startupApp", HOME_APP) }
        packages.receiveAndRunWorkers(policy)

        val waiting = checkNotNull(packages.attempt())
        assertEquals("waiting", waiting.results.getJSONObject("startupApp").getString("status"))
        assertFalse(waiting.needsRetry)
        assertEquals(ConfigurationApplyStatus.WAITING_FOR_HOME_APP, packages.controller.screenSnapshot()?.applyStatus)
        assertEquals(HOME_APP, packages.controller.screenSnapshot()?.waitingHomeAppPackage)
        assertTrue(packages.appliedNotices.isEmpty())
        assertEquals("", packages.scalarWrites.currentValues["startupApp"])

        packages.receiveAndRunWorkers(JSONObject(policy.toString()).put("retry_id", RETRY_ID))
        val callsWhileWaiting = packages.scalarWrites.count
        packages.controller.onHomePackageChanged("com.example.unrelated")
        packages.worker.runAll()
        assertEquals(emptySet<String>(), packages.attempt()?.retryIds)
        assertEquals(callsWhileWaiting, packages.scalarWrites.count)

        packages.installedHomeApps += HOME_APP
        packages.controller.onHomePackageChanged(HOME_APP)
        packages.controller.onHomePackageChanged(HOME_APP)
        packages.worker.runAll()

        val accepted = checkNotNull(packages.attempt())
        assertEquals("applied", accepted.results.getJSONObject("startupApp").getString("status"))
        assertEquals(60, accepted.results.getJSONObject("brightness").getInt("value"))
        assertEquals(HOME_APP, packages.scalarWrites.currentValues["startupApp"])
        assertEquals(callsWhileWaiting + 1, packages.scalarWrites.count)
        assertEquals(setOf("startupApp"), packages.scalarWrites.calls.last())
        assertEquals(ConfigurationApplyStatus.APPLIED, packages.controller.screenSnapshot()?.applyStatus)
        assertNull(packages.controller.screenSnapshot()?.waitingHomeAppPackage)
        assertTrue(packages.appliedNotices.single().isCurrent())
    }

    @Test
    fun `removing an accepted home app restores the default and waits for reinstall`() {
        val packages = PackageHarness()
        packages.installedHomeApps += HOME_APP
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("startupApp", HOME_APP) }
        packages.receiveAndRunWorkers(policy)
        assertEquals(HOME_APP, packages.scalarWrites.currentValues["startupApp"])

        packages.installedHomeApps -= HOME_APP
        packages.controller.onHomePackageChanged("com.example.unrelated")
        packages.worker.runAll()
        assertEquals(HOME_APP, packages.scalarWrites.currentValues["startupApp"])

        packages.controller.onHomePackageChanged(HOME_APP)
        packages.worker.runAll()
        assertEquals("", packages.scalarWrites.currentValues["startupApp"])
        assertEquals(HOME_APP, packages.attempt()?.waitingHomeAppPackage)
        assertEquals(60, packages.attempt()?.results?.getJSONObject("brightness")?.getInt("value"))
        assertEquals(setOf("startupApp"), packages.scalarWrites.calls.last())

        packages.installedHomeApps += HOME_APP
        packages.controller.onHomePackageChanged(HOME_APP)
        packages.worker.runAll()
        assertEquals(HOME_APP, packages.scalarWrites.currentValues["startupApp"])
        assertNull(packages.attempt()?.waitingHomeAppPackage)
    }

    @Test
    fun `disabling an accepted home app is reported and re-enable waits for Retry`() {
        val packages = PackageHarness()
        packages.installedHomeApps += HOME_APP
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("startupApp", HOME_APP) }
        packages.receiveAndRunWorkers(policy)

        packages.disabledHomeApps += HOME_APP
        packages.controller.onHomePackageChanged(HOME_APP)
        packages.worker.runAll()
        assertEquals("failed", packages.attempt()?.results?.getJSONObject("startupApp")?.getString("status"))
        assertEquals("APP_DISABLED", packages.attempt()?.results?.getJSONObject("startupApp")?.getString("reason"))

        packages.disabledHomeApps -= HOME_APP
        packages.controller.onHomePackageChanged(HOME_APP)
        packages.worker.runAll()
        assertEquals("failed", packages.attempt()?.results?.getJSONObject("startupApp")?.getString("status"))

        packages.receiveAndRunWorkers(JSONObject(policy.toString()).put("retry_id", RETRY_ID))
        assertEquals("applied", packages.attempt()?.results?.getJSONObject("startupApp")?.getString("status"))
    }

    @Test
    fun `uninstalling a disabled home app restores the PICO default`() {
        val packages = PackageHarness()
        packages.installedHomeApps += HOME_APP
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("startupApp", HOME_APP) }
        packages.receiveAndRunWorkers(policy)

        packages.disabledHomeApps += HOME_APP
        packages.controller.onHomePackageChanged(HOME_APP)
        packages.worker.runAll()
        assertEquals("APP_DISABLED", packages.attempt()?.results?.getJSONObject("startupApp")?.getString("reason"))

        packages.installedHomeApps -= HOME_APP
        packages.disabledHomeApps -= HOME_APP
        packages.controller.onHomePackageChanged(HOME_APP)
        packages.worker.runAll()

        assertEquals("", packages.scalarWrites.currentValues["startupApp"])
        assertEquals("waiting", packages.attempt()?.results?.getJSONObject("startupApp")?.getString("status"))
        assertEquals("APP_NOT_INSTALLED", packages.attempt()?.results?.getJSONObject("startupApp")?.getString("reason"))
    }

    @Test
    fun `a disabled home app is reconciled after process restart`() {
        val packages = PackageHarness()
        packages.installedHomeApps += HOME_APP
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("startupApp", HOME_APP) }
        packages.receiveAndRunWorkers(policy)
        packages.disabledHomeApps += HOME_APP

        val restarted = packages.restart(bootCount = 133)
        restarted.wifi.worker.runAll()
        restarted.worker.runAll()
        assertEquals("failed", restarted.attempt()?.results?.getJSONObject("startupApp")?.getString("status"))
        assertEquals("APP_DISABLED", restarted.attempt()?.results?.getJSONObject("startupApp")?.getString("reason"))
    }

    @Test
    fun `same boot process restart catches a removal that did not reach the receiver`() {
        val packages = PackageHarness()
        packages.installedHomeApps += HOME_APP
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("startupApp", HOME_APP) }
        packages.receiveAndRunWorkers(policy)
        packages.installedHomeApps -= HOME_APP

        val restarted = packages.restart(bootCount = 133)
        restarted.wifi.worker.runAll()
        restarted.worker.runAll()
        assertEquals(listOf(setOf("startupApp")), restarted.scalarWrites.calls)
        assertEquals("", restarted.scalarWrites.currentValues["startupApp"])
        assertEquals(HOME_APP, restarted.attempt()?.waitingHomeAppPackage)
    }

    @Test
    fun `a waiting home app survives reboot and is checked after a same boot process restart`() {
        val previous = PackageHarness()
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("startupApp", HOME_APP) }
        previous.receiveAndRunWorkers(policy)

        val rebooted = previous.restart(bootCount = 134)
        rebooted.wifi.worker.runAll()
        rebooted.worker.runAll()
        assertEquals("waiting", rebooted.attempt()?.results?.getJSONObject("startupApp")?.getString("status"))
        assertEquals(134, rebooted.attempt()?.bootCount)
        assertEquals(ConfigurationApplyStatus.WAITING_FOR_HOME_APP, rebooted.controller.screenSnapshot()?.applyStatus)
        assertEquals(HOME_APP, rebooted.controller.screenSnapshot()?.waitingHomeAppPackage)
        assertTrue(rebooted.scalarWrites.overwriteModes.first())
        assertTrue(rebooted.appliedNotices.isEmpty())

        // Installation while the client process was stopped produced no callback for the client.
        rebooted.installedHomeApps += HOME_APP
        val restarted = rebooted.restart(bootCount = 134)
        restarted.wifi.worker.runAll()
        restarted.worker.runAll()
        assertEquals(listOf(setOf("startupApp")), restarted.scalarWrites.calls)
        assertEquals("applied", restarted.attempt()?.results?.getJSONObject("startupApp")?.getString("status"))
        assertEquals(60, restarted.attempt()?.results?.getJSONObject("brightness")?.getInt("value"))
    }

    @Test
    fun `headset Settings keeps the missing home app detail alongside another failure`() {
        val packages = PackageHarness(failedScalars = setOf("brightness"))
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("startupApp", HOME_APP) }
        packages.receiveAndRunWorkers(policy)

        val state = checkNotNull(packages.controller.screenSnapshot())
        assertEquals(ConfigurationApplyStatus.INCOMPLETE, state.applyStatus)
        assertEquals(HOME_APP, state.waitingHomeAppPackage)
    }

    @Test
    fun `temporary boundary needs the verified package map and never uses the scalar writer`() {
        val missingMap = scalarPackagePayload()
        val lbeOff = mapPackagePayload().apply { getJSONObject("settings").put("lbeMode", false) }
        val unverified = mapPackagePayload()
        for (policy in listOf(missingMap, lbeOff, unverified)) {
            val packages = PackageHarness()
            packages.importChangesActiveMap = false
            policy.getJSONObject("settings").put("temporaryPlayBoundary", false)
            packages.receiveAndRunWorkers(policy)

            val results = checkNotNull(packages.attempt()).results
            assertEquals("BOUNDARY_MAP_REQUIRED", results.getJSONObject("temporaryPlayBoundary").getString("reason"))
            assertEquals("applied", results.getJSONObject("brightness").getString("status"))
            assertFalse("temporaryPlayBoundary" in packages.scalarWrites.currentValues)
        }
    }

    @Test
    fun `boundary restart checkpoint includes Wi-Fi and the new boot checks the same map without importing again`() {
        val packages = PackageHarness()
        val key = "temporaryPlayBoundary"
        val policy = mapPackagePayload()
        policy.getJSONObject("settings").put(key, true)
            .put("wifi", settings(listOf(network("office")), prioritizeNetworks = false))
        val path = File("/tmp/${mapDescriptor().getString("sha256")}.zip").absolutePath
        packages.activeMapPath = path
        packages.scalarWrites.currentValues["lbeMode"] = true
        var calls = 0
        packages.onBoundary = { target, verifiedPath, pending ->
            assertEquals(path, verifiedPath)
            assertTrue(target)
            assertTrue(pending())
            val checkpoint = checkNotNull(packages.attempt()).results
            assertEquals("MAP_ACTIVE_VERIFIED", checkpoint.getJSONObject("lbeMap").getString("reason"))
            assertEquals("applied", checkpoint.getJSONObject("wifi").getString("status"))
            assertEquals("BOUNDARY_RESTART_PENDING", checkpoint.getJSONObject(key).getString("reason"))
            calls++
            settingOutcome("waiting", target, "BOUNDARY_RESTART_PENDING")
        }
        packages.receive(policy)
        assertEquals(0, calls)
        repeat(2) { packages.wifi.worker.runAll(); packages.worker.runAll() }
        assertEquals(1, calls)
        assertEquals(0, packages.mapImportCount)
        assertEquals(ConfigurationApplyStatus.WAITING_FOR_RESTART, packages.controller.screenSnapshot()?.applyStatus)
        assertFalse(checkNotNull(packages.controller.screenSnapshot()).canReapply)
        assertTrue(packages.appliedNotices.isEmpty())

        val restarted = packages.restart(deferSdk = true)
        restarted.onBoundary = { target, verifiedPath, _ ->
            assertEquals(path, verifiedPath)
            settingOutcome("applied", target)
        }
        restarted.enableSdk()
        restarted.receiveAndRunWorkers(policy)
        repeat(2) { restarted.wifi.worker.runAll(); restarted.worker.runAll() }
        assertEquals(0, restarted.mapImportCount)
        assertEquals("applied", checkNotNull(restarted.attempt()).results.getJSONObject(key).getString("status"))
        assertEquals(ConfigurationApplyStatus.APPLIED, restarted.controller.screenSnapshot()?.applyStatus)
        assertFalse(key in restarted.scalarWrites.currentValues)
    }

    @Test
    fun `automatic map recovery needs confirmation for a first boundary change`() {
        val policy = mapPackagePayload().apply { getJSONObject("settings").put("temporaryPlayBoundary", true) }
        val version = ConfigurationVersion(PACKAGE_ID, REVISION)
        for (useHeadset in listOf(false, true)) {
            val device = BoundaryDevice()
            val boundary = TemporaryPlayBoundary(TemporaryPlayBoundaryFileStore(File(temporary.newFolder(), "ledger")) {}, device)
            val initial = PackageHarness(boundary = boundary)
            initial.mapDownloadFailure = RetryableMapDownloadException("expired credential")
            initial.receiveAndRunWorkers(policy)
            assertEquals("BOUNDARY_MAP_REQUIRED", initial.boundaryResult().optString("reason"))

            // Recover on a fresh credential, either on the same connection or after a headset restart.
            val recovered = if (useHeadset) initial.restart(deferSdk = true) else initial
            recovered.mapDownloadFailure = null
            recovered.enableSdk()
            recovered.receiveAndRunWorkers(JSONObject(policy.toString()).put("lbe_map_token", "new-credential"))
            assertEquals("applied", recovered.attempt()?.results?.getJSONObject("lbeMap")?.getString("status"))
            assertEquals("BOUNDARY_RETRY_REQUIRED", recovered.boundaryResult().optString("reason"))
            assertTrue(checkNotNull(recovered.controller.screenSnapshot()).reapplyMayRestart)
            assertEquals(0, device.writes)

            if (useHeadset) {
                recovered.controller.reapply(version) { assertTrue(it) }
                recovered.worker.runAll()
                assertEquals(0, device.writes)
                recovered.controller.reapply(version, confirmBoundaryWrite = true) { assertTrue(it) }
                recovered.worker.runAll()
            } else {
                val retry = JSONObject(policy.toString()).put("retry_id", RETRY_ID)
                recovered.receiveAndRunWorkers(retry)
                recovered.receiveAndRunWorkers(retry)
            }
            assertEquals("BOUNDARY_RESTART_PENDING", recovered.boundaryResult().optString("reason"))
            assertEquals(1, device.writes)
            // Older clients could save the pre-restart readback here after retrying another setting.
            recovered.encodedJournal = JSONArray(checkNotNull(recovered.encodedJournal)).apply {
                getJSONObject(0).getJSONObject("results").getJSONObject("temporaryPlayBoundary").put("value", false)
            }.toString()
            val sameBoot = recovered.restart(bootCount = checkNotNull(recovered.attempt()).bootCount)
            sameBoot.receiveAndRunWorkers(policy)
            assertEquals(ConfigurationApplyStatus.WAITING_FOR_RESTART, sameBoot.controller.screenSnapshot()?.applyStatus)
            assertTrue(sameBoot.boundaryResult().getBoolean("value"))
            assertEquals(1, device.writes)
        }
    }

    @Test
    fun `after a failed final map check only an explicit retry writes the same boundary revision`() {
        val policy = mapPackagePayload().apply { getJSONObject("settings").put("temporaryPlayBoundary", true) }
        val store = TemporaryPlayBoundaryFileStore(File(temporary.newFolder(), "ledger")) {}
        val device = BoundaryDevice()
        val packages = PackageHarness(boundary = TemporaryPlayBoundary(store, device))
        device.onMapCheck = {
            if (store.read()?.revisions?.values?.singleOrNull()?.setterBoot != null) {
                device.mapResult = ActiveLbeMap.UNKNOWN
            }
        }

        packages.receiveAndRunWorkers(policy)
        assertEquals("BOUNDARY_RETRY_REQUIRED", packages.boundaryResult().optString("reason"))
        assertFalse(checkNotNull(packages.attempt()).requiresBoundaryReceipt)
        assertTrue(checkNotNull(store.read()).revisions.isEmpty())
        assertEquals(0, device.writes)
        device.onMapCheck = {}
        device.mapResult = ActiveLbeMap.MATCH

        // A reconnect and an unrelated OS boot can deliver the saved revision without Retry.
        packages.receiveAndRunWorkers(policy)
        assertEquals(0, device.writes)
        val restarted = packages.restart()
        restarted.receiveAndRunWorkers(policy)
        assertEquals("BOUNDARY_RETRY_REQUIRED", restarted.boundaryResult().optString("reason"))
        assertTrue(checkNotNull(restarted.controller.screenSnapshot()).reapplyMayRestart)
        assertEquals(0, device.writes)

        val retry = JSONObject(policy.toString()).put("retry_id", RETRY_ID)
        restarted.receiveAndRunWorkers(retry)
        restarted.receiveAndRunWorkers(retry)
        assertEquals("BOUNDARY_RESTART_PENDING", restarted.boundaryResult().optString("reason"))
        assertEquals(1, device.writes)

        device.value = true
        val rebooted = restarted.restart()
        rebooted.receiveAndRunWorkers(policy)
        assertEquals("applied", rebooted.boundaryResult().optString("status"))
        assertEquals(1, device.writes)
    }

    @Test
    fun `recovery after an unsaved assignment checks an equal boundary but defers a change`() {
        val policy = mapPackagePayload().apply { getJSONObject("settings").put("temporaryPlayBoundary", true) }
        for (alreadyMatches in listOf(false, true)) {
            val device = BoundaryDevice().apply { value = alreadyMatches }
            val store = TemporaryPlayBoundaryFileStore(File(temporary.newFolder(), "ledger")) {}
            val packages = PackageHarness(boundary = TemporaryPlayBoundary(store, device))
            packages.policyWritesToFail = 1
            packages.receiveAndRunWorkers(policy)
            assertEquals("interrupted", packages.controller.resultSnapshot()?.getString("status"))
            packages.receiveAndRunWorkers(policy)
            assertEquals(if (alreadyMatches) "applied" else "failed", packages.boundaryResult().optString("status"))
            if (!alreadyMatches) assertEquals("BOUNDARY_RETRY_REQUIRED", packages.boundaryResult().optString("reason"))
            assertEquals(0, device.writes)
        }
    }

    @Test
    fun `a process death before the boundary setter recovers a legacy waiting checkpoint on the same boot`() {
        val policy = mapPackagePayload().apply { getJSONObject("settings").put("temporaryPlayBoundary", true) }
        for (receipt in listOf("reserved", "legacy", "missing")) {
            val ledger = File(temporary.newFolder(), "ledger")
            val device = BoundaryDevice()
            val packages = PackageHarness(boundary = TemporaryPlayBoundary(TemporaryPlayBoundaryFileStore(ledger) {}, device))
            device.onMapCheck = {
                if (packages.attempt()?.waitingForBoundaryRestart == true) throw SimulatedProcessDeath()
            }
            assertThrows(SimulatedProcessDeath::class.java) { packages.receiveAndRunWorkers(policy) }
            assertTrue(checkNotNull(packages.attempt()).waitingForBoundaryRestart)
            assertEquals(0, device.writes)
            packages.encodedJournal = JSONArray(packages.encodedJournal).also {
                it.getJSONObject(0).remove("boundary_receipt_required")
            }.toString()
            when (receipt) {
                "missing" -> assertTrue(ledger.delete())
                "legacy" -> {
                    val oldLedger = JSONObject(ledger.readText()).put("schema", 2)
                    val revisions = oldLedger.getJSONObject("revisions")
                    revisions.getJSONObject(revisions.keys().next()).remove("reserved_before_write")
                    ledger.writeText(oldLedger.toString())
                }
            }
            device.onMapCheck = {}
            val restored = packages.restart(bootCount = 133)
            restored.receiveAndRunWorkers(policy)
            val expectedReason = when (receipt) {
                "reserved" -> "BOUNDARY_RETRY_REQUIRED"
                "legacy" -> "WRITE_FAILED"
                else -> "STORAGE_ERROR"
            }
            assertEquals(expectedReason, restored.boundaryResult().optString("reason"))
            assertEquals(receipt == "reserved", restored.controller.screenSnapshot()?.reapplyMayRestart)
            assertEquals(0, device.writes)
            assertEquals(ConfigurationApplyStatus.INCOMPLETE, restored.controller.screenSnapshot()?.applyStatus)
            assertTrue(checkNotNull(restored.controller.screenSnapshot()).canReapply)
            assertTrue(restored.scalarWrites.calls.isEmpty())

            // Even another failed map acquisition must not erase the known claim.
            restored.cachedMapPath = null
            restored.mapDownloadFailure = java.io.IOException("HTTP 404")
            restored.receiveAndRunWorkers(JSONObject(policy.toString()).put("retry_id", RETRY_ID))
            assertEquals("BOUNDARY_MAP_REQUIRED", restored.boundaryResult().optString("reason"))
            restored.mapDownloadFailure = null
            val retry = JSONObject(policy.toString()).put("retry_id", REVISION_2)
            restored.receiveAndRunWorkers(retry)
            restored.receiveAndRunWorkers(retry)
            val retryReason = when (receipt) {
                "reserved" -> "BOUNDARY_RESTART_PENDING"
                "legacy" -> "BOUNDARY_READBACK_MISMATCH"
                else -> "STORAGE_ERROR"
            }
            assertEquals(retryReason, restored.boundaryResult().optString("reason"))
            assertEquals(if (receipt == "reserved") 1 else 0, device.writes)
        }
    }

    @Test
    fun `a reboot with only a reservation waits for confirmed headset reapply`() {
        val policy = mapPackagePayload().apply { getJSONObject("settings").put("temporaryPlayBoundary", true) }
        val store = TemporaryPlayBoundaryFileStore(File(temporary.newFolder(), "ledger")) {}
        val device = BoundaryDevice()
        val packages = PackageHarness(boundary = TemporaryPlayBoundary(store, device))
        device.onMapCheck = {
            if (packages.attempt()?.waitingForBoundaryRestart == true) throw SimulatedProcessDeath()
        }
        assertThrows(SimulatedProcessDeath::class.java) { packages.receiveAndRunWorkers(policy) }
        device.onMapCheck = {}

        val rebooted = packages.restart()
        rebooted.receiveAndRunWorkers(policy)
        assertEquals("BOUNDARY_RETRY_REQUIRED", rebooted.boundaryResult().optString("reason"))
        assertTrue(checkNotNull(rebooted.controller.screenSnapshot()).reapplyMayRestart)

        val version = ConfigurationVersion(PACKAGE_ID, REVISION)
        rebooted.controller.reapply(version) { assertTrue(it) }
        rebooted.worker.runAll()
        assertEquals(0, device.writes)
        rebooted.controller.reapply(version, confirmBoundaryWrite = true) { assertTrue(it) }
        rebooted.worker.runAll()
        assertEquals("BOUNDARY_RESTART_PENDING", rebooted.boundaryResult().optString("reason"))
        assertEquals(1, device.writes)
    }

    @Test
    fun `a headset reboot inside the setter verifies the result without an SDK return`() {
        val device = BoundaryDevice()
        val store = TemporaryPlayBoundaryFileStore(File(temporary.newFolder(), "ledger")) {}
        val packages = PackageHarness(boundary = TemporaryPlayBoundary(store, device))
        val policy = mapPackagePayload().apply { getJSONObject("settings").put("temporaryPlayBoundary", true) }
        device.onWrite = { throw SimulatedProcessDeath() }
        assertThrows(SimulatedProcessDeath::class.java) { packages.receiveAndRunWorkers(policy) }
        assertEquals(false, store.read()?.revisions?.values?.single()?.setterReturned)
        device.value = true
        val rebooted = packages.restart(deferSdk = true)
        rebooted.enableSdk()
        rebooted.receiveAndRunWorkers(policy)
        assertEquals("applied", rebooted.boundaryResult().optString("status"))
        assertEquals(1, device.writes)
    }

    private class SimulatedProcessDeath : Error()

    private class BoundaryDevice : TemporaryPlayBoundaryDevice {
        var value = false
        var writes = 0
        var mapResult = ActiveLbeMap.MATCH
        var onMapCheck: () -> Unit = {}
        var onWrite: () -> Unit = {}
        override fun activeMap(path: String): ActiveLbeMap {
            onMapCheck()
            return mapResult
        }
        override fun readBoundary(): Boolean = value
        override fun writeBoundary(target: Boolean) {
            writes++
            onWrite()
        }
    }

    private fun PackageHarness.boundaryResult() = checkNotNull(attempt()).results.getJSONObject("temporaryPlayBoundary")

    @Test
    fun `a requested map imports before LBE mode and blocks a new enable on download failure`() {
        val packages = PackageHarness()
        packages.mapDownloadFailure = java.io.IOException("invalid digest")
        val policy = mapPackagePayload()

        packages.receiveAndRunWorkers(policy)

        val results = checkNotNull(packages.attempt()).results
        assertEquals("failed", results.getJSONObject("lbeMap").getString("status"))
        assertEquals("MAP_DOWNLOAD_FAILED", results.getJSONObject("lbeMap").getString("reason"))
        assertEquals("failed", results.getJSONObject("lbeMode").getString("status"))
        assertEquals("MAP_REQUIRED", results.getJSONObject("lbeMode").getString("reason"))
        assertEquals(0, packages.mapImportCount)
        assertEquals(false, packages.scalarWrites.currentValues["lbeMode"] ?: false)
    }

    @Test
    fun `invalid map credentials block same-token retry and allow a renewed token`() {
        val policy = mapPackagePayload()
        val permanent = PackageHarness()
        permanent.mapDownloadFailure = java.io.IOException("HTTP 404")
        permanent.receiveAndRunWorkers(policy)
        permanent.mapDownloadFailure = null
        permanent.receiveAndRunWorkers(policy)
        assertEquals(1, permanent.mapDownloadCount)
        permanent.receiveAndRunWorkers(JSONObject(policy.toString()).put("retry_id", RETRY_ID))
        assertEquals(1, permanent.mapImportCount)

        val failedScalars = mutableSetOf("brightness")
        val transient = PackageHarness(failedScalars = failedScalars)
        val credentialedPolicy = mapPackagePayload()
        transient.mapDownloadFailure = RetryableMapDownloadException("HTTP 401", awaitsFreshCredential = true)
        transient.receiveAndRunWorkers(credentialedPolicy)
        assertTrue(checkNotNull(transient.attempt()).retryMapOnDelivery)
        val failedCredential = checkNotNull(transient.attempt()).retryMapCredentialHash
        assertNotNull(failedCredential)
        assertEquals("failed", transient.attempt()?.results?.getJSONObject("brightness")?.getString("status"))
        assertFalse(checkNotNull(transient.controller.resultSnapshot()).has("retry_map_on_delivery"))
        transient.receiveAndRunWorkers(credentialedPolicy)
        assertEquals(1, transient.mapDownloadCount)
        assertEquals(failedCredential, transient.attempt()?.retryMapCredentialHash)

        // A Retry for another setting still runs; the rejected credential is omitted from map acquisition.
        failedScalars.clear()
        transient.receiveAndRunWorkers(JSONObject(credentialedPolicy.toString()).put("retry_id", RETRY_ID))
        assertEquals(1, transient.mapDownloadCount)
        assertEquals("applied", transient.attempt()?.results?.getJSONObject("brightness")?.getString("status"))
        assertEquals(failedCredential, transient.attempt()?.retryMapCredentialHash)

        // A process restart applies the cached policy without its token and keeps the rejection marker.
        val restarted = transient.restart(deferSdk = true)
        restarted.enableSdk()
        assertEquals(1, restarted.mapDownloadCount)
        assertEquals(failedCredential, restarted.attempt()?.retryMapCredentialHash)
        restarted.receiveAndRunWorkers(credentialedPolicy)
        assertEquals(1, restarted.mapDownloadCount)
        assertEquals(failedCredential, restarted.attempt()?.retryMapCredentialHash)

        transient.mapDownloadFailure = null
        restarted.mapDownloadFailure = null
        restarted.receiveAndRunWorkers(credentialedPolicy.put("lbe_map_token", "renewed-credential"))
        assertEquals(1, restarted.mapImportCount)
        assertEquals(2, restarted.mapDownloadCount)
        assertFalse(checkNotNull(restarted.attempt()).retryMapOnDelivery)
        assertNull(restarted.attempt()?.retryMapCredentialHash)
    }

    @Test
    fun `renewed credential arriving during download resumes once and leaves completed map alone`() {
        val mapWorker = QueueExecutor()
        val packages = PackageHarness(deferredMapWorker = mapWorker)
        val tokens = mutableListOf<String?>()
        packages.onMapDownload = { transfer ->
            tokens += transfer?.token
            if (transfer?.token == "test-token") throw RetryableMapDownloadException("Expired credential")
        }
        packages.receiveAndRunWorkers(mapPackagePayload())
        packages.receiveAndRunWorkers(mapPackagePayload().put("lbe_map_token", "renewed"))
        // The old transfer fails after the renewal has reached the controller.
        mapWorker.runAll()
        packages.worker.runAll()
        mapWorker.runAll()
        packages.worker.runAll()
        assertEquals(listOf("test-token", "renewed"), tokens)
        assertEquals("MAP_ACTIVE_VERIFIED", packages.attempt()?.results?.getJSONObject("lbeMap")?.getString("reason"))
        packages.receiveAndRunWorkers(mapPackagePayload().put("lbe_map_token", "renewed-again"))
        mapWorker.runAll()
        packages.worker.runAll()
        assertEquals(2, packages.mapDownloadCount)
        assertEquals(1, packages.mapImportCount)
    }

    @Test
    fun `same credential redelivery queued during an authentication failure does not restart the download`() {
        val mapWorker = QueueExecutor()
        val packages = PackageHarness(deferredMapWorker = mapWorker)
        packages.mapDownloadFailure = RetryableMapDownloadException("HTTP 401", awaitsFreshCredential = true)
        val policy = mapPackagePayload()

        packages.receiveAndRunWorkers(policy)
        assertEquals(0, packages.mapDownloadCount)
        packages.receiveAndRunWorkers(JSONObject(policy.toString()))

        // The same-token delivery was queued while the original map call was unresolved.
        mapWorker.runAll()
        packages.worker.runAll()
        mapWorker.runAll()
        packages.worker.runAll()

        assertEquals(1, packages.mapDownloadCount)
        assertTrue(checkNotNull(packages.attempt()).retryMapOnDelivery)
        assertNotNull(packages.attempt()?.retryMapCredentialHash)
    }

    @Test
    fun `renewed map credential retries after scalar recovery without repeating accepted IPD`() {
        val packages = PackageHarness()
        val policy = mapPackagePayload().apply {
            getJSONObject("settings").put("ipd", 63.5).put("startupApp", "")
        }
        packages.mapDownloadFailure = RetryableMapDownloadException("HTTP 401", awaitsFreshCredential = true)
        packages.scalarDisconnectAfterKey = "startupApp"

        packages.receiveAndRunWorkers(policy)

        val interrupted = checkNotNull(packages.attempt())
        assertEquals("interrupted", interrupted.status)
        assertEquals("ACCEPTED_UNVERIFIED", interrupted.results.getJSONObject("ipd").getString("reason"))
        assertEquals(1, packages.scalarWrites.writeCount("ipd"))
        assertEquals(1, packages.mapDownloadCount)

        packages.mapDownloadFailure = null
        packages.receiveAndRunWorkers(JSONObject(policy.toString()).put("lbe_map_token", "renewed-credential"))
        packages.onMapDownload = {
            packages.controller.onSdkReady(false)
            throw StaleConfigurationException()
        }
        packages.enableSdk()
        assertEquals("interrupted", packages.attempt()?.status)
        assertEquals(2, packages.mapDownloadCount)

        packages.onMapDownload = null
        packages.enableSdk()

        val resumed = checkNotNull(packages.attempt())
        assertEquals("complete", resumed.status)
        assertEquals("MAP_ACTIVE_VERIFIED", resumed.results.getJSONObject("lbeMap").getString("reason"))
        assertEquals("ACCEPTED_UNVERIFIED", resumed.results.getJSONObject("ipd").getString("reason"))
        assertEquals(3, packages.mapDownloadCount)
        assertEquals(1, packages.mapImportCount)
        assertEquals(1, packages.scalarWrites.writeCount("ipd"))
        assertEquals(1, packages.scalarWrites.writeCount("brightness"))
    }

    @Test
    fun `authentication rejection survives SDK change and suppresses the same renewed token`() {
        val packages = PackageHarness()
        val tokens = mutableListOf<String?>()
        packages.onMapDownload = { transfer ->
            tokens += transfer?.token
            when (transfer?.token) {
                "test-token" -> throw RetryableMapDownloadException("HTTP 401", awaitsFreshCredential = true)
                "renewed-credential" -> {
                    packages.controller.onSdkReady(false)
                    throw RetryableMapDownloadException("HTTP 401", awaitsFreshCredential = true)
                }
            }
        }

        val policy = mapPackagePayload()
        packages.receiveAndRunWorkers(policy)
        val firstRejectedHash = checkNotNull(packages.attempt()).retryMapCredentialHash
        assertNotNull(firstRejectedHash)

        val renewedPolicy = JSONObject(policy.toString()).put("lbe_map_token", "renewed-credential")
        packages.receiveAndRunWorkers(renewedPolicy)
        val interrupted = checkNotNull(packages.attempt())
        val renewedRejectedHash = interrupted.retryMapCredentialHash
        assertEquals("interrupted", interrupted.status)
        assertTrue(interrupted.retryMapOnDelivery)
        assertNotNull(renewedRejectedHash)
        assertNotEquals(firstRejectedHash, renewedRejectedHash)

        packages.enableSdk()
        assertEquals(2, packages.mapDownloadCount)
        packages.receiveAndRunWorkers(renewedPolicy)
        assertEquals(2, packages.mapDownloadCount)

        packages.receiveAndRunWorkers(JSONObject(policy.toString()).put("lbe_map_token", "fresh-credential"))

        assertEquals(listOf("test-token", "renewed-credential", "fresh-credential"), tokens)
        assertEquals(3, packages.mapDownloadCount)
        assertEquals("MAP_ACTIVE_VERIFIED", packages.attempt()?.results?.getJSONObject("lbeMap")?.getString("reason"))
    }

    @Test
    fun `map import timeout is reported separately and does not repeat on reconnect`() {
        val packages = PackageHarness()
        packages.mapImportResult = LbeMapImportResult.CALLBACK_TIMEOUT
        val policy = mapPackagePayload()
        packages.receiveAndRunWorkers(policy)
        assertEquals("CALLBACK_TIMEOUT", packages.attempt()?.results?.getJSONObject("lbeMap")?.getString("reason"))
        packages.receiveAndRunWorkers(policy)
        assertEquals(1, packages.mapImportCount)
    }

    @Test
    fun `disconnecting the delivering socket does not cancel an accepted map`() {
        val packages = PackageHarness()
        var socketCurrent = true
        packages.onMapDownload = { socketCurrent = false }
        packages.controller.receive(mapPackagePayload(), isCurrent = { socketCurrent })
        packages.worker.runAll()
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(1, packages.mapImportCount)
    }

    @Test
    fun `managed LBE On without a valid ZIP fails without enabling the mode`() {
        val packages = PackageHarness()
        val policy = scalarPackagePayload().apply {
            getJSONObject("settings").put("securityZone", true).put("lbeMode", true)
        }

        packages.receiveAndRunWorkers(policy)

        val results = checkNotNull(packages.attempt()).results
        assertEquals("MAP_REQUIRED", results.getJSONObject("lbeMap").getString("reason"))
        assertEquals("MAP_REQUIRED", results.getJSONObject("lbeMode").getString("reason"))
        assertEquals(0, packages.mapImportCount)
        assertEquals(false, packages.scalarWrites.currentValues["lbeMode"] ?: false)
    }

    @Test
    fun `managed LBE map enables safety zone once before import and verifies it after import`() {
        val packages = PackageHarness()
        packages.receiveAndRunWorkers(mapPackagePayload())

        val results = checkNotNull(packages.attempt()).results
        assertEquals("applied", results.getJSONObject("securityZone").getString("status"))
        assertEquals(true, results.getJSONObject("securityZone").getBoolean("value"))
        assertEquals("applied", results.getJSONObject("lbeMap").getString("status"))
        assertEquals(1, packages.mapDownloadCount)
        assertEquals(1, packages.safetyEnableCount)
        assertEquals(1, packages.safetyWriteCount)
        assertEquals(1, packages.safetyReadCount)
        assertTrue(packages.lbeEvents.indexOf("acquire-map") < packages.lbeEvents.indexOf("enable-safety"))
        assertTrue(packages.lbeEvents.indexOf("enable-safety") < packages.lbeEvents.indexOf("active-map"))
        assertTrue(packages.lbeEvents.indexOf("import-map") < packages.lbeEvents.indexOf("read-safety"))
        assertFalse(packages.scalarWrites.calls.any { "securityZone" in it })
    }

    @Test
    fun `safety zone readback after import gates LBE while unrelated settings still apply`() {
        val packages = PackageHarness()
        packages.turnSafetyZoneOffOnImport = true
        packages.receiveAndRunWorkers(mapPackagePayload())

        val results = checkNotNull(packages.attempt()).results
        assertEquals(1, packages.mapImportCount)
        assertEquals(1, packages.safetyReadCount)
        assertEquals("failed", results.getJSONObject("securityZone").getString("status"))
        assertEquals("READBACK_MISMATCH", results.getJSONObject("securityZone").getString("reason"))
        assertEquals("LBE_SAFETY_ZONE_REQUIRED", results.getJSONObject("lbeMap").getString("reason"))
        assertEquals("LBE_SAFETY_ZONE_REQUIRED", results.getJSONObject("lbeMode").getString("reason"))
        assertTrue(packages.lbeEvents.indexOf("import-map") < packages.lbeEvents.indexOf("read-safety"))
        assertFalse("lbeMode" in packages.scalarWrites.currentValues)
        assertEquals("applied", results.getJSONObject("brightness").getString("status"))
    }

    @Test
    fun `failed safety zone setup blocks map work and preserves unrelated settings`() {
        val packages = PackageHarness()
        packages.safetySetup = { settingOutcome("failed", false, "WRITE_FAILED") }
        packages.receiveAndRunWorkers(mapPackagePayload())

        val results = checkNotNull(packages.attempt()).results
        assertEquals(1, packages.safetyEnableCount)
        assertEquals(0, packages.mapImportCount)
        assertEquals(-1, packages.lbeEvents.indexOf("active-map"))
        assertEquals("LBE_SAFETY_ZONE_REQUIRED", results.getJSONObject("lbeMap").getString("reason"))
        assertEquals("LBE_SAFETY_ZONE_REQUIRED", results.getJSONObject("lbeMode").getString("reason"))
        assertEquals("WRITE_FAILED", results.getJSONObject("securityZone").getString("reason"))
        assertEquals("applied", results.getJSONObject("brightness").getString("status"))
        assertFalse("lbeMode" in packages.scalarWrites.currentValues)
    }

    @Test
    fun `safety zone Binder death before its disconnect notification waits for a fresh SDK`() {
        for (afterImport in listOf(false, true)) {
            val packages = PackageHarness()
            val sdk = IToBServiceProxy::class.java
            val deadService = Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, _, _ ->
                throw DeadObjectException()
            } as IToBServiceProxy
            // A synchronous write can reach the service before the binder signals failure.
            val settings = PicoDeviceSettings(ContextWrapper(null), deadService, readSwitchStatus = { 0 })
            if (afterImport) packages.safetyReadFailure = DeadObjectException()
            else packages.safetySetup = settings::enableSafetyZoneForLbe

            packages.receiveAndRunWorkers(mapPackagePayload())
            assertEquals("interrupted", packages.attempt()?.status)
            assertEquals(if (afterImport) 1 else 0, packages.mapImportCount)
            assertEquals(0, packages.scalarWrites.writeCount("brightness"))

            packages.safetySetup = null
            packages.safetyReadFailure = null
            packages.safetyZoneEnabled = true
            packages.enableSdk()
            val results = checkNotNull(packages.attempt()).results
            assertEquals("MAP_ACTIVE_VERIFIED", results.getJSONObject("lbeMap").getString("reason"))
            assertEquals("applied", results.getJSONObject("brightness").getString("status"))
            assertEquals(if (afterImport) 1 else 0, packages.safetyWriteCount)
        }
    }

    @Test
    fun `legacy LBE On without explicit safety zone is rejected without writing safety Off`() {
        for (requestedSafetyZone in listOf<Boolean?>(null, false)) {
            val packages = PackageHarness()
            val policy = mapPackagePayload()
            val settings = policy.getJSONObject("settings")
            if (requestedSafetyZone == null) settings.remove("securityZone")
            else settings.put("securityZone", requestedSafetyZone)

            packages.receiveAndRunWorkers(policy)

            val results = checkNotNull(packages.attempt()).results
            assertEquals(0, packages.safetyEnableCount)
            assertEquals(0, packages.mapImportCount)
            assertEquals("LBE_SAFETY_ZONE_REQUIRED", results.getJSONObject("lbeMap").getString("reason"))
            assertEquals("LBE_SAFETY_ZONE_REQUIRED", results.getJSONObject("lbeMode").getString("reason"))
            assertEquals("applied", results.getJSONObject("brightness").getString("status"))
            assertFalse(packages.scalarWrites.calls.any { "securityZone" in it })
            assertFalse("lbeMode" in packages.scalarWrites.currentValues)
        }
    }

    @Test
    fun `invalid unused map data does not fail an LBE Off policy`() {
        val packages = PackageHarness()
        val policy = scalarPackagePayload().apply {
            getJSONObject("settings").put("lbeMode", false).put("lbeMap", JSONObject().put("invalid", true))
        }

        packages.receiveAndRunWorkers(policy)

        val results = checkNotNull(packages.attempt()).results
        assertEquals("applied", results.getJSONObject("lbeMode").getString("status"))
        assertFalse(results.has("lbeMap"))
        assertEquals(false, packages.scalarWrites.currentValues["lbeMode"])
    }

    @Test
    fun `successful map imports are retained across reboot and unrelated revisions but explicit Retry restores them`() {
        val packages = PackageHarness(failedScalars = setOf("brightness"))
        val policy = mapPackagePayload().apply { getJSONObject("settings").put("brightness", 60) }
        packages.receiveAndRunWorkers(policy)
        assertEquals(1, packages.mapImportCount)
        assertEquals("MAP_ACTIVE_VERIFIED", packages.attempt()?.results?.getJSONObject("lbeMap")?.getString("reason"))

        val rebooted = packages.restart(bootCount = 134)
        rebooted.wifi.worker.runAll()
        rebooted.worker.runAll()
        assertEquals(1, rebooted.mapImportCount)

        val unrelatedRevision = JSONObject(policy.toString()).put("revision", REVISION_2)
        unrelatedRevision.getJSONObject("settings").put("brightness", 61)
        rebooted.receiveAndRunWorkers(unrelatedRevision)
        assertEquals(1, rebooted.mapImportCount)
        assertEquals(rebooted.cachedMapPath, rebooted.mapQueries.last())

        rebooted.receiveAndRunWorkers(JSONObject(unrelatedRevision.toString()).put("retry_id", RETRY_ID))
        assertEquals(2, rebooted.mapImportCount)
    }

    @Test
    fun `the same package redeploys A after PICO switches externally to B`() {
        val packages = PackageHarness()
        packages.receiveAndRunWorkers(mapPackagePayload())
        assertEquals(1, packages.mapImportCount)
        val cachedA = checkNotNull(packages.activeMapPath)
        packages.activeMapPath = "/tmp/external-venue-B.zip"
        packages.mapQueries.clear()

        val newerRevision = mapPackagePayload().put("revision", REVISION_2)
        packages.receiveAndRunWorkers(newerRevision)

        assertEquals(listOf(cachedA, cachedA), packages.mapQueries)
        assertEquals(2, packages.mapImportCount)
        assertEquals(cachedA, packages.activeMapPath)
        assertEquals("MAP_ACTIVE_VERIFIED", packages.attempt()?.results?.getJSONObject("lbeMap")?.getString("reason"))
    }

    @Test
    fun `a comparison timeout reimports the verified cache but cannot confirm the pair`() {
        val packages = PackageHarness()
        packages.receiveAndRunWorkers(mapPackagePayload())
        val cachedA = checkNotNull(packages.cachedMapPath)
        packages.mapQueries.clear()
        packages.onMapQuery = { throw java.util.concurrent.TimeoutException("no PICO callback") }
        packages.receiveAndRunWorkers(mapPackagePayload().put("revision", REVISION_2))
        assertEquals(listOf(cachedA, cachedA), packages.mapQueries)
        assertEquals(1, packages.mapDownloadCount)
        assertEquals(2, packages.mapImportCount)
        val failed = checkNotNull(packages.attempt()).results
        for (key in listOf("lbeMap", "lbeMode")) {
            assertEquals("failed", failed.getJSONObject(key).getString("status"))
            assertEquals("MAP_VERIFICATION_UNAVAILABLE", failed.getJSONObject(key).getString("reason"))
        }
    }

    @Test
    fun `an uncertain map check never reimports the active map for a managed boundary`() {
        val packages = PackageHarness()
        packages.receiveAndRunWorkers(mapPackagePayload())
        val path = checkNotNull(packages.activeMapPath)
        val policy = mapPackagePayload().put("revision", REVISION_2)
        policy.getJSONObject("settings").put("temporaryPlayBoundary", true)
        packages.mapQueries.clear()
        packages.onMapQuery = { throw java.util.concurrent.TimeoutException("no PICO callback") }
        packages.receiveAndRunWorkers(policy)

        val results = checkNotNull(packages.attempt()).results
        assertEquals("MAP_VERIFICATION_UNAVAILABLE", results.getJSONObject("lbeMap").getString("reason"))
        assertEquals("BOUNDARY_MAP_REQUIRED", results.getJSONObject("temporaryPlayBoundary").getString("reason"))
        assertEquals(listOf(path, path, path), packages.mapQueries)
        assertEquals(1, packages.mapImportCount)

        packages.mapQueries.clear()
        packages.onMapQuery = {
            if (packages.mapQueries.size == 1) throw java.util.concurrent.TimeoutException("late PICO callback")
        }
        packages.onBoundary = { target, _, _ -> settingOutcome("applied", target) }
        packages.receiveAndRunWorkers(JSONObject(policy.toString()).put("retry_id", RETRY_ID))

        val recovered = checkNotNull(packages.attempt()).results
        assertEquals("MAP_ACTIVE_VERIFIED", recovered.getJSONObject("lbeMap").getString("reason"))
        assertEquals("applied", recovered.getJSONObject("temporaryPlayBoundary").getString("status"))
        assertEquals(listOf(path, path), packages.mapQueries)
        assertEquals(1, packages.mapImportCount)
    }

    @Test
    fun `an unrecognized map response cannot authorize a boundary deployment to import a ZIP`() {
        val packages = PackageHarness()
        packages.scalarWrites.currentValues["lbeMode"] = true
        packages.mapComparisonCode = 104
        val policy = mapPackagePayload()
        policy.getJSONObject("settings").put("temporaryPlayBoundary", false)
        packages.receiveAndRunWorkers(policy)

        val results = checkNotNull(packages.attempt()).results
        assertEquals("MAP_VERIFICATION_UNAVAILABLE", results.getJSONObject("lbeMap").getString("reason"))
        assertEquals("BOUNDARY_MAP_REQUIRED", results.getJSONObject("temporaryPlayBoundary").getString("reason"))
        assertEquals(1, packages.mapQueries.size)
        assertEquals(0, packages.mapImportCount)
    }

    @Test
    fun `a previously verified import needs the actual cached ZIP and LBE On to be reused`() {
        for (dropCache in listOf(true, false)) {
            val packages = PackageHarness()
            packages.receiveAndRunWorkers(mapPackagePayload())
            val cachedA = checkNotNull(packages.cachedMapPath)
            packages.mapQueries.clear()
            if (dropCache) packages.cachedMapPath = null else packages.scalarWrites.currentValues["lbeMode"] = false
            packages.receiveAndRunWorkers(mapPackagePayload().put("revision", REVISION_2))
            assertEquals(listOf(cachedA), packages.mapQueries)
            assertEquals(if (dropCache) 2 else 1, packages.mapDownloadCount)
            assertEquals(2, packages.mapImportCount)
            assertEquals("MAP_ACTIVE_VERIFIED", packages.attempt()?.results?.getJSONObject("lbeMap")?.getString("reason"))
        }
    }

    @Test
    fun `SDK acceptance cannot verify A if B remains active after import`() {
        val packages = PackageHarness()
        packages.activeMapPath = "/tmp/external-venue-B.zip"
        packages.importChangesActiveMap = false
        packages.receiveAndRunWorkers(mapPackagePayload())
        assertEquals(1, packages.mapImportCount)
        val failed = checkNotNull(packages.attempt()).results
        for (key in listOf("lbeMap", "lbeMode")) {
            assertEquals("failed", failed.getJSONObject(key).getString("status"))
            assertEquals("MAP_ACTIVE_MISMATCH", failed.getJSONObject(key).getString("reason"))
        }
        assertTrue(failed.getJSONObject("lbeMode").getBoolean("value"))
    }

    @Test
    fun `only an active map readback switches the protected descriptor`() {
        val packages = PackageHarness()
        val descriptorA = LbeMapDescriptor("a".repeat(64), "map-a.zip", 100L)
        val descriptorB = LbeMapDescriptor("b".repeat(64), "map-b.zip", 100L)
        val descriptorC = LbeMapDescriptor("c".repeat(64), "map-c.zip", 100L)
        val revisionC = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"

        fun policy(revision: String, descriptor: LbeMapDescriptor) = mapPackagePayload()
            .put("revision", revision)
            .put("settings", JSONObject()
                .put("brightness", 60)
                .put("securityZone", true)
                .put("lbeMode", true)
                .put("lbeMap", descriptor.toJson()))
            .put("lbe_map_download", "/api/lbe-maps/${descriptor.sha256}/download?device_id=$DEVICE_ID&revision=$revision")

        packages.receiveAndRunWorkers(policy(REVISION, descriptorA))
        assertEquals("MAP_ACTIVE_VERIFIED", packages.attempt()?.results?.getJSONObject("lbeMap")?.getString("reason"))
        assertEquals(listOf(descriptorA), packages.verifiedLbeMapDescriptors)

        packages.importChangesActiveMap = false
        packages.mapImportResult = LbeMapImportResult.ACCEPTED
        packages.receiveAndRunWorkers(policy(REVISION_2, descriptorB))
        val mismatch = checkNotNull(packages.attempt()).results
        assertEquals("MAP_ACTIVE_MISMATCH", mismatch.getJSONObject("lbeMap").getString("reason"))
        assertEquals(2, packages.mapImportCount)
        assertEquals(listOf(descriptorA), packages.verifiedLbeMapDescriptors)

        packages.importChangesActiveMap = true
        packages.receiveAndRunWorkers(policy(revisionC, descriptorC))
        assertEquals("MAP_ACTIVE_VERIFIED", packages.attempt()?.results?.getJSONObject("lbeMap")?.getString("reason"))
        assertEquals(3, packages.mapImportCount)
        assertEquals(listOf(descriptorA, descriptorC), packages.verifiedLbeMapDescriptors)
    }

    @Test
    fun `superseding a map during the identity query cannot start an old import`() {
        val packages = PackageHarness()
        packages.receiveAndRunWorkers(mapPackagePayload())
        packages.activeMapPath = "/tmp/external-venue-B.zip"
        val replacement = scalarPackagePayload().put("package_id", PACKAGE_ID_2)
        packages.onMapQuery = { packages.controller.receive(replacement, isCurrent = { true }) }
        packages.receiveAndRunWorkers(mapPackagePayload().put("revision", REVISION_2))
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(1, packages.mapImportCount)
        assertEquals(PACKAGE_ID_2, packages.controller.screenSnapshot()?.version?.packageId)
        assertEquals(PACKAGE_ID_2, packages.controller.resultSnapshot()?.getString("package_id"))
    }

    @Test
    fun `a new policy during post-import verification owns the final report`() {
        val packages = PackageHarness()
        val replacement = scalarPackagePayload().put("package_id", PACKAGE_ID_2)
        packages.onMapQuery = { packages.controller.receive(replacement, isCurrent = { true }) }
        packages.receiveAndRunWorkers(mapPackagePayload())
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(1, packages.mapImportCount)
        assertEquals(PACKAGE_ID_2, packages.controller.resultSnapshot()?.getString("package_id"))
        assertFalse(packages.attempt()?.results?.has("lbeMap") == true)
    }

    @Test
    fun `a newer revision arriving during map download prevents import and mode write`() {
        val packages = PackageHarness()
        val newer = scalarPackagePayload().put("revision", REVISION_2)
        packages.onMapDownload = {
            packages.controller.receive(newer, isCurrent = { true })
        }

        packages.receiveAndRunWorkers(mapPackagePayload())

        assertEquals(0, packages.mapImportCount)
        assertEquals(false, packages.scalarWrites.currentValues["lbeMode"] ?: false)
        assertEquals(ConfigurationVersion(PACKAGE_ID, REVISION_2), packages.controller.screenSnapshot()?.version)
    }

    @Test
    fun `an accepted map policy survives socket loss before its worker runs`() {
        val mapWorker = QueueExecutor()
        val packages = PackageHarness(deferredMapWorker = mapWorker)
        packages.receiveAndRunWorkers(mapPackagePayload())
        assertEquals(0, packages.mapImportCount)

        var socketOpen = true
        val replacement = mapPackagePayload().put("revision", REVISION_2)
        packages.controller.receive(replacement, isCurrent = { socketOpen })
        socketOpen = false
        packages.wifi.worker.runAll()
        packages.worker.runAll()

        assertTrue(checkNotNull(packages.persistedPolicy).contains(REVISION_2))
        assertEquals(
            listOf(
                ConfigurationVersion(PACKAGE_ID, REVISION),
                ConfigurationVersion(PACKAGE_ID, REVISION_2),
            ),
            packages.cancelledLbeMapVersions,
        )

        // The replacement first stops Wi-Fi management asynchronously. Its callback
        // queues the package continuation that starts the replacement map application.
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        mapWorker.runAll()
        packages.worker.runAll()
        mapWorker.runAll()
        packages.worker.runAll()

        assertEquals(1, packages.mapImportCount)
        assertEquals(REVISION_2, packages.attempt()?.version?.revision)
        assertEquals("MAP_ACTIVE_VERIFIED", packages.attempt()?.results?.getJSONObject("lbeMap")?.getString("reason"))
    }

    @Test
    fun `installation during Wi-Fi application retains its result and does not mask other failures`() {
        val packages = PackageHarness(failedScalars = setOf("brightness"))
        val policy = packagePayload(listOf(network("office-a")), prioritizeNetworks = false)
            .apply { getJSONObject("settings").put("startupApp", HOME_APP) }
        packages.receive(policy)

        assertEquals("applying", packages.controller.resultSnapshot()?.getString("status"))
        assertEquals("waiting", packages.attempt()?.results?.getJSONObject("startupApp")?.getString("status"))
        packages.installedHomeApps += HOME_APP
        packages.controller.onHomePackageChanged(HOME_APP)
        packages.worker.runAll()
        packages.wifi.worker.runAll()
        packages.worker.runAll()

        val attempt = checkNotNull(packages.attempt())
        assertEquals("applied", attempt.results.getJSONObject("startupApp").getString("status"))
        assertEquals("applied", attempt.results.getJSONObject("wifi").getString("status"))
        assertEquals("failed", attempt.results.getJSONObject("brightness").getString("status"))
        assertTrue(attempt.needsRetry)
        assertEquals(1, packages.wifi.adapter.applyCalls.size)
        assertTrue(packages.appliedNotices.isEmpty())
    }

    @Test
    fun `installation cannot revive a released or replaced home app setting`() {
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("startupApp", HOME_APP) }
        for (replacement in listOf(noPackagePayload(), scalarPackagePayload().put("revision", REVISION_2))) {
            val packages = PackageHarness()
            packages.receiveAndRunWorkers(policy)
            packages.receiveAndRunWorkers(replacement)

            val callsAfterReplacement = packages.scalarWrites.count
            packages.installedHomeApps += HOME_APP
            packages.controller.onHomePackageChanged(HOME_APP)
            packages.worker.runAll()

            assertEquals(callsAfterReplacement, packages.scalarWrites.count)
            assertEquals("", packages.scalarWrites.currentValues["startupApp"])
            assertNull(packages.controller.screenSnapshot()?.waitingHomeAppPackage)
        }
    }

    @Test
    fun `a scalar writer exception ends the claim and permits Retry on the same boot`() {
        val packages = PackageHarness()
        val policy = packagePayload(listOf(network("office-a")), prioritizeNetworks = false)
        packages.scalarWrites.failNext = true

        packages.receive(policy)

        val storedAttempt = JSONArray(checkNotNull(packages.encodedJournal)).getJSONObject(0)
        assertEquals("interrupted", storedAttempt.getString("status"))
        assertEquals("interrupted", packages.controller.resultSnapshot()?.getString("status"))
        assertTrue(packages.wifi.adapter.applyCalls.isEmpty())

        packages.receive(JSONObject(policy.toString()).put("retry_id", RETRY_ID))
        packages.wifi.worker.runAll()
        packages.worker.runAll()

        assertEquals("complete", packages.attempt()?.status)
        assertEquals(setOf(RETRY_ID), packages.attempt()?.retryIds)
        assertEquals(2, packages.scalarWrites.count)
        assertEquals(1, packages.wifi.adapter.applyCalls.size)
    }

    @Test
    fun `an unhandled reapply failure settles and leaves the same package eligible for manual reapply`() {
        val packages = PackageHarness()
        packages.receive(scalarPackagePayload())
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        val version = checkNotNull(packages.attempt()).version
        packages.scalarWrites.failNext = true
        var started = false

        packages.controller.reapply(version) { started = it }
        packages.worker.runAll()

        assertTrue(started)
        assertEquals("interrupted", packages.controller.resultSnapshot()?.getString("status"))
        assertTrue(checkNotNull(packages.controller.screenSnapshot()).canReapply)
        packages.controller.reapply(version) { started = it }
        packages.worker.runAll()
        assertTrue(started)
        assertEquals("complete", packages.attempt()?.status)
    }

    @Test
    fun `a same boot restart omits the report until restored and removal explicitly clears it`() {
        val previous = PackageHarness()
        previous.receive(scalarPackagePayload())
        previous.wifi.worker.runAll()
        previous.worker.runAll()
        val restarted = previous.restart(bootCount = 133, deferSdk = true)
        val updates = mutableListOf<Any?>()
        restarted.controller.addStateListener { updates.add(restarted.controller.reportValue()) }

        assertFalse(JSONObject().put("configuration_state", restarted.controller.reportValue())
            .has("configuration_state"))
        restarted.wifi.worker.runAll()
        restarted.worker.runAll()

        assertEquals("complete", (updates.single() as JSONObject).getString("status"))
        restarted.receive(noPackagePayload())
        restarted.wifi.worker.runAll()
        restarted.worker.runAll()

        assertEquals(2, updates.size)
        assertSame(JSONObject.NULL, updates.last())
        assertSame(JSONObject.NULL, JSONObject().put("configuration_state", restarted.controller.reportValue())
            .get("configuration_state"))
    }

    @Test
    fun `first authoritative removal can clear a report unknown to this process`() {
        val packages = PackageHarness(deferSdk = true)
        val updates = mutableListOf<Any?>()
        packages.controller.addStateListener { updates.add(packages.controller.reportValue()) }
        assertNull(packages.controller.reportValue())

        repeat(2) {
            packages.receive(noPackagePayload())
            packages.wifi.worker.runAll()
            packages.worker.runAll()
        }

        assertSame(JSONObject.NULL, updates.single())
        assertSame(JSONObject.NULL, packages.controller.reportValue())
    }

    @Test
    fun `Android selection applies on deploy and boot without observing or requesting a connection`() {
        val primary = network("office-a")
        val backup = network("office-b")
        val unlisted = network("unlisted")
        val wifi = Harness(initialNetworks = listOf(unlisted))
        val packages = PackageHarness(wifi)
        wifi.connectivity.preflightResult = WifiReason.UNSUPPORTED
        val policy = packagePayload(listOf(primary, backup), prioritizeNetworks = false)
        packages.receive(policy)
        wifi.worker.runAll()
        packages.worker.runAll()

        assertEquals(listOf(unlisted, primary, backup), wifi.adapter.currentProfiles)
        assertEquals(listOf(false, true, true), wifi.adapter.currentAutoJoin)
        val savedResult = packages.attempt()?.results?.getJSONObject("wifi")
        assertEquals("applied", savedResult?.getString("status"))
        assertEquals("SAVED", savedResult?.getString("reason"))
        assertEquals(0, wifi.connectivity.preflightCalls)
        assertEquals(0, wifi.connectivity.observeCalls)
        assertEquals(0, wifi.priorityScanSource.startCalls)
        assertEquals(0, wifi.adapter.disconnectCalls)
        assertTrue(wifi.adapter.selectCalls.isEmpty())
        val deployedNotice = packages.appliedNotices.single()
        assertFalse(deployedNotice.bootReapply)
        assertTrue(deployedNotice.isCurrent())

        packages.receive(policy)
        wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(1, packages.appliedNotices.size)

        val nextBoot = packages.restart(bootCount = 134)
        nextBoot.wifi.worker.runAll()
        nextBoot.worker.runAll()
        assertEquals(2, wifi.adapter.applyCalls.size)
        assertEquals(0, wifi.adapter.disconnectCalls)
        assertTrue(wifi.adapter.selectCalls.isEmpty())
        assertEquals(0, nextBoot.wifi.connectivity.observeCalls)
        assertEquals("SAVED", nextBoot.attempt()?.results?.getJSONObject("wifi")?.getString("reason"))
        val bootNotice = nextBoot.appliedNotices.single()
        assertTrue(bootNotice.bootReapply)
        assertTrue(bootNotice.isCurrent())
    }

    @Test
    fun `all writes failing preserves the applied profile and the next Retry can verify the same credential`() {
        val primary = network("office-a")
        val previouslySaved = primary.copy(hidden = true)
        val priorProfile = WifiSavedProfile(OLD_REVISION, listOf(previouslySaved))
        val wifi = Harness(
            initialState = WifiLocalState(lastApplied = priorProfile),
            initialNetworks = listOf(previouslySaved),
            initialWifi = listOf(observation(10, primary.ssid)),
        )
        wifi.adapter.application = WifiProfileApplication(emptyList(), WifiReason.UPDATE_FAILED)
        val packages = PackageHarness(wifi)
        val payload = packagePayload(listOf(primary))
        packages.receive(payload)
        wifi.worker.runAll()
        packages.worker.runAll()

        assertEquals(priorProfile, wifi.store.state.lastApplied)
        assertEquals(OLD_REVISION, wifi.store.state.lastApplied?.revision)
        assertEquals(listOf(true), wifi.adapter.currentAutoJoin)
        assertEquals(0, wifi.adapter.disconnectCalls)
        assertEquals("UPDATE_FAILED", packages.attempt()?.results?.getJSONObject("wifi")?.getString("reason"))

        wifi.adapter.application = null
        wifi.adapter.afterDisconnect = { wifi.connectivity.loseAll() }
        wifi.adapter.afterSelect = { wifi.connectivity.update(11, it.ssid) }
        packages.receive(JSONObject(payload.toString()).put("retry_id", RETRY_ID))
        wifi.worker.runAll()
        packages.worker.runAll()

        val result = requireNotNull(packages.attempt()).results.getJSONObject("wifi")
        assertEquals("applied", result.getString("status"))
        assertEquals("SAVED", result.getString("reason"))
        assertEquals(listOf(primary), wifi.store.state.lastApplied?.networks)
    }

    @Test
    fun `Retry reloads Wi-Fi state after a transient local write failure`() {
        val primary = network("office-a")
        val wifi = Harness()
        val packages = PackageHarness(wifi)
        val policy = packagePayload(listOf(primary), prioritizeNetworks = false)
        wifi.store.writeFailuresRemaining = 1

        packages.receive(policy)
        wifi.worker.runAll()
        packages.worker.runAll()

        val failed = requireNotNull(packages.controller.resultSnapshot())
        assertEquals("interrupted", failed.getString("status"))
        assertEquals(
            "STORAGE_ERROR",
            failed.getJSONObject("results").getJSONObject("wifi").getString("reason"),
        )

        packages.receive(JSONObject(policy.toString()).put("retry_id", RETRY_ID))
        wifi.worker.runAll()
        packages.worker.runAll()

        val retried = requireNotNull(packages.controller.resultSnapshot())
        assertEquals("complete", retried.getString("status"))
        assertEquals("applied", retried.getJSONObject("results").getJSONObject("wifi").getString("status"))
        assertEquals(2, wifi.adapter.applyCalls.size)
        assertEquals(REVISION, wifi.store.state.lastApplied?.revision)
    }

    @Test
    fun `failed scalar result is retried across same boot package switches`() {
        val packages = PackageHarness(failedScalars = setOf("brightness"))
        val first = scalarPackagePayload()
        val second = JSONObject(first.toString())
            .put("package_id", PACKAGE_ID_2)
            .put("revision", REVISION_2)
        fun deliver(policy: JSONObject) {
            packages.receive(policy)
            packages.wifi.worker.runAll()
            packages.worker.runAll()
        }

        deliver(first)
        deliver(second)
        assertEquals(2, packages.scalarWrites.count)
        assertEquals("failed", packages.attempt()?.results?.getJSONObject("brightness")?.getString("status"))

        deliver(first)

        assertEquals(3, packages.scalarWrites.count)
        assertEquals(ConfigurationVersion(PACKAGE_ID, REVISION), packages.attempt()?.version)
        assertEquals("failed", packages.attempt()?.results?.getJSONObject("brightness")?.getString("status"))
    }

    @Test
    fun `initial journal reset and policy cache fail atomically`() {
        val previous = ConfigurationVersion(PACKAGE_ID_2, REVISION_2)
        val oldJournal = ConfigurationJournal()
            .withAttempt(ConfigurationAttempt(previous, 133, "complete"))
            .encode()
        val oldPolicy = noPackagePayload().toString()
        val packages = PackageHarness(encodedJournal = oldJournal, initialPolicy = oldPolicy)
        val policy = scalarPackagePayload()
        packages.policyWritesToFail = 1

        packages.receive(policy)

        assertEquals(oldPolicy, packages.persistedPolicy)
        assertEquals(oldJournal, packages.encodedJournal)
        assertEquals("STORAGE_ERROR", packages.controller.resultSnapshot()
            ?.getJSONObject("results")?.getJSONObject("brightness")?.getString("reason"))

        packages.receive(policy)
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        assertNotNull(packages.persistedPolicy)
        assertNotNull(packages.encodedJournal)
        assertNull(ConfigurationJournal.restore(requireNotNull(packages.encodedJournal)).find(previous))
        assertEquals("complete", packages.attempt()?.status)
    }

    @Test
    fun `saving the first assignment clears its previous storage error while the SDK waits`() {
        val packages = PackageHarness(deferSdk = true)
        val policy = scalarPackagePayload()
        packages.policyWritesToFail = 1
        packages.receive(policy)
        assertEquals("STORAGE_ERROR", packages.controller.resultSnapshot()
            ?.getJSONObject("results")?.getJSONObject("brightness")?.getString("reason"))

        packages.receive(policy)
        packages.wifi.worker.runAll()
        packages.worker.runAll()

        assertSame(JSONObject.NULL, packages.controller.reportValue())
        assertEquals(ConfigurationApplyStatus.WAITING, packages.controller.screenSnapshot()?.applyStatus)
        assertEquals(0, packages.scalarWrites.count)

        packages.enableSdk()
        assertEquals("complete", packages.attempt()?.status)
        assertEquals(1, packages.scalarWrites.count)
    }

    @Test
    fun `unreadable journal is retried on delivery and Reapply`() {
        val receiving = PackageHarness(deferSdk = true, journalReadFailuresRemaining = 1)
        receiving.receive(scalarPackagePayload())
        receiving.wifi.worker.runAll()
        receiving.worker.runAll()
        assertEquals(0, receiving.scalarWrites.count)
        receiving.enableSdk()
        assertEquals("complete", receiving.attempt()?.status)
        assertEquals(1, receiving.scalarWrites.count)

        val seeded = PackageHarness()
        seeded.receive(scalarPackagePayload())
        val reapplying = PackageHarness(
            encodedJournal = seeded.encodedJournal,
            initialPolicy = seeded.persistedPolicy,
            deferSdk = true,
            journalReadFailuresRemaining = 2,
        )
        reapplying.controller.onSdkReady(true)
        reapplying.worker.runAll()
        reapplying.wifi.worker.runAll()
        reapplying.worker.runAll()
        assertTrue(requireNotNull(reapplying.controller.screenSnapshot()).canReapply)
        var started: Boolean? = null
        reapplying.controller.reapply(ConfigurationVersion(PACKAGE_ID, REVISION)) { started = it }
        reapplying.worker.runAll()
        assertEquals(true, started)
        assertEquals(1, reapplying.scalarWrites.count)
        assertEquals("complete", reapplying.attempt()?.status)
    }

    @Test
    fun `a delivery recovers a malformed file and a loaded journal prevents duplicate application`() {
        val file = temporary.newFile()
        val store = newPackageStore(file, "{")
        val packages = PackageHarness(packageStore = store)
        val policy = scalarPackagePayload()
        packages.policyWritesToFail = 1

        packages.receiveAndRunWorkers(policy)
        assertEquals("{", file.readText())
        assertEquals(0, packages.scalarWrites.count)

        packages.receiveAndRunWorkers(policy)
        assertEquals("complete", packages.attempt()?.status)
        assertEquals(1, packages.scalarWrites.count)

        file.writeText("{")
        packages.receiveAndRunWorkers(policy)
        val recovered = store.read()
        assertEquals(REVISION, JSONObject(requireNotNull(recovered.lastPolicy)).getString("revision"))
        assertEquals("complete", ConfigurationJournal.restore(requireNotNull(recovered.journal)).latest?.status)
        assertEquals(1, packages.scalarWrites.count)
    }

    @Test
    fun `a release replaces corrupt storage and survives an offline restart`() {
        val store = newPackageStore(temporary.newFile(), "{")
        val packages = PackageHarness(packageStore = store)

        packages.receiveAndRunWorkers(noPackagePayload())
        val release = store.read()
        assertTrue(JSONObject(requireNotNull(release.lastPolicy)).isNull("package_id"))
        assertEquals("[]", release.journal)

        val restarted = packages.restart()
        restarted.wifi.worker.runAll()
        restarted.worker.runAll()
        assertSame(JSONObject.NULL, restarted.controller.reportValue())
        assertEquals(0, restarted.scalarWrites.count)
    }

    @Test
    fun `a Retry with a corrupt inner journal applies the delivered policy once`() {
        val policy = scalarPackagePayload().put("boot_count", 133)
        val damaged = JSONObject().put("last_policy", policy.toString()).put("journal", "invalid").toString()
        val store = newPackageStore(temporary.newFile(), damaged)
        val packages = PackageHarness(packageStore = store, failedScalars = setOf("brightness"))
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(0, packages.scalarWrites.count)

        packages.receiveAndRunWorkers(policy.put("retry_id", RETRY_ID))
        packages.receiveAndRunWorkers(policy)
        assertEquals(1, packages.scalarWrites.count)
        val result = requireNotNull(ConfigurationJournal.restore(requireNotNull(store.read().journal)).latest)
        assertEquals("complete", result.status)
        assertEquals(setOf(RETRY_ID), result.retryIds)
        assertTrue(result.needsRetry)
    }

    @Test
    fun `false SDK readiness waits for settings then true readiness applies them`() {
        val packages = PackageHarness(deferSdk = true)
        packages.controller.onSdkReady(false)
        packages.worker.runAll()
        packages.receive(scalarPackagePayload())
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(0, packages.scalarWrites.count)

        packages.controller.onSdkReady(true) { false }
        packages.worker.runAll()
        assertEquals(0, packages.scalarWrites.count)

        packages.enableSdk()

        assertEquals(1, packages.scalarWrites.count)
        assertEquals("complete", packages.attempt()?.status)
    }

    @Test
    fun `configuration package reports a save failure after connecting to either remaining candidate`() {
        val preferred = network("office-a")
        val fallback = network("office-b")
        val networks = listOf(preferred, fallback)
        for ((index, reason) in listOf(0 to WifiReason.UPDATE_FAILED, 1 to WifiReason.VERIFY_FAILED)) {
            val wifi = Harness()
            wifi.adapter.afterSelect = { wifi.connectivity.update(24, it.ssid) }
            wifi.adapter.application = WifiProfileApplication(listOf(index), reason)
            val packages = PackageHarness(wifi)
            packages.receive(packagePayload(networks))

            wifi.worker.runAll()
            wifi.expireNext(2_000L)
            packages.worker.runAll()

            val result = requireNotNull(packages.controller.resultSnapshot())
                .getJSONObject("results").getJSONObject("wifi")
            assertEquals(networks[index].ssid, wifi.connectivity.currentUsableSsid())
            assertEquals("failed", result.getString("status"))
            assertEquals(reason.wireValue, result.getString("reason"))
            assertEquals(1, packages.scalarWrites.count)
        }
    }

    @Test
    fun `successful fallback cannot report applied when unlisted auto join could not be disabled`() {
        val preferred = network("office-a")
        val fallback = network("office-b")
        val wifi = Harness()
        wifi.adapter.afterSelect = { selected ->
            if (selected == fallback) wifi.connectivity.update(24, selected.ssid)
        }
        wifi.adapter.application = WifiProfileApplication(
            usableIndexes = listOf(1),
            failure = WifiReason.VERIFY_FAILED,
        )
        val packages = PackageHarness(wifi)
        packages.receive(packagePayload(listOf(preferred, fallback)))

        wifi.worker.runAll()
        wifi.expireNext(2_000L)
        packages.worker.runAll()

        val result = requireNotNull(packages.controller.resultSnapshot())
            .getJSONObject("results").getJSONObject("wifi")
        assertEquals(listOf(fallback), wifi.adapter.selectCalls)
        assertEquals(fallback.ssid, wifi.connectivity.currentUsableSsid())
        assertEquals("failed", result.getString("status"))
        assertEquals("VERIFY_FAILED", result.getString("reason"))
    }

    @Test
    fun `new revision rechecks all scalar settings and keeps matching Wi-Fi connected`() {
        val preferred = network("office-a")
        val fallback = network("office-b")
        val wifi = Harness()
        wifi.adapter.afterSelect = { selected ->
            if (selected == preferred) wifi.connectivity.update(40, selected.ssid)
        }
        val packages = PackageHarness(wifi)
        val initial = packagePayload(listOf(preferred, fallback)).also {
            it.getJSONObject("settings").put("autoSleep", true).put("usbBoot", true)
        }
        packages.receive(initial)
        wifi.worker.runAll()
        wifi.expireNext(2_000L)
        packages.worker.runAll()
        val applyCalls = wifi.adapter.applyCalls.size
        val selectCalls = wifi.adapter.selectCalls.size
        val disconnectCalls = wifi.adapter.disconnectCalls

        packages.scalarWrites.currentValues["autoSleep"] = false
        val changed = JSONObject(initial.toString()).put("revision", REVISION_2)
            .also { it.getJSONObject("settings").put("brightness", 65) }
        packages.receive(changed)
        wifi.worker.runAll()
        packages.worker.runAll()

        assertEquals(applyCalls + 1, wifi.adapter.applyCalls.size)
        assertTrue(wifi.adapter.rewrittenNetworkCalls.last().isEmpty())
        assertEquals(selectCalls, wifi.adapter.selectCalls.size)
        assertEquals(disconnectCalls, wifi.adapter.disconnectCalls)
        assertEquals(preferred.ssid, wifi.connectivity.currentUsableSsid())
        assertEquals(setOf("brightness", "autoSleep", "usbBoot"), packages.scalarWrites.calls.last())
        assertEquals(setOf("brightness", "autoSleep"), packages.scalarWrites.mutations.last())
        assertEquals(2, packages.scalarWrites.count)
        assertTrue(packages.attempt()?.results?.getJSONObject("autoSleep")?.getBoolean("value") == true)
        assertTrue(packages.attempt()?.results?.getJSONObject("usbBoot")?.getBoolean("value") == true)
        assertEquals(REVISION_2, wifi.store.state.lastApplied?.revision)
        assertEquals("complete", packages.controller.resultSnapshot()?.getString("status"))
    }

    @Test
    fun `new Deploy retries unchanged Wi-Fi after permission recovery and its redelivery does not run again`() {
        val preferred = network("office-a")
        val wifi = Harness(initialWifi = listOf(observation(40, preferred.ssid)))
        val packages = PackageHarness(wifi)
        val initial = packagePayload(listOf(preferred))
        wifi.adapter.application = WifiProfileApplication(emptyList(), WifiReason.PERMISSION_DENIED)
        packages.receive(initial)
        wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals("PERMISSION_DENIED", packages.attempt()?.results?.getJSONObject("wifi")?.getString("reason"))

        wifi.adapter.application = null
        val newDeployment = JSONObject(initial.toString()).put("revision", REVISION_2)
        packages.receive(newDeployment)
        wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(REVISION_2, packages.attempt()?.version?.revision)
        assertEquals("SAVED", packages.attempt()?.results?.getJSONObject("wifi")?.getString("reason"))
        assertEquals(2, wifi.adapter.applyCalls.size)
        assertEquals(2, packages.scalarWrites.count)
        assertEquals(emptySet<String>(), packages.scalarWrites.mutations.last())
        assertEquals(0, wifi.adapter.disconnectCalls)

        val journalWrites = packages.journalWriteCalls
        packages.receive(newDeployment)
        wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(2, wifi.adapter.applyCalls.size)
        assertEquals(2, packages.scalarWrites.count)
        assertEquals(journalWrites, packages.journalWriteCalls)
    }

    @Test
    fun `brightness update does not rewrite Wi-Fi after failed offline selection and OS reconnect`() {
        val preferred = network("office-a")
        val fallback = network("office-b")
        val networks = listOf(preferred, fallback)
        val wifi = Harness()
        val packages = PackageHarness(wifi)
        var handle = 40L
        val connectSelected: (WifiNetworkProfile) -> Unit = { wifi.connectivity.update(++handle, it.ssid) }
        wifi.adapter.afterSelect = connectSelected
        wifi.adapter.afterDisconnect = { wifi.connectivity.loseAll() }
        packages.receive(packagePayload(networks))
        wifi.worker.runAll()
        wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
        packages.worker.runAll()
        val initialWifi = requireNotNull(packages.attempt()).results.getJSONObject("wifi")
        assertEquals("applied", initialWifi.getString("status"))
        assertEquals("SAVED", initialWifi.getString("reason"))
        val journalWrites = packages.journalWriteCalls

        wifi.adapter.afterSelect = null
        wifi.connectivity.loseAll()
        wifi.worker.runAll()
        wifi.expireNext(8_000L)
        wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
        wifi.advanceBy(24_000L)
        assertEquals(listOf(preferred, preferred, fallback), wifi.adapter.selectCalls)
        assertTrue(wifi.controller.canAcceptPolicy())
        packages.worker.runAll()
        assertEquals(journalWrites, packages.journalWriteCalls)

        wifi.connectivity.update(++handle, preferred.ssid)
        wifi.worker.runAll()
        val applyCalls = wifi.adapter.applyCalls.size
        val disconnectCalls = wifi.adapter.disconnectCalls
        wifi.adapter.afterSelect = connectSelected
        val changed = packagePayload(networks, revision = REVISION_2)
            .also { it.getJSONObject("settings").put("brightness", 65) }
        packages.receive(changed)
        wifi.worker.runAll()
        packages.worker.runAll()

        assertEquals(2, packages.scalarWrites.count)
        val results = requireNotNull(packages.controller.resultSnapshot()).getJSONObject("results")
        assertEquals(65, results.getJSONObject("brightness").getInt("value"))
        assertEquals("applied", results.getJSONObject("wifi").getString("status"))
        assertEquals(applyCalls + 1, wifi.adapter.applyCalls.size)
        assertTrue(wifi.adapter.rewrittenNetworkCalls.last().isEmpty())
        assertEquals(disconnectCalls, wifi.adapter.disconnectCalls)
    }

    @Test
    fun `cached package release leaves Wi-Fi settings and the same package can be applied again`() {
        val preferred = network("office-a")
        val fallback = network("office-b")
        val wifi = Harness()
        wifi.adapter.afterSelect = { selected ->
            if (selected == preferred) wifi.connectivity.update(50L + wifi.adapter.selectCalls.size, selected.ssid)
        }
        wifi.adapter.afterDisconnect = { wifi.connectivity.loseAll() }
        val packages = PackageHarness(wifi)
        val original = packagePayload(listOf(preferred, fallback))
        packages.receive(original)
        wifi.worker.runAll()
        wifi.expireNext(2_000L)
        packages.worker.runAll()
        assertNotNull(packages.persistedPolicy)

        packages.receive(noPackagePayload())
        wifi.worker.runAll()
        packages.worker.runAll()

        assertTrue(JSONObject(requireNotNull(packages.persistedPolicy)).isNull("package_id"))
        assertFalse(wifi.store.state.managedWifi)
        assertEquals(listOf(preferred, fallback), wifi.adapter.currentProfiles)

        packages.receive(original)
        wifi.worker.runAll()
        packages.worker.runAll()

        assertNotNull(packages.persistedPolicy)
        assertTrue(wifi.store.state.managedWifi)
        assertEquals(listOf(preferred, fallback), wifi.adapter.currentProfiles)
        assertEquals(2, wifi.adapter.applyCalls.size)
        assertEquals(1, wifi.adapter.selectCalls.size)
        assertEquals(0, wifi.adapter.disconnectCalls)
        assertEquals("applied", packages.attempt()?.results?.getJSONObject("wifi")?.getString("status"))
    }

    @Test
    fun `a package cached before its first attempt is fully applied after reboot`() {
        val before = PackageHarness(deferSdk = true)
        val policy = packagePayload(listOf(network("unused"))).also {
            it.getJSONObject("settings").remove("wifi")
        }
        before.receive(policy)
        assertNull(before.attempt())
        assertNotNull(before.persistedPolicy)

        val after = before.restart(bootCount = 134, deferSdk = true)
        after.enableSdk()
        after.wifi.worker.runAll()
        after.worker.runAll()

        assertEquals(listOf(true), after.scalarWrites.overwriteModes)
        assertEquals(134, after.attempt()?.bootCount)
        assertEquals("complete", after.attempt()?.status)
        assertTrue(after.appliedNotices.single().bootReapply)

        after.receive(policy)
        after.wifi.worker.runAll()
        after.worker.runAll()
        assertEquals(1, after.scalarWrites.count)
        assertEquals(134, after.attempt()?.bootCount)
        assertEquals(1, after.appliedNotices.size)
    }

    @Test
    fun `a new deployment replacing the cached package at boot uses the ordinary notice`() {
        val previousPolicy = packagePayload(listOf(network("unused"))).also {
            it.getJSONObject("settings").remove("wifi")
        }
        val boot = bootWithCachedPackage(previousPolicy)
        val newPolicy = JSONObject(previousPolicy.toString()).put("revision", REVISION_2)

        boot.receive(newPolicy)
        boot.enableSdk()
        boot.wifi.worker.runAll()
        boot.worker.runAll()

        assertEquals(REVISION_2, boot.attempt()?.version?.revision)
        assertEquals(listOf(false), boot.scalarWrites.overwriteModes)
        assertFalse(boot.appliedNotices.single().bootReapply)
    }

    @Test
    fun `an offline OS reboot reapplies a partially failed package once before or after redelivery`() {
        val preferred = network("office-a")
        val fallback = network("office-b")
        val beforeWifi = Harness()
        beforeWifi.adapter.afterSelect = { selected ->
            if (selected == preferred) beforeWifi.connectivity.update(60, selected.ssid)
        }
        val before = PackageHarness(beforeWifi, failedScalars = setOf("brightness"))
        val policy = packagePayload(listOf(preferred, fallback))
        before.receive(policy)
        beforeWifi.worker.runAll()
        beforeWifi.expireNext(2_000L)
        before.worker.runAll()
        assertTrue(requireNotNull(before.attempt()).needsRetry)
        assertEquals("applied", before.attempt()?.results?.getJSONObject("wifi")?.getString("status"))

        for (redeliverBeforeBootApply in listOf(true, false)) {
            val after = before.restart(bootCount = 134, deferSdk = true)
            after.wifi.adapter.afterDisconnect = { after.wifi.connectivity.loseAll() }
            after.wifi.adapter.afterSelect = { selected ->
                if (selected == preferred) after.wifi.connectivity.update(61, selected.ssid)
            }
            val applyCallsBeforeBoot = after.wifi.adapter.applyCalls.size
            if (redeliverBeforeBootApply) after.receive(policy)
            after.enableSdk()
            after.wifi.worker.runAll()
            after.worker.runAll()

            val attempt = requireNotNull(after.attempt())
            assertEquals(134, attempt.bootCount)
            assertTrue(attempt.needsRetry)
            assertEquals("applied", attempt.results.getJSONObject("wifi").getString("status"))
            assertEquals(applyCallsBeforeBoot + 1, after.wifi.adapter.applyCalls.size)

            val writesAfterBootApply = after.journalWriteCalls
            after.receive(policy)
            after.wifi.worker.runAll()
            after.worker.runAll()
            assertEquals(writesAfterBootApply, after.journalWriteCalls)
            assertEquals(1, after.scalarWrites.count)
            assertEquals(applyCallsBeforeBoot + 1, after.wifi.adapter.applyCalls.size)
        }
    }

    @Test
    fun `boot reports Wi-Fi saved before association and does not change it on timeout or late connection`() {
        val primary = network("office-a")
        val boot = bootWithCachedPackage(packagePayload(listOf(primary)))
        val wifi = boot.wifi
        boot.enableSdk()
        wifi.worker.runAll()
        wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
        boot.worker.runAll()

        val saved = requireNotNull(boot.attempt())
        assertEquals("applied", saved.results.getJSONObject("wifi").getString("status"))
        assertEquals("SAVED", saved.results.getJSONObject("wifi").getString("reason"))
        assertFalse(wifi.controller.canAcceptPolicy())
        assertTrue(boot.appliedNotices.single().bootReapply)

        wifi.expireNext(12_000L)
        wifi.connectivity.update(21, primary.ssid)
        wifi.worker.runAll()
        boot.worker.runAll()
        assertEquals(saved.report().toString(), boot.attempt()?.report().toString())
        assertEquals(1, boot.appliedNotices.size)

        val restarted = boot.restart(bootCount = 134)
        restarted.wifi.worker.runAll()
        restarted.worker.runAll()
        assertEquals("applied", restarted.attempt()?.results?.getJSONObject("wifi")?.getString("status"))
        assertEquals(1, restarted.wifi.adapter.applyCalls.size)
    }

    @Test
    fun `a scalar-only deployment rechecks saved Wi-Fi after selection times out`() {
        val networks = listOf(network("office-a"), network("office-b"))
        val packages = PackageHarness(Harness())
        val wifi = packages.wifi
        packages.receive(packagePayload(networks))
        wifi.worker.runAll()
        wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
        repeat(2) { wifi.expireNext(12_000L) }
        packages.worker.runAll()
        assertEquals("SAVED", packages.attempt()?.results?.getJSONObject("wifi")?.getString("reason"))

        val update = packagePayload(networks, revision = REVISION_2)
        update.getJSONObject("settings").put("brightness", 65)
        packages.receive(update)
        wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(REVISION_2, packages.attempt()?.version?.revision)
        assertEquals("SAVED", packages.attempt()?.results?.getJSONObject("wifi")?.getString("reason"))
        assertEquals(65, packages.attempt()?.results?.getJSONObject("brightness")?.getInt("value"))
        assertEquals(2, wifi.adapter.applyCalls.size)
        assertTrue(wifi.adapter.rewrittenNetworkCalls.last().isEmpty())
        assertEquals(networks, wifi.adapter.selectCalls)
    }

    @Test
    fun `a boot deadline does not make partial Wi-Fi writes eligible for recovery`() {
        val primary = network("office-a")
        val fallback = network("office-b")
        val networks = listOf(primary, fallback)
        val failures = listOf(
            WifiProfileApplication(listOf(0), failure = WifiReason.UPDATE_FAILED),
            WifiProfileApplication(listOf(0, 1), failure = WifiReason.VERIFY_FAILED),
        )
        for (application in failures) {
            val previous = WifiSavedProfile(OLD_REVISION, networks)
            val initialWifi = Harness(initialState = WifiLocalState(lastApplied = previous))
            val boot = bootWithCachedPackage(packagePayload(networks), initialWifi)
            val wifi = boot.wifi
            wifi.adapter.application = application
            boot.enableSdk()
            wifi.worker.runAll()
            wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
            wifi.expireNext(WIFI_MANUAL_TIMEOUT_MS)
            boot.worker.runAll()

            wifi.connectivity.update(94, primary.ssid)
            wifi.worker.runAll()
            boot.worker.runAll()
            assertEquals("failed", boot.attempt()?.results?.getJSONObject("wifi")?.getString("status"))
        }
    }

    @Test
    fun `boot apply keeps a surviving verified primary and reports profile or flag failures`() {
        val primary = network("office-a")
        val networks = listOf(primary, network("office-b"))
        val applications = listOf(
            null to "SAVED",
            WifiProfileApplication(listOf(0), failure = WifiReason.UPDATE_FAILED) to "UPDATE_FAILED",
            WifiProfileApplication(listOf(0, 1), failure = WifiReason.VERIFY_FAILED) to "VERIFY_FAILED",
        )
        for ((application, reason) in applications) {
            val initialWifi = Harness(
                initialState = WifiLocalState(
                    lastApplied = WifiSavedProfile(OLD_REVISION, networks),
                ),
                initialNetworks = networks,
                initialWifi = listOf(observation(10, primary.ssid)),
            )
            val boot = bootWithCachedPackage(packagePayload(networks), initialWifi)
            val wifi = boot.wifi
            wifi.adapter.application = application
            boot.enableSdk()
            wifi.worker.runAll()
            boot.worker.runAll()

            assertEquals(1, wifi.adapter.applyCalls.size)
            assertEquals(0, wifi.adapter.disconnectCalls)
            assertTrue(wifi.adapter.selectCalls.isEmpty())
            val result = boot.attempt()?.results?.getJSONObject("wifi")
            assertEquals(if (application == null) "applied" else "failed", result?.getString("status"))
            assertEquals(reason, result?.getString("reason"))
        }
    }

    @Test
    fun `a late association cannot restore the report after No managed settings`() {
        val primary = network("office-a")
        val boot = bootWithCachedPackage(packagePayload(listOf(primary)))
        val wifi = boot.wifi
        boot.enableSdk()
        wifi.worker.runAll()
        wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
        wifi.expireNext(12_000L)
        boot.worker.runAll()
        wifi.worker.runAll()

        assertNotNull(boot.controller.resultSnapshot())
        val reported = mutableListOf<JSONObject?>()
        boot.controller.addStateListener { reported.add(boot.controller.resultSnapshot()) }
        boot.controller.receive(noPackagePayload(), isCurrent = { true })
        wifi.connectivity.update(20, primary.ssid)
        wifi.worker.runAll()
        boot.worker.runAll()
        wifi.worker.runAll()
        boot.worker.runAll()
        assertNull(boot.controller.resultSnapshot())
        assertEquals(listOf<JSONObject?>(null), reported)
        assertEquals("applied", boot.attempt()?.results?.getJSONObject("wifi")?.getString("status"))
        assertEquals(0, wifi.connectivity.openSessionCount)
    }

    @Test
    fun `No managed settings survives a reboot before or after the Wi-Fi worker records release`() {
        val preferred = network("office-a")
        val fallback = network("office-b")

        for (releaseRecordedBeforeRestart in listOf(false, true)) {
            val wifi = Harness()
            wifi.adapter.afterSelect = { selected ->
                if (selected == preferred) wifi.connectivity.update(70, selected.ssid)
            }
            val packages = PackageHarness(wifi)
            packages.receive(packagePayload(listOf(preferred, fallback)))
            wifi.worker.runAll()
            wifi.expireNext(2_000L)
            packages.worker.runAll()

            packages.receive(noPackagePayload())
            val removal = JSONObject(requireNotNull(packages.persistedPolicy))
            assertTrue(removal.isNull("package_id"))
            assertEquals(0, removal.getJSONObject("settings").length())
            if (releaseRecordedBeforeRestart) {
                wifi.worker.runAll()
                assertFalse(wifi.store.state.managedWifi)
                assertNotNull(packages.persistedPolicy)
            }

            val after = packages.restart(bootCount = 134)
            after.wifi.worker.runAll()
            after.worker.runAll()

            assertFalse(after.wifi.store.state.managedWifi)
            assertTrue(JSONObject(requireNotNull(after.persistedPolicy)).isNull("package_id"))
            assertEquals(preferred.ssid, after.wifi.connectivity.currentUsableSsid())
            assertEquals(1, after.wifi.adapter.applyCalls.size)
            assertEquals(0, after.scalarWrites.count)
            assertSame(JSONObject.NULL, after.controller.reportValue())
        }
    }

    @Test
    fun `an offline restart honors a saved release after a Wi-Fi state write failure`() {
        val preferred = network("office-a")
        val packages = PackageHarness()
        val wifi = packages.wifi
        packages.receive(packagePayload(listOf(preferred), prioritizeNetworks = false))
        wifi.worker.runAll()
        packages.worker.runAll()
        assertTrue(wifi.store.state.managedWifi)

        wifi.store.writeFailuresRemaining = 1
        packages.receive(noPackagePayload())
        wifi.worker.runAll()
        packages.worker.runAll()

        assertTrue(wifi.store.state.managedWifi)
        assertTrue(JSONObject(requireNotNull(packages.persistedPolicy)).isNull("package_id"))
        assertSame(JSONObject.NULL, packages.controller.reportValue())

        val restarted = packages.restart()
        restarted.wifi.worker.runAll()
        restarted.worker.runAll()

        assertFalse(restarted.wifi.store.state.managedWifi)
        assertEquals(1, restarted.wifi.adapter.applyCalls.size)
        assertEquals(0, restarted.scalarWrites.count)
        assertSame(JSONObject.NULL, restarted.controller.reportValue())
    }

    @Test
    fun `an unsaved release stops current Wi-Fi work and keeps the report until the release is durable`() {
        val preferred = network("office-a")
        val packages = PackageHarness()
        val wifi = packages.wifi
        packages.receive(packagePayload(listOf(preferred), prioritizeNetworks = false))
        wifi.worker.runAll()
        packages.worker.runAll()
        val cachedPackage = requireNotNull(packages.persistedPolicy)
        val report = requireNotNull(packages.controller.resultSnapshot())

        packages.policyWritesToFail = 2
        repeat(2) {
            packages.receive(noPackagePayload())
            wifi.worker.runAll()
            packages.worker.runAll()

            assertEquals(cachedPackage, packages.persistedPolicy)
            assertFalse(wifi.store.state.managedWifi)
            assertEquals(ConfigurationApplyStatus.RELEASE_UNSAVED, packages.controller.screenSnapshot()?.applyStatus)
            assertEquals(report.toString(), packages.controller.resultSnapshot()?.toString())
        }

        packages.receive(noPackagePayload())
        wifi.worker.runAll()
        packages.worker.runAll()
        assertTrue(JSONObject(requireNotNull(packages.persistedPolicy)).isNull("package_id"))
        assertNull(packages.controller.screenSnapshot()?.applyStatus)
        assertSame(JSONObject.NULL, packages.controller.reportValue())
    }

    @Test
    fun `a queued release followed by the same assignment starts a fresh attempt`() {
        val packages = PackageHarness()
        val policy = scalarPackagePayload()
        packages.receiveAndRunWorkers(policy)
        val previousWrites = packages.scalarWrites.count

        packages.controller.receive(noPackagePayload(), isCurrent = { true })
        packages.controller.receive(JSONObject(policy.toString()), isCurrent = { true })
        packages.worker.runAll()
        packages.wifi.worker.runAll()
        packages.worker.runAll()

        assertEquals(REVISION, packages.controller.screenSnapshot()?.version?.revision)
        assertEquals(previousWrites + 1, packages.scalarWrites.count)
        assertEquals("complete", packages.attempt()?.status)
        assertEquals("applied", packages.attempt()?.results?.getJSONObject("brightness")?.getString("status"))
        assertFalse(packages.wifi.store.state.managedWifi)
    }

    @Test
    fun `a failed assignment after release keeps the reset boundary for the returning revision`() {
        val packages = PackageHarness()
        val original = scalarPackagePayload()
        packages.receiveAndRunWorkers(original)
        val writesBeforeReturn = packages.scalarWrites.count

        packages.receive(noPackagePayload())
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        packages.policyWritesToFail = 1
        packages.receive(scalarPackagePayload().put("revision", REVISION_2))
        assertEquals("STORAGE_ERROR", packages.controller.resultSnapshot()?.getJSONObject("results")
            ?.getJSONObject("brightness")?.getString("reason"))

        packages.receiveAndRunWorkers(JSONObject(original.toString()))

        assertEquals(writesBeforeReturn + 1, packages.scalarWrites.count)
        assertEquals(ConfigurationVersion(PACKAGE_ID, REVISION), packages.attempt()?.version)
        assertEquals("complete", packages.attempt()?.status)
        assertEquals("applied", packages.attempt()?.results?.getJSONObject("brightness")?.getString("status"))
    }

    @Test
    fun `a failed first assignment after release keeps the reset boundary for a different package`() {
        val packages = PackageHarness()
        packages.receiveAndRunWorkers(scalarPackagePayload())
        packages.receive(noPackagePayload())
        packages.wifi.worker.runAll()
        packages.worker.runAll()

        packages.policyWritesToFail = 1
        packages.receive(scalarPackagePayload().put("revision", REVISION_2))
        val later = scalarPackagePayload()
            .put("package_id", "ffffffff-ffff-4fff-8fff-ffffffffffff")
            .put("revision", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
        packages.receiveAndRunWorkers(later)

        val journal = packages.journal()
        val latestVersion = ConfigurationVersion("ffffffff-ffff-4fff-8fff-ffffffffffff", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
        assertEquals(latestVersion, packages.attempt()?.version)
        assertEquals(latestVersion, journal.latest?.version)
        assertNull(journal.find(ConfigurationVersion(PACKAGE_ID, REVISION)))
    }

    @Test
    fun `an old release completion does not clear a failed first assignment`() {
        val packages = PackageHarness()
        packages.controller.receive(noPackagePayload(), isCurrent = { true })
        packages.worker.runAll()
        packages.policyWritesToFail = 1

        packages.controller.receive(scalarPackagePayload(), isCurrent = { true })
        packages.worker.runAll()
        val failed = checkNotNull(packages.controller.resultSnapshot())
        assertEquals(REVISION, packages.controller.screenSnapshot()?.version?.revision)
        assertEquals("STORAGE_ERROR", failed.getJSONObject("results").getJSONObject("brightness").getString("reason"))

        packages.wifi.worker.runAll()
        packages.worker.runAll()

        assertEquals(failed.toString(), packages.controller.resultSnapshot()?.toString())
        assertEquals(REVISION, packages.controller.screenSnapshot()?.version?.revision)
        assertEquals(ConfigurationApplyStatus.INCOMPLETE, packages.controller.screenSnapshot()?.applyStatus)
    }

    @Test
    fun `stale Wi-Fi completion keeps the new assignment storage error visible`() {
        val oldNetwork = network("old-office")
        val wifi = Harness()
        val packages = PackageHarness(wifi)
        packages.receive(packagePayload(listOf(oldNetwork)))
        wifi.worker.runAll()
        wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
        assertEquals(listOf(oldNetwork), wifi.adapter.selectCalls)
        wifi.connectivity.update(100, oldNetwork.ssid)

        packages.policyWritesToFail = 1
        val newPolicy = packagePayload(listOf(network("new-office")), revision = REVISION_2)
        packages.receive(newPolicy)
        val storageError = checkNotNull(packages.controller.resultSnapshot())
        assertEquals(REVISION_2, storageError.getString("revision"))
        assertEquals("STORAGE_ERROR", storageError.getJSONObject("results")
            .getJSONObject("brightness").getString("reason"))

        wifi.worker.runAll()
        packages.worker.runAll()

        val latestReport = checkNotNull(packages.controller.resultSnapshot())
        assertEquals(REVISION_2, latestReport.getString("revision"))
        assertEquals("STORAGE_ERROR", latestReport.getJSONObject("results")
            .getJSONObject("brightness").getString("reason"))
        assertEquals(REVISION_2, packages.controller.screenSnapshot()?.version?.revision)
    }

    @Test
    fun `stale map completion keeps the new assignment storage error visible`() {
        val deferredMapWorker = QueueExecutor()
        val packages = PackageHarness(deferredMapWorker = deferredMapWorker)
        packages.receive(mapPackagePayload())
        packages.policyWritesToFail = 1
        val newPolicy = scalarPackagePayload().put("revision", REVISION_2)
        packages.receive(newPolicy)
        val storageError = checkNotNull(packages.controller.resultSnapshot())
        assertEquals(REVISION_2, storageError.getString("revision"))
        assertEquals("STORAGE_ERROR", storageError.getJSONObject("results")
            .getJSONObject("brightness").getString("reason"))

        deferredMapWorker.runAll()
        packages.worker.runAll()

        val latestReport = checkNotNull(packages.controller.resultSnapshot())
        assertEquals(REVISION_2, latestReport.getString("revision"))
        assertEquals("STORAGE_ERROR", latestReport.getJSONObject("results")
            .getJSONObject("brightness").getString("reason"))
        assertEquals(REVISION_2, packages.controller.screenSnapshot()?.version?.revision)
    }

    @Test
    fun `a later assignment after a failed noninitial save preserves the old journal`() {
        val mutableFailures = mutableSetOf("brightness")
        val packages = PackageHarness(failedScalars = mutableFailures)
        val original = scalarPackagePayload()
        packages.receiveAndRunWorkers(original)
        packages.receiveAndRunWorkers(JSONObject(original.toString()).put("retry_id", RETRY_ID))
        mutableFailures.clear()

        packages.policyWritesToFail = 1
        val unsaved = scalarPackagePayload().put("package_id", PACKAGE_ID_2).put("revision", REVISION_2)
        packages.controller.receive(unsaved, isCurrent = { true })
        packages.worker.runAll()
        assertEquals("STORAGE_ERROR", packages.controller.resultSnapshot()?.getJSONObject("results")
            ?.getJSONObject("brightness")?.getString("reason"))

        packages.receiveAndRunWorkers(JSONObject(unsaved.toString()))
        assertTrue(packages.journal().find(ConfigurationVersion(PACKAGE_ID, REVISION))?.retryIds?.contains(RETRY_ID) == true)

        val latest = scalarPackagePayload().put("package_id", "ffffffff-ffff-4fff-8fff-ffffffffffff")
            .put("revision", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
        packages.receiveAndRunWorkers(latest)

        assertTrue(packages.journal().find(ConfigurationVersion(PACKAGE_ID, REVISION))?.retryIds?.contains(RETRY_ID) == true)
        assertEquals(ConfigurationVersion("ffffffff-ffff-4fff-8fff-ffffffffffff", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"),
            packages.attempt()?.version)
    }

    @Test
    fun `explicit Retry is applied once and duplicate retry id does not write again`() {
        val packages = PackageHarness(failedScalars = setOf("brightness"))
        val payload = scalarPackagePayload()
        val retryId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"

        packages.receive(payload)
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(1, packages.scalarWrites.count)
        assertTrue(requireNotNull(packages.attempt()).needsRetry)

        val retry = JSONObject(payload.toString()).put("retry_id", retryId)
        packages.receive(retry)
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(2, packages.scalarWrites.count)
        assertTrue(requireNotNull(packages.attempt()).retryIds.contains(retryId))

        packages.receive(JSONObject(retry.toString()))
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(2, packages.scalarWrites.count)
        assertTrue(requireNotNull(packages.attempt()).retryIds.contains(retryId))
    }

    @Test
    fun `Retry retains accepted IPD while headset Reapply sends it again`() {
        val packages = PackageHarness(failedScalars = setOf("brightness"))
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("ipd", 63.5) }
        packages.receiveAndRunWorkers(policy)
        assertTrue(packages.scalarWrites.calls.last().contains("ipd"))

        packages.receiveAndRunWorkers(JSONObject(policy.toString()).put("retry_id", RETRY_ID))
        assertFalse(packages.scalarWrites.calls.last().contains("ipd"))

        packages.controller.reapply(ConfigurationVersion(PACKAGE_ID, REVISION)) { assertTrue(it) }
        packages.worker.runAll()
        assertTrue(packages.scalarWrites.calls.last().contains("ipd"))
    }

    @Test
    fun `a failed assignment save cannot retain IPD from a superseded package`() {
        val packages = PackageHarness()
        val policyA = scalarPackagePayload().apply { getJSONObject("settings").put("ipd", 62.0) }
        packages.receiveAndRunWorkers(policyA)
        assertEquals(62.0, packages.scalarWrites.currentValues["ipd"])

        val policyB = scalarPackagePayload()
            .put("package_id", PACKAGE_ID_2)
            .put("revision", REVISION_2)
            .apply { getJSONObject("settings").put("ipd", 65.0) }
        packages.receiveAndRunWorkers(policyB)
        assertEquals(65.0, packages.scalarWrites.currentValues["ipd"])

        // Reuse the exact historical revision so the old journal.find(version)
        // implementation would incorrectly reuse A's earlier IPD success.
        val reassignedA = JSONObject(policyA.toString())
        packages.policyWritesToFail = 1
        packages.receive(reassignedA)
        assertEquals("STORAGE_ERROR", packages.controller.resultSnapshot()
            ?.getJSONObject("results")?.getJSONObject("brightness")?.getString("reason"))

        packages.receiveAndRunWorkers(reassignedA)

        assertEquals(62.0, (packages.scalarWrites.currentValues["ipd"] as Number).toDouble(), 0.0)
        val ipd = packages.attempt()?.results?.getJSONObject("ipd")
        assertEquals("applied", ipd?.getString("status"))
        assertEquals(62.0, ipd?.getDouble("value") ?: Double.NaN, 0.0)
    }

    @Test
    fun `a lost TobService interrupts the map and reconnect resumes without another delivery`() {
        for (reconnectBeforeCompletion in listOf(false, true)) {
            val mapWorker = QueueExecutor()
            val packages = PackageHarness(deferredMapWorker = mapWorker)
            packages.onMapDownload = {
                packages.controller.onSdkReady(false)
                packages.worker.runAll()
                if (reconnectBeforeCompletion) packages.enableSdk()
            }
            packages.receiveAndRunWorkers(mapPackagePayload())
            mapWorker.runAll()
            packages.worker.runAll()
            assertEquals(0, packages.mapImportCount)
            assertTrue(packages.scalarWrites.calls.isEmpty())
            if (!reconnectBeforeCompletion) {
                assertEquals("interrupted", packages.attempt()?.status)
                packages.enableSdk()
            }

            mapWorker.runAll()
            packages.worker.runAll()
            assertEquals(1, packages.mapDownloadCount)
            assertEquals(1, packages.mapImportCount)
            val completed = checkNotNull(packages.attempt())
            assertEquals("complete", completed.status)
            assertEquals("MAP_ACTIVE_VERIFIED", completed.results.getJSONObject("lbeMap").getString("reason"))
            assertEquals(60, completed.results.getJSONObject("brightness").getInt("value"))
        }
    }

    @Test
    fun `a new assignment replaces an SDK-interrupted map while waiting for reconnection`() {
        val mapWorker = QueueExecutor()
        val packages = PackageHarness(deferredMapWorker = mapWorker)
        packages.receiveAndRunWorkers(mapPackagePayload())
        packages.controller.onSdkReady(false)
        packages.worker.runAll()
        mapWorker.runAll()
        packages.worker.runAll()
        assertEquals("interrupted", packages.attempt()?.status)
        packages.receiveAndRunWorkers(scalarPackagePayload().put("revision", REVISION_2))
        packages.enableSdk()
        mapWorker.runAll()
        packages.worker.runAll()
        assertEquals(0, packages.mapImportCount)
        assertEquals(REVISION_2, packages.attempt()?.version?.revision)
        assertFalse(packages.attempt()!!.results.has("lbeMap"))
    }

    @Test
    fun `an interrupted explicit scalar reapply resumes without redelivery or duplicate writes`() {
        val packages = PackageHarness(installedHomeApps = mutableSetOf(HOME_APP))
        val policy = scalarPackagePayload().apply {
            getJSONObject("settings").put("ipd", 63.5).put("startupApp", HOME_APP)
        }
        packages.receiveAndRunWorkers(policy)
        assertEquals("complete", packages.attempt()?.status)

        packages.scalarDisconnectAfterKey = "startupApp"
        var reapplyStarted = false
        packages.controller.reapply(checkNotNull(packages.attempt()).version) { reapplyStarted = it }
        packages.worker.runAll()

        assertTrue(reapplyStarted)
        val interrupted = checkNotNull(packages.attempt())
        assertEquals("interrupted", interrupted.status)
        assertEquals("applied", interrupted.results.getJSONObject("brightness").getString("status"))
        assertEquals(60, interrupted.results.getJSONObject("brightness").getInt("value"))
        assertEquals("applied", interrupted.results.getJSONObject("ipd").getString("status"))
        assertEquals("ACCEPTED_UNVERIFIED", interrupted.results.getJSONObject("ipd").getString("reason"))
        assertFalse(interrupted.results.has("startupApp"))
        assertEquals(2, packages.scalarWrites.writeCount("brightness"))
        assertEquals(2, packages.scalarWrites.writeCount("ipd"))
        assertEquals(2, packages.scalarWrites.writeCount("startupApp"))
        assertTrue(packages.scalarWrites.overwriteModes.last())

        packages.enableSdk()

        val resumed = checkNotNull(packages.attempt())
        assertEquals("complete", resumed.status)
        assertEquals(60, resumed.results.getJSONObject("brightness").getInt("value"))
        assertEquals("ACCEPTED_UNVERIFIED", resumed.results.getJSONObject("ipd").getString("reason"))
        assertEquals("applied", resumed.results.getJSONObject("startupApp").getString("status"))
        assertEquals(2, packages.scalarWrites.writeCount("brightness"))
        assertEquals(2, packages.scalarWrites.writeCount("ipd"))
        assertEquals(3, packages.scalarWrites.writeCount("startupApp"))
        assertEquals(setOf("brightness"), packages.scalarWrites.previouslyWrittenCalls.last())
        assertTrue(packages.scalarWrites.overwriteModes.last())
        assertEquals(63.5, (packages.scalarWrites.currentValues["ipd"] as Number).toDouble(), 0.0)
    }

    @Test
    fun `rebind checks an unconfirmed overwrite and still writes the remaining settings`() {
        val packages = PackageHarness()
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("ipd", 64.0).put("startupApp", "") }
        packages.receiveAndRunWorkers(policy)
        packages.scalarDisconnectAfterKey = "brightness"
        // The SDK has not delivered its disconnected callback yet.
        packages.scalarWrites.onBindingLost = { packages.scalarDisconnectAfterKey = null }
        packages.controller.reapply(checkNotNull(packages.attempt()).version) { assertTrue(it) }
        packages.worker.runAll()
        assertFalse(checkNotNull(packages.attempt()).results.has("brightness"))
        assertEquals(2, packages.scalarWrites.writeCount("brightness"))
        assertEquals(1, packages.scalarWrites.writeCount("ipd"))

        packages.controller.onHomePackageChanged("")
        packages.controller.onSdkReady(true) { false }
        packages.worker.runAll()
        assertEquals("interrupted", packages.attempt()?.status)
        packages.enableSdk()
        assertEquals("complete", packages.attempt()?.status)
        assertEquals(2, packages.scalarWrites.writeCount("brightness"))
        assertEquals(2, packages.scalarWrites.writeCount("ipd"))
    }

    @Test
    fun `an interrupted scalar phase reuses the verified map after SDK rebind`() {
        val packages = PackageHarness()
        packages.scalarDisconnectAfterKey = "brightness"

        packages.receiveAndRunWorkers(mapPackagePayload())

        val interrupted = checkNotNull(packages.attempt())
        assertEquals("interrupted", interrupted.status)
        assertEquals("MAP_ACTIVE_VERIFIED", interrupted.results.getJSONObject("lbeMap").getString("reason"))
        assertEquals(1, packages.mapDownloadCount)
        assertEquals(1, packages.mapImportCount)

        packages.enableSdk()

        val resumed = checkNotNull(packages.attempt())
        assertEquals("complete", resumed.status)
        assertEquals("MAP_ACTIVE_VERIFIED", resumed.results.getJSONObject("lbeMap").getString("reason"))
        assertEquals(1, packages.mapDownloadCount)
        assertEquals(1, packages.mapImportCount)
        assertEquals(1, packages.scalarWrites.writeCount("brightness"))
    }

    @Test
    fun `a new Retry during scalar recovery also retries a failed map`() {
        val packages = PackageHarness()
        val policy = mapPackagePayload()
        packages.mapDownloadFailure = RetryableMapDownloadException("Temporary download failure")
        packages.scalarDisconnectAfterKey = "brightness"
        packages.receiveAndRunWorkers(policy)
        assertEquals("interrupted", packages.attempt()?.status)
        assertEquals("failed", packages.attempt()?.results?.getJSONObject("lbeMap")?.getString("status"))

        packages.mapDownloadFailure = null
        packages.receiveAndRunWorkers(JSONObject(policy.toString()).put("retry_id", RETRY_ID))
        packages.enableSdk()
        assertEquals("MAP_ACTIVE_VERIFIED", packages.attempt()?.results?.getJSONObject("lbeMap")?.getString("reason"))
        assertEquals(setOf(RETRY_ID), packages.attempt()?.retryIds)
        assertEquals(1, packages.scalarWrites.writeCount("brightness"))
    }

    @Test
    fun `a failed rebind claim keeps accepted IPD for the next Retry`() {
        val packages = PackageHarness()
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("ipd", 64.0).put("startupApp", "") }
        packages.scalarDisconnectAfterKey = "startupApp"
        packages.receiveAndRunWorkers(policy)
        packages.journalWriteToFail = packages.journalWriteCalls + 1
        packages.enableSdk()

        val results = checkNotNull(packages.controller.resultSnapshot()).getJSONObject("results")
        assertEquals("ACCEPTED_UNVERIFIED", results.getJSONObject("ipd").getString("reason"))
        assertEquals("STORAGE_ERROR", results.getJSONObject("startupApp").getString("reason"))
        packages.receiveAndRunWorkers(JSONObject(policy.toString()).put("retry_id", RETRY_ID))
        assertEquals("complete", packages.attempt()?.status)
        assertEquals(1, packages.scalarWrites.writeCount("ipd"))
    }

    @Test
    fun `release while a scalar batch waits for SDK rebind prevents automatic resume`() {
        val packages = PackageHarness(installedHomeApps = mutableSetOf(HOME_APP))
        val policy = scalarPackagePayload().apply {
            getJSONObject("settings").put("ipd", 63.5).put("startupApp", HOME_APP)
        }
        packages.scalarDisconnectAfterKey = "startupApp"
        packages.receiveAndRunWorkers(policy)
        val writesBeforeRelease = packages.scalarWrites.count
        assertEquals("interrupted", packages.attempt()?.status)

        packages.receive(noPackagePayload())
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        packages.enableSdk()

        assertEquals(writesBeforeRelease, packages.scalarWrites.count)
        assertNull(packages.controller.resultSnapshot())
        assertNull(packages.controller.screenSnapshot()?.version)
    }

    @Test
    fun `a replacement package supersedes an interrupted scalar batch before SDK rebind`() {
        val packages = PackageHarness(installedHomeApps = mutableSetOf(HOME_APP))
        val interruptedPolicy = scalarPackagePayload().apply {
            getJSONObject("settings").put("ipd", 63.5).put("startupApp", HOME_APP)
        }
        packages.scalarDisconnectAfterKey = "startupApp"
        packages.receiveAndRunWorkers(interruptedPolicy)

        val replacement = scalarPackagePayload().apply {
            put("package_id", PACKAGE_ID_2)
            put("revision", REVISION_2)
            getJSONObject("settings").put("brightness", 72)
        }
        packages.receiveAndRunWorkers(replacement)
        packages.enableSdk()

        assertEquals(ConfigurationVersion(PACKAGE_ID_2, REVISION_2), packages.attempt()?.version)
        assertEquals(72, packages.attempt()?.results?.getJSONObject("brightness")?.getInt("value"))
        assertEquals(2, packages.scalarWrites.writeCount("brightness"))
        assertEquals(1, packages.scalarWrites.writeCount("ipd"))
        assertEquals(1, packages.scalarWrites.writeCount("startupApp"))
    }

    @Test
    fun `a Retry joining the initial delivery before SDK readiness claims one automatic apply`() {
        val packages = PackageHarness(deferSdk = true)
        val policy = scalarPackagePayload()
        packages.receiveAndRunWorkers(policy)
        packages.receiveAndRunWorkers(JSONObject(policy.toString()).put("retry_id", RETRY_ID))
        assertEquals(0, packages.scalarWrites.count)
        packages.enableSdk()
        assertEquals(1, packages.scalarWrites.count)
        assertEquals(setOf(RETRY_ID), packages.attempt()?.retryIds)
    }

    @Test
    fun `a consumed Retry cannot suppress a pending automatic return to an earlier revision`() {
        val packages = PackageHarness(failedScalars = setOf("brightness"))
        val first = scalarPackagePayload()
        val oldRetry = JSONObject(first.toString()).put("retry_id", RETRY_ID)
        packages.receiveAndRunWorkers(first)
        packages.receiveAndRunWorkers(oldRetry)
        packages.receiveAndRunWorkers(JSONObject(first.toString()).put("package_id", PACKAGE_ID_2))
        packages.controller.onSdkReady(false)
        packages.worker.runAll()
        packages.receiveAndRunWorkers(first)
        packages.receiveAndRunWorkers(oldRetry)
        assertEquals(3, packages.scalarWrites.count)
        packages.enableSdk()
        assertEquals(4, packages.scalarWrites.count)
        assertEquals(PACKAGE_ID, packages.attempt()?.version?.packageId)
    }

    @Test
    fun `IPD acceptance carries across adjacent revisions and packages but resets on reboot`() {
        val packages = PackageHarness()
        val policy = scalarPackagePayload().apply { getJSONObject("settings").put("ipd", 63.5) }
        packages.receiveAndRunWorkers(policy)
        packages.receiveAndRunWorkers(JSONObject(policy.toString()).put("revision", REVISION_2))
        packages.receiveAndRunWorkers(JSONObject(policy.toString()).put("package_id", PACKAGE_ID_2))
        assertEquals(1, packages.scalarWrites.calls.count { "ipd" in it })
        assertEquals("ACCEPTED_UNVERIFIED", packages.attempt()?.results?.getJSONObject("ipd")?.getString("reason"))
        val restarted = packages.restart()
        restarted.wifi.worker.runAll()
        restarted.worker.runAll()
        assertTrue(restarted.scalarWrites.calls.any { "ipd" in it })
    }

    @Test
    fun `invalid map data and an unconfirmed LBE enable report the step that failed`() {
        val malformed = PackageHarness()
        val policy = mapPackagePayload().apply { getJSONObject("settings").put("lbeMap", JSONObject()) }
        malformed.receiveAndRunWorkers(policy)
        assertEquals("INVALID_VALUE", malformed.attempt()?.results?.getJSONObject("lbeMap")?.getString("reason"))
        assertEquals(0, malformed.mapDownloadCount)
        val modeFailed = PackageHarness(failedScalars = setOf("lbeMode"))
        modeFailed.receiveAndRunWorkers(mapPackagePayload())
        assertEquals(1, modeFailed.mapImportCount)
        val results = checkNotNull(modeFailed.attempt()).results
        assertEquals("MAP_MODE_NOT_APPLIED", results.getJSONObject("lbeMap").getString("reason"))
        assertEquals("UPDATE_FAILED", results.getJSONObject("lbeMode").getString("reason"))
    }

    @Test
    fun `map application resolves a new SDK writer after download and import`() {
        val packages = PackageHarness()
        packages.onMapDownload = { packages.scalarGeneration++ }

        packages.receiveAndRunWorkers(mapPackagePayload())

        assertEquals("applied", packages.attempt()?.results?.getJSONObject("lbeMode")?.getString("status"))
        assertEquals(true, packages.scalarWrites.currentValues["lbeMode"])
        assertEquals(60, packages.scalarWrites.currentValues["brightness"])
        assertEquals("MAP_ACTIVE_VERIFIED", packages.attempt()?.results?.getJSONObject("lbeMap")?.getString("reason"))
    }

    @Test
    fun `manual Reapply rewrites Wi-Fi after a transient map download failure`() {
        val wifi = Harness()
        val packages = PackageHarness(wifi)
        val preferred = network("office-a")
        wifi.adapter.afterSelect = { selected -> wifi.connectivity.update(70, selected.ssid) }
        val policy = mapPackagePayload().apply {
            getJSONObject("settings").put("wifi", settings(listOf(preferred), prioritizeNetworks = false))
        }
        packages.mapDownloadFailure = RetryableMapDownloadException("Temporary download failure")
        packages.receiveAndRunWorkers(policy)
        assertTrue(checkNotNull(packages.attempt()).retryMapOnDelivery)
        assertEquals("applied", packages.attempt()?.results?.getJSONObject("wifi")?.getString("status"))
        val wifiWrites = wifi.adapter.applyCalls.size

        packages.controller.reapply(ConfigurationVersion(PACKAGE_ID, REVISION)) { assertTrue(it) }
        packages.worker.runAll()
        wifi.worker.runAll()
        packages.worker.runAll()

        assertEquals(wifiWrites + 1, wifi.adapter.applyCalls.size)
    }

    @Test
    fun `saved Wi-Fi skips same boot Retry and is written again on the next OS boot`() {
        val primary = network("office-a")
        val wifi = Harness(initialNetworks = listOf(primary), initialWifi = listOf(observation(10, primary.ssid)))
        wifi.adapter.afterDisconnect = { wifi.connectivity.loseAll() }
        wifi.adapter.afterSelect = { wifi.connectivity.update(11, it.ssid) }
        val packages = PackageHarness(wifi)
        val payload = packagePayload(listOf(primary))
        packages.receive(payload)
        wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals("SAVED", packages.attempt()?.results?.getJSONObject("wifi")?.getString("reason"))

        val sameBoot = packages.restart(bootCount = 133)
        sameBoot.receive(JSONObject(payload.toString()).put("retry_id", RETRY_ID))
        sameBoot.wifi.worker.runAll()
        sameBoot.worker.runAll()
        assertEquals(0, sameBoot.scalarWrites.count)
        assertEquals(1, wifi.adapter.applyCalls.size)
        assertEquals(0, wifi.adapter.disconnectCalls)
        assertEquals("SAVED", sameBoot.attempt()?.results?.getJSONObject("wifi")?.getString("reason"))

        val nextBoot = sameBoot.restart(bootCount = 134)
        nextBoot.wifi.adapter.afterDisconnect = { nextBoot.wifi.connectivity.loseAll() }
        nextBoot.wifi.adapter.afterSelect = { nextBoot.wifi.connectivity.update(91, it.ssid) }
        nextBoot.wifi.worker.runAll()
        nextBoot.worker.runAll()
        assertEquals(2, wifi.adapter.applyCalls.size)
        assertEquals("applied", nextBoot.attempt()?.results?.getJSONObject("wifi")?.getString("status"))
    }

    @Test
    fun `switching to Android selection rewrites the auto join settings`() {
        val primary = network("office-a")
        val wifi = Harness(initialNetworks = listOf(primary), initialWifi = listOf(observation(10, primary.ssid)))
        wifi.adapter.afterDisconnect = { wifi.connectivity.loseAll() }
        wifi.adapter.afterSelect = { wifi.connectivity.update(11, it.ssid) }
        val packages = PackageHarness(wifi)
        packages.receive(packagePayload(listOf(primary)))
        wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals("SAVED", packages.attempt()?.results?.getJSONObject("wifi")?.getString("reason"))

        packages.receive(packagePayload(listOf(primary), revision = REVISION_2, prioritizeNetworks = false))
        wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals("SAVED", packages.attempt()?.results?.getJSONObject("wifi")?.getString("reason"))
        assertEquals(2, wifi.adapter.applyCalls.size)
        assertEquals(0, wifi.adapter.disconnectCalls)
    }

    @Test
    fun `Retry for another setting keeps saved Wi-Fi through a journal write failure`() {
        val primary = network("office-a")
        val wifi = Harness(initialNetworks = listOf(primary), initialWifi = listOf(observation(10, primary.ssid)))
        wifi.adapter.afterDisconnect = { wifi.connectivity.loseAll() }
        wifi.adapter.afterSelect = { wifi.connectivity.update(11, it.ssid) }
        val failedScalars = mutableSetOf("brightness")
        val packages = PackageHarness(wifi, failedScalars = failedScalars)
        val payload = packagePayload(listOf(primary))
        packages.receive(payload)
        wifi.worker.runAll()
        packages.worker.runAll()

        packages.journalWriteToFail = packages.journalWriteCalls + 1
        packages.receive(JSONObject(payload.toString()).put("retry_id", RETRY_ID))
        wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals("interrupted", packages.controller.resultSnapshot()?.getString("status"))
        assertEquals("SAVED", packages.controller.resultSnapshot()?.getJSONObject("results")
            ?.getJSONObject("wifi")?.getString("reason"))

        failedScalars.clear()
        packages.receive(JSONObject(payload.toString()).put("retry_id", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"))
        wifi.worker.runAll()
        packages.worker.runAll()
        val results = requireNotNull(packages.attempt()).results
        assertEquals(2, packages.scalarWrites.count)
        assertEquals("applied", results.getJSONObject("brightness").getString("status"))
        assertEquals("SAVED", results.getJSONObject("wifi").getString("reason"))
        assertEquals(1, wifi.adapter.applyCalls.size)
        assertEquals(0, wifi.adapter.disconnectCalls)
    }

    @Test
    fun `cached package Reapply writes scalar and Wi-Fi settings while offline`() {
        val preferred = network("office-a")
        val fallback = network("office-b")
        val wifi = Harness()
        wifi.adapter.afterDisconnect = { wifi.connectivity.loseAll() }
        wifi.adapter.afterSelect = { selected ->
            if (selected == preferred) wifi.connectivity.update(80L + wifi.adapter.selectCalls.size, selected.ssid)
        }
        val packages = PackageHarness(wifi)
        val policy = packagePayload(listOf(preferred, fallback))
        packages.receive(policy)
        wifi.worker.runAll()
        wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
        packages.worker.runAll()
        assertEquals("complete", packages.attempt()?.status)

        wifi.connectivity.loseAll()
        val writeCount = packages.scalarWrites.count
        val profileWriteCount = wifi.adapter.applyCalls.size
        val selectCount = wifi.adapter.selectCalls.size
        var started: Boolean? = null
        packages.controller.reapply(ConfigurationVersion(PACKAGE_ID, REVISION)) { started = it }
        packages.worker.runAll()
        wifi.worker.runAll()
        wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
        packages.worker.runAll()

        assertEquals(true, started)
        assertEquals(writeCount + 1, packages.scalarWrites.count)
        assertEquals(listOf(false, true), packages.scalarWrites.overwriteModes)
        assertEquals(profileWriteCount + 1, wifi.adapter.applyCalls.size)
        assertEquals(selectCount + 1, wifi.adapter.selectCalls.size)
        assertEquals("office-a", wifi.connectivity.currentUsableSsid())
        assertEquals("complete", packages.attempt()?.status)
    }

    @Test
    fun `unreadable Wi-Fi state reports STORAGE_ERROR and Reapply retries it`() {
        val wifi = Harness(failStoreRead = true)
        val packages = PackageHarness(wifi)
        val version = ConfigurationVersion(PACKAGE_ID, REVISION)

        packages.receive(packagePayload(listOf(network("office-a")), prioritizeNetworks = false))
        wifi.worker.runAll()
        packages.worker.runAll()

        val attempt = requireNotNull(packages.controller.resultSnapshot())
        assertEquals("interrupted", attempt.getString("status"))
        val results = attempt.getJSONObject("results")
        assertEquals("applied", results.getJSONObject("brightness").getString("status"))
        assertEquals("STORAGE_ERROR", results.getJSONObject("wifi").getString("reason"))
        assertTrue(requireNotNull(packages.controller.screenSnapshot()).canReapply)

        var started: Boolean? = null
        packages.controller.reapply(version) { started = it }
        packages.worker.runAll()
        wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals(true, started)
        assertEquals(2, packages.scalarWrites.count)
        assertEquals("interrupted", packages.attempt()?.status)
        assertEquals(
            "STORAGE_ERROR",
            packages.attempt()?.results?.getJSONObject("wifi")?.getString("reason"),
        )
        assertTrue(wifi.adapter.applyCalls.isEmpty())

        wifi.store.failRead = false
        started = null
        packages.controller.reapply(version) { started = it }
        packages.worker.runAll()
        wifi.worker.runAll()
        packages.worker.runAll()

        assertEquals(true, started)
        assertEquals(3, packages.scalarWrites.count)
        assertEquals("complete", packages.attempt()?.status)
        assertEquals("applied", packages.attempt()?.results?.getJSONObject("wifi")?.getString("status"))
        assertEquals(1, wifi.adapter.applyCalls.size)
    }

    @Test
    fun `journal claim and checkpoint failures report STORAGE_ERROR and recover on Retry`() {
        val preferred = network("office-a")
        val policy = packagePayload(listOf(preferred))

        for (failedWrite in 2..3) {
            val packages = PackageHarness()
            packages.wifi.adapter.afterSelect = { selected ->
                packages.wifi.connectivity.update(90, selected.ssid)
            }
            packages.journalWriteToFail = failedWrite
            packages.receive(policy)

            packages.wifi.worker.runAll()
            packages.worker.runAll()
            assertTrue(packages.wifi.controller.canAcceptPolicy())

            assertEquals(0, packages.wifi.adapter.applyCalls.size)
            assertEquals(if (failedWrite == 2) 0 else 1, packages.scalarWrites.count)
            val failed = requireNotNull(packages.controller.resultSnapshot())
            assertEquals("interrupted", failed.getString("status"))
            assertEquals("failed", failed.getJSONObject("results").getJSONObject("wifi").getString("status"))
            assertEquals("STORAGE_ERROR", failed.getJSONObject("results").getJSONObject("wifi").getString("reason"))

            val recovery = JSONObject(policy.toString()).put("retry_id", "ffffffff-ffff-4fff-8fff-ffffffffffff")
            packages.receive(recovery)
            packages.wifi.worker.runAll()
            packages.wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
            packages.worker.runAll()

            assertEquals("complete", packages.attempt()?.status)
            assertEquals("applied", packages.attempt()?.results?.getJSONObject("wifi")?.getString("status"))
            assertEquals(1, packages.wifi.adapter.applyCalls.size)
        }
    }

    @Test
    fun `stale Wi-Fi completion after release and reassignment cannot restore the old journal entry`() {
        val oldNetwork = network("old-office")
        val newNetwork = network("new-office")
        val wifi = Harness()
        wifi.adapter.afterDisconnect = { wifi.connectivity.loseAll() }
        val packages = PackageHarness(wifi)
        val oldPolicy = packagePayload(listOf(oldNetwork))
        val newPolicy = packagePayload(listOf(newNetwork), revision = REVISION_2, packageId = PACKAGE_ID_2)

        packages.receive(oldPolicy)
        wifi.worker.runAll()
        wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
        assertEquals(listOf(oldNetwork), wifi.adapter.selectCalls)
        // Queue old A's connection proof for the Wi-Fi worker to process after B is assigned.
        wifi.connectivity.update(100, oldNetwork.ssid)

        packages.receive(noPackagePayload())
        packages.receive(newPolicy)
        wifi.adapter.afterSelect = { selected ->
            if (selected == newNetwork) wifi.connectivity.update(101, selected.ssid)
        }
        wifi.worker.runAll()
        packages.worker.runAll()
        wifi.worker.runAll()
        packages.worker.runAll()

        val journal = packages.journal()
        assertNull(journal.find(ConfigurationVersion(PACKAGE_ID, REVISION)))
        assertEquals(ConfigurationVersion(PACKAGE_ID_2, REVISION_2), journal.latest?.version)
        assertEquals("complete", journal.latest?.status)
        assertEquals("new-office", wifi.connectivity.currentUsableSsid())
    }

    @Test
    fun `an uncached removal cannot clear a newer assignment when its release finishes`() {
        val preferred = network("office-a")
        val packages = PackageHarness(failedScalars = setOf("brightness"))
        val wifi = packages.wifi
        wifi.adapter.afterSelect = { selected -> wifi.connectivity.update(70, selected.ssid) }

        packages.policyWritesToFail = 1
        packages.receive(noPackagePayload())
        packages.receive(packagePayload(listOf(preferred)))
        val cachedPackage = requireNotNull(packages.persistedPolicy)
        wifi.worker.runAll()
        wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
        packages.worker.runAll()

        assertEquals(cachedPackage, packages.persistedPolicy)
        assertTrue(wifi.store.state.managedWifi)
        assertEquals(REVISION, packages.controller.resultSnapshot()?.optString("revision"))
    }

    @Test
    fun `Retry proceeds when assignment caching failed before any journal attempt`() {
        val packages = PackageHarness(failedScalars = setOf("brightness"))
        val previous = scalarPackagePayload()
        packages.receive(previous)
        packages.wifi.worker.runAll()
        packages.worker.runAll()
        assertEquals("complete", packages.attempt()?.status)

        val policy = packagePayload(listOf(network("office-a")), packageId = PACKAGE_ID_2, revision = REVISION_2)
        packages.policyWritesToFail = 1

        packages.receive(policy)
        assertNull(packages.journal().find(ConfigurationVersion(PACKAGE_ID_2, REVISION_2)))

        packages.wifi.adapter.afterSelect = { selected ->
            packages.wifi.connectivity.update(103, selected.ssid)
        }
        packages.receive(JSONObject(policy.toString()).put("retry_id", RETRY_ID))
        packages.wifi.worker.runAll()
        packages.wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
        packages.worker.runAll()

        assertEquals("complete", packages.attempt()?.status)
        assertEquals("applied", packages.attempt()?.results?.getJSONObject("wifi")?.getString("status"))
        assertTrue(checkNotNull(packages.attempt()).retryIds.contains(RETRY_ID))
    }

    @Test
    fun `Retry reapplies a returning assignment after its cache write failed`() {
        val packages = PackageHarness()
        val first = scalarPackagePayload()
        val second = JSONObject()
            .put("package_id", PACKAGE_ID_2)
            .put("revision", REVISION_2)
            .put("settings", JSONObject().put("brightness", 35))
        packages.scalarWrites.failNext = true
        packages.receiveAndRunWorkers(first)
        val oldRetryId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
        val oldRetry = JSONObject(first.toString()).put("retry_id", oldRetryId)
        packages.receiveAndRunWorkers(oldRetry)
        assertEquals(60, packages.scalarWrites.currentValues["brightness"])
        packages.receiveAndRunWorkers(second)
        assertEquals(35, packages.scalarWrites.currentValues["brightness"])

        packages.policyWritesToFail = 1
        packages.receiveAndRunWorkers(first)
        assertEquals("interrupted", packages.controller.resultSnapshot()?.getString("status"))
        packages.receiveAndRunWorkers(oldRetry)
        assertEquals("interrupted", packages.controller.resultSnapshot()?.getString("status"))
        assertEquals(35, packages.scalarWrites.currentValues["brightness"])

        val retry = JSONObject(first.toString()).put("retry_id", RETRY_ID)
        packages.receiveAndRunWorkers(retry)
        assertEquals(60, packages.scalarWrites.currentValues["brightness"])
        assertEquals(ConfigurationVersion(PACKAGE_ID, REVISION), packages.attempt()?.version)
        assertEquals(setOf(oldRetryId, RETRY_ID), packages.attempt()?.retryIds)

        packages.receiveAndRunWorkers(retry)
        assertEquals(4, packages.scalarWrites.count)
    }

    @Test
    fun `returning to a saved package reuses it when the intervening policy never applied`() {
        val networkA = network("office-a")
        val networkB = network("office-b")
        val policyA = packagePayload(listOf(networkA))
        val policyB = packagePayload(listOf(networkB), packageId = PACKAGE_ID_2, revision = REVISION_2)
        val wifi = Harness()
        val packages = PackageHarness(wifi)

        packages.receive(policyA)
        wifi.worker.runAll()
        wifi.expireNext(WIFI_PRIOR_CONNECTION_OBSERVATION_MS)
        assertEquals(listOf(listOf(networkA)), wifi.adapter.applyCalls)
        assertTrue(!wifi.controller.canAcceptPolicy())

        packages.receive(policyB)
        packages.receive(policyA)
        // A repeated full snapshot must preserve the saved result.
        packages.receive(policyA)
        wifi.connectivity.update(101, networkA.ssid)
        wifi.worker.runAll()
        packages.worker.runAll()
        wifi.worker.runAll()
        packages.worker.runAll()

        assertEquals(1, wifi.adapter.applyCalls.size)
        assertEquals(ConfigurationVersion(PACKAGE_ID, REVISION), packages.journal().latest?.version)
        assertEquals("complete", packages.attempt()?.status)
    }

    private data class AppliedNotice(val bootReapply: Boolean, val isCurrent: () -> Boolean)

    private fun ConfigurationPackageController.resultSnapshot(): JSONObject? = reportValue() as? JSONObject

    private fun newPackageStore(file: File, encoded: String): ConfigurationPackageStore {
        file.writeText(encoded)
        return ConfigurationPackageStore(
            file,
            syncDirectory = {},
        )
    }

    private class PackageHarness(
        val wifi: Harness = Harness(),
        var encodedJournal: String? = null,
        initialPolicy: String? = null,
        private val bootCount: Int = 133,
        deferSdk: Boolean = false,
        failedScalars: Set<String> = emptySet(),
        var journalReadFailuresRemaining: Int = 0,
        private val packageStore: ConfigurationPackageStore? = null,
        val installedHomeApps: MutableSet<String> = mutableSetOf(),
        val disabledHomeApps: MutableSet<String> = mutableSetOf(),
        private val deferredMapWorker: QueueExecutor? = null,
        private val boundary: TemporaryPlayBoundary? = null,
    ) {
        val worker = QueueExecutor()
        val scalarWrites = ScalarWrites(failedScalars, installedHomeApps, disabledHomeApps)
        val appliedNotices = mutableListOf<AppliedNotice>()
        var mapDownloadCount = 0
        var mapImportCount = 0
        var scalarGeneration = 0
        val cancelledLbeMapVersions = mutableListOf<ConfigurationVersion?>()
        var mapDownloadFailure: java.io.IOException? = null
        var mapImportResult = LbeMapImportResult.ACCEPTED
        var cachedMapPath: String? = null
        var activeMapPath: String? = null
        var importChangesActiveMap = true
        val verifiedLbeMapDescriptors = mutableListOf<LbeMapDescriptor>()
        var safetyZoneEnabled = false
        var turnSafetyZoneOffOnImport = false
        var safetySetup: ((() -> Boolean) -> JSONObject)? = null
        var safetyReadFailure: Exception? = null
        var safetyEnableCount = 0
        var safetyWriteCount = 0
        var safetyReadCount = 0
        val lbeEvents = mutableListOf<String>()
        val mapQueries = mutableListOf<String>()
        var mapComparisonCode: Int? = null
        var onMapQuery: (() -> Unit)? = null
        var onMapDownload: ((LbeMapTransfer?) -> Unit)? = null
        var onBoundary: ((Boolean, String, () -> Boolean) -> JSONObject)? = null
        var persistedPolicy: String? = initialPolicy
            private set
        var policyWritesToFail = 0
        var journalWriteToFail = 0
        var journalWriteCalls = 0
            private set
        var scalarDisconnectAfterKey: String? = null
        val controller = ConfigurationPackageController(
            ConfigurationPackageDependencies(
                worker = worker,
                bootCount = bootCount,
                readJournal = {
                    if (journalReadFailuresRemaining > 0) {
                        journalReadFailuresRemaining--
                        throw IllegalStateException("temporary journal read failure")
                    }
                    if (packageStore == null) encodedJournal else packageStore.read().journal
                },
                writeJournal = {
                    journalWriteCalls++
                    if (journalWriteCalls == journalWriteToFail) {
                        false
                    } else {
                        packageStore?.save(packageStore.read().copy(journal = it))
                        encodedJournal = it
                        true
                    }
                },
                readLastPolicy = {
                    if (packageStore == null) persistedPolicy else packageStore.read().lastPolicy
                },
                writePolicy = { lastPolicy, journal ->
                    val journalChanged = journal != null && journal != encodedJournal
                    if (journalChanged) journalWriteCalls++
                    val journalSaved = !journalChanged || journalWriteCalls != journalWriteToFail
                    val policySaved = if (policyWritesToFail > 0) {
                        policyWritesToFail--
                        false
                    } else true
                    if (journalSaved && policySaved) {
                        packageStore?.savePolicy(lastPolicy, journal)
                        persistedPolicy = lastPolicy
                        if (journal != null) encodedJournal = journal
                        true
                    } else {
                        false
                    }
                },
                scalarWriter = {
                    val generation = scalarGeneration
                    { values, overwrite, previouslyWritten ->
                        if (generation == scalarGeneration) {
                            scalarWrites.apply(values, overwrite, previouslyWritten, scalarDisconnectAfterKey)
                        } else {
                            throw ScalarBindingLost(JSONObject(), previouslyWritten,
                                IllegalStateException("The SDK binding is no longer current"))
                        }
                    }
                },
                homeAppEnabled = { packageName ->
                    when {
                        packageName in disabledHomeApps -> false
                        packageName in installedHomeApps -> true
                        else -> null
                    }
                },
                onApplied = { bootReapply, isCurrent -> appliedNotices += AppliedNotice(bootReapply, isCurrent) },
                lbeMapWorker = deferredMapWorker ?: worker,
                acquireLbeMap = { descriptor, transfer, _, isCurrent ->
                    lbeEvents += "acquire-map"
                    val path = File("/tmp/${descriptor.sha256}.zip")
                    if (path.absolutePath == cachedMapPath) {
                        LbeMapAcquisition(path, verifiedCacheHit = true)
                    } else if (transfer == null) {
                        throw RetryableMapDownloadException("Map transfer awaits a live policy")
                    } else {
                        mapDownloadCount++
                        onMapDownload?.invoke(transfer)
                        if (!isCurrent()) throw StaleConfigurationException()
                        mapDownloadFailure?.let { throw it }
                        cachedMapPath = path.absolutePath
                        LbeMapAcquisition(path, verifiedCacheHit = false)
                    }
                },
                importLbeMap = { path ->
                    mapImportCount++
                    lbeEvents += "import-map"
                    if (mapImportResult == LbeMapImportResult.ACCEPTED && importChangesActiveMap) activeMapPath = path
                    if (turnSafetyZoneOffOnImport) safetyZoneEnabled = false
                    mapImportResult
                },
                onLbeMapActiveVerified = { verifiedLbeMapDescriptors += it },
                activeLbeMap = { path ->
                    lbeEvents += "active-map"
                    inspectActiveLbeMap({ scalarWrites.currentValues["lbeMode"] == true }) {
                        mapQueries += path
                        onMapQuery?.invoke()
                        mapComparisonCode ?: if (activeMapPath == path) 0 else 1
                    }
                },
                enableLbeSafetyZone = { isCurrent ->
                    safetyEnableCount++
                    lbeEvents += "enable-safety"
                    check(isCurrent())
                    val requested = safetySetup?.invoke(isCurrent)
                    if (requested != null) {
                        if (requested.optString("status") == "applied" && requested.opt("value") == true && !safetyZoneEnabled) {
                            safetyWriteCount++
                            safetyZoneEnabled = true
                        }
                        JSONObject(requested.toString())
                    } else {
                        if (!safetyZoneEnabled) safetyWriteCount++
                        safetyZoneEnabled = true
                        settingOutcome("applied", true)
                    }
                },
                readLbeSafetyZone = {
                    safetyReadCount++
                    lbeEvents += "read-safety"
                    safetyReadFailure?.let { throw it }
                    safetyZoneEnabled
                },
                cancelLbeMapTransfer = { keepVersion -> cancelledLbeMapVersions += keepVersion },
                applyTemporaryBoundary = { version, target, path, write, current, pending ->
                    check(current())
                    boundary?.apply(version, bootCount, target, path, write, current, pending)
                        ?: checkNotNull(onBoundary)(target, path, pending)
                },
                restorePendingBoundary = { version, boot ->
                    boundary?.restorePendingRestart(version, boot) ?: settingOutcome("failed", reason = "STORAGE_ERROR")
                },
            ),
            wifi.controller,
        )

        init {
            scalarWrites.onBindingLost = {
                scalarDisconnectAfterKey = null
                scalarGeneration++
                controller.onSdkReady(false)
            }
            if (!deferSdk) enableSdk()
        }

        fun enableSdk() {
            scalarGeneration++
            controller.onSdkReady(true)
            worker.runAll()
        }

        fun receive(payload: JSONObject) {
            controller.receive(payload, supportsApply = true, isCurrent = { true })
            worker.runAll()
        }

        fun receiveAndRunWorkers(payload: JSONObject) {
            receive(payload)
            wifi.worker.runAll()
            worker.runAll()
        }

        fun restart(
            bootCount: Int = this.bootCount + 1,
            deferSdk: Boolean = false,
        ): PackageHarness {
            val restoredState = WifiSettingsCodec.decode(WifiSettingsCodec.encode(wifi.store.state))
            val connected = wifi.connectivity.currentUsableSsid()
            val restartedWifi = Harness(
                initialState = restoredState,
                initialNetworks = wifi.adapter.currentProfiles,
                initialWifi = connected?.let { listOf(observation(90, it)) }.orEmpty(),
                sharedAdapter = wifi.adapter,
            )
            val restarted = PackageHarness(
                wifi = restartedWifi,
                encodedJournal = encodedJournal,
                initialPolicy = persistedPolicy,
                bootCount = bootCount,
                deferSdk = deferSdk,
                failedScalars = scalarWrites.failedKeys,
                packageStore = packageStore,
                installedHomeApps = installedHomeApps,
                disabledHomeApps = disabledHomeApps,
                boundary = boundary,
            )
            restarted.mapDownloadCount = mapDownloadCount
            restarted.mapImportCount = mapImportCount
            restarted.mapDownloadFailure = mapDownloadFailure
            restarted.mapImportResult = mapImportResult
            restarted.cachedMapPath = cachedMapPath
            restarted.activeMapPath = activeMapPath
            restarted.scalarWrites.currentValues.putAll(scalarWrites.currentValues.filterKeys { it == "lbeMode" })
            return restarted
        }

        fun attempt(): ConfigurationAttempt? = encodedJournal?.let(ConfigurationJournal::restore)?.latest

        fun journal(): ConfigurationJournal = encodedJournal?.let(ConfigurationJournal::restore)
            ?: ConfigurationJournal()
    }

    private class ScalarWrites(
        val failedKeys: Set<String>,
        private val installedHomeApps: Set<String>,
        private val disabledHomeApps: Set<String>,
    ) {
        var count = 0
            private set
        var failNext = false
        val calls = mutableListOf<Set<String>>()
        val previouslyWrittenCalls = mutableListOf<Set<String>>()
        val overwriteModes = mutableListOf<Boolean>()
        val currentValues = mutableMapOf<String, Any>()
        val mutations = mutableListOf<Set<String>>()
        var onBindingLost: (() -> Unit)? = null

        fun apply(
            values: JSONObject,
            overwrite: Boolean,
            previouslyWritten: Set<String> = emptySet(),
            disconnectAfterKey: String? = null,
        ): JSONObject {
            count++
            if (failNext) {
                failNext = false
                throw IllegalStateException("scalar writer failed during application")
            }
            val keys = values.keys().asSequence().sortedBy { key ->
                when (key) {
                    "ipd" -> 1
                    "startupApp" -> 2
                    else -> 0
                }
            }.toList()
            calls.add(keys.toSet())
            previouslyWrittenCalls.add(previouslyWritten)
            overwriteModes.add(overwrite)
            val changed = mutableSetOf<String>()
            mutations.add(changed)
            val results = JSONObject()
            val attempted = mutableSetOf<String>()
            for (key in keys) {
                val target = values.get(key)
                val outcome = if (key in failedKeys) settingOutcome("failed", reason = "UPDATE_FAILED")
                    else if (key == "startupApp") applyPicoLauncher(values.opt(key) as? String, { packageName ->
                        when {
                            packageName in disabledHomeApps -> false
                            packageName in installedHomeApps -> true
                            else -> null
                        }
                    }) { packageName ->
                        currentValues[key] = packageName.orEmpty()
                        changed.add(key)
                        0
                    }
                    else {
                        if (key == "ipd" || (overwrite && key != "lbeMode" && key !in previouslyWritten) || currentValues[key] != target) {
                            currentValues[key] = target
                            changed.add(key)
                        }
                        settingOutcome("applied", currentValues.getValue(key), "ACCEPTED_UNVERIFIED".takeIf { key == "ipd" })
                    }
                if (key in changed && key != "ipd" && key != "startupApp") attempted.add(key)
                if (key == disconnectAfterKey) {
                    onBindingLost?.invoke()
                    throw ScalarBindingLost(results, attempted, IllegalStateException("TobService binder disconnected"))
                }
                results.put(key, outcome)
            }
            return results
        }

        fun writeCount(key: String): Int = mutations.count { key in it }
    }

    companion object {
        private const val RETRY_ID = "11111111-1111-4111-8111-111111111111"
        private const val REVISION_2 = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        private const val PACKAGE_ID = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        private const val PACKAGE_ID_2 = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        private const val HOME_APP = "com.example.home"
        private const val DEVICE_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

        private fun bootWithCachedPackage(
            policy: JSONObject,
            initialWifi: Harness = Harness(),
            failedScalars: Set<String> = emptySet(),
        ): PackageHarness {
            val before = PackageHarness(initialWifi, deferSdk = true, failedScalars = failedScalars)
            before.receive(policy)
            return before.restart(bootCount = 134, deferSdk = true)
        }

        private fun packagePayload(
            networks: List<WifiNetworkProfile>,
            revision: String = REVISION,
            packageId: String = PACKAGE_ID,
            prioritizeNetworks: Boolean = true,
        ) = JSONObject()
            .put("package_id", packageId)
            .put("revision", revision)
            .put("settings", JSONObject().put("brightness", 60)
                .put("wifi", settings(networks, prioritizeNetworks = prioritizeNetworks)))

        private fun scalarPackagePayload() = JSONObject()
            .put("package_id", PACKAGE_ID)
            .put("revision", REVISION)
            .put("settings", JSONObject().put("brightness", 60))

        private fun mapPackagePayload() = scalarPackagePayload()
            .put("settings", JSONObject().put("brightness", 60).put("securityZone", true).put("lbeMode", true).put("lbeMap", mapDescriptor()))
            .put("lbe_map_download", "/api/lbe-maps/${"a".repeat(64)}/download?device_id=$DEVICE_ID&revision=$REVISION")
            .put("lbe_map_token", "test-token")

        private fun mapDescriptor() = JSONObject()
            .put("sha256", "a".repeat(64))
            .put("name", "test-map.zip")
            .put("size", 100L)

        private fun noPackagePayload() = JSONObject()
            .put("package_id", JSONObject.NULL)
            .put("revision", JSONObject.NULL)
            .put("settings", JSONObject())
    }
}
