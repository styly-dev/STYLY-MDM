package com.styly.mdmclient

import java.io.File
import java.io.IOException
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TemporaryPlayBoundaryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `a matching value is consumed without a write and later drift is not repaired`() {
        val harness = Harness(boundary = true)

        val first = harness.apply(target = true)
        harness.device.boundary = false
        val replay = harness.apply(target = true, boot = 2)

        assertEquals("applied", first.optString("status"))
        assertEquals("failed", replay.optString("status"))
        assertEquals("BOUNDARY_READBACK_MISMATCH", replay.optString("reason"))
        assertEquals(0, harness.device.writeCalls)
    }

    @Test
    fun `checkpoint failure releases the reservation for a retry`() {
        val harness = Harness(boundary = false)
        var checkpointCalls = 0

        val first = harness.apply(target = true) {
            checkpointCalls += 1
            false
        }
        assertEquals("failed", first.optString("status"))
        assertEquals("BOUNDARY_RETRY_REQUIRED", first.optString("reason"))
        assertNull(harness.fakeStore.record(VERSION))
        assertEquals(0, harness.device.writeCalls)

        val retry = harness.apply(target = true) { checkpointCalls += 1; true }

        assertEquals("waiting", retry.optString("status"))
        assertEquals(2, checkpointCalls)
        assertEquals(1, harness.device.writeCalls)
    }

    @Test
    fun `map becoming inactive at the final check allows a later retry`() {
        val harness = Harness(boundary = false)
        harness.device.mapResults += listOf(
            ActiveLbeMap.MATCH,
            ActiveLbeMap.MATCH,
            ActiveLbeMap.MATCH,
            ActiveLbeMap.MATCH,
            ActiveLbeMap.MODE_OFF,
        )

        val result = harness.apply(target = true)

        assertEquals("failed", result.optString("status"))
        assertEquals("BOUNDARY_RETRY_REQUIRED", result.optString("reason"))
        assertNull(harness.fakeStore.record(VERSION))
        assertEquals(0, harness.device.writeCalls)

        assertEquals("waiting", harness.apply(target = true).optString("status"))
        assertEquals(1, harness.device.writeCalls)
    }

    @Test
    fun `failed rollback leaves the saved setter intent protected`() {
        val harness = Harness(boundary = false)
        harness.device.mapResults += listOf(
            ActiveLbeMap.MATCH,
            ActiveLbeMap.MATCH,
            ActiveLbeMap.MATCH,
            ActiveLbeMap.MATCH,
            ActiveLbeMap.UNKNOWN,
        )
        harness.fakeStore.failOnWriteCall = 3

        val result = harness.apply(target = true)
        val retry = harness.apply(target = true)

        assertEquals("STORAGE_ERROR", result.optString("reason"))
        assertEquals("WRITE_FAILED", retry.optString("reason"))
        assertEquals(0, harness.fakeStore.record(VERSION)?.setterBoot)
        assertEquals(0, harness.device.writeCalls)
    }

    @Test
    fun `setter intent is saved after checkpoint and a returned setter waits until a new boot`() {
        val harness = Harness(boundary = false)
        harness.onWrite = {
            val record = harness.fakeStore.record(VERSION)
            assertEquals(0, record?.setterBoot)
            assertEquals(false, record?.setterReturned)
        }

        val result = harness.apply(target = true) {
            val record = harness.fakeStore.record(VERSION)
            assertNull(record?.setterBoot)
            true
        }
        val sameBoot = harness.apply(target = true)
        harness.device.boundary = true
        val newBoot = harness.apply(target = true, boot = 1)

        assertEquals("waiting", result.optString("status"))
        assertEquals("BOUNDARY_RESTART_PENDING", result.optString("reason"))
        assertEquals("waiting", sameBoot.optString("status"))
        assertTrue(sameBoot.getBoolean("value"))
        assertEquals("applied", newBoot.optString("status"))
        assertEquals(1, harness.device.writeCalls)
    }

    @Test
    fun `readback mismatch after reboot fails without repeating the SDK write`() {
        val harness = Harness(boundary = false)

        val first = harness.apply(target = true)
        val afterReboot = harness.apply(target = true, boot = 1)

        assertEquals("waiting", first.optString("status"))
        assertEquals("failed", afterReboot.optString("status"))
        assertEquals("BOUNDARY_READBACK_MISMATCH", afterReboot.optString("reason"))
        assertEquals(1, harness.device.writeCalls)
    }

    @Test
    fun `setter failure and completion persistence failure cannot cause a same boot retry`() {
        val thrownSetter = Harness(boundary = false).apply {
            device.failWrite = true
        }
        val failed = thrownSetter.apply(target = true)
        val failedReplay = thrownSetter.apply(target = true)

        assertEquals("WRITE_FAILED", failed.optString("reason"))
        assertEquals("WRITE_FAILED", failedReplay.optString("reason"))
        assertEquals(1, thrownSetter.device.writeCalls)

        val completionSaveFailure = Harness(boundary = false).apply {
            fakeStore.failOnWriteCall = 3
        }
        val storageFailure = completionSaveFailure.apply(target = true)
        val storageFailureReplay = completionSaveFailure.apply(target = true)

        assertEquals("STORAGE_ERROR", storageFailure.optString("reason"))
        assertEquals("WRITE_FAILED", storageFailureReplay.optString("reason"))
        assertEquals(1, completionSaveFailure.device.writeCalls)
    }

    @Test
    fun `different and unknown active maps fail closed`() {
        for (map in listOf(ActiveLbeMap.MODE_OFF, ActiveLbeMap.DIFFERENT, ActiveLbeMap.UNKNOWN)) {
            val harness = Harness(boundary = false).apply { device.mapResult = map }

            val result = harness.apply(target = true)

            assertEquals("failed", result.optString("status"))
            assertEquals("BOUNDARY_MAP_REQUIRED", result.optString("reason"))
            assertEquals(0, harness.device.readCalls)
            assertEquals(0, harness.device.writeCalls)
        }
    }

    @Test
    fun `corrupt ledger and filesystem read errors are not treated as an empty ledger`() {
        val corruptFile = File(temporaryFolder.newFolder("corrupt-ledger"), "state.json")
        val corruptContents = "{not-json"
        corruptFile.writeText(corruptContents)
        val corruptStore = TemporaryPlayBoundaryFileStore(corruptFile) {}
        val harness = Harness(boundary = false, storeOverride = corruptStore)

        val corruptResult = harness.apply(target = true)

        assertEquals("failed", corruptResult.optString("status"))
        assertEquals("STORAGE_ERROR", corruptResult.optString("reason"))
        assertEquals(corruptContents, corruptFile.readText())
        assertEquals(0, harness.device.writeCalls)

        val directoryAtFilePath = File(temporaryFolder.newFolder("directory-ledger"), "state.json")
        assertTrue(directoryAtFilePath.mkdir())
        val unreadableStore = TemporaryPlayBoundaryFileStore(directoryAtFilePath) {}
        assertThrows(IOException::class.java) { unreadableStore.read() }
    }

    @Test
    fun `a value matching at the checkpoint consumes the reservation without calling the setter`() {
        val harness = Harness(boundary = false)
        val result = harness.apply(target = true) {
            harness.device.boundary = true
            true
        }
        assertEquals("applied", result.optString("status"))
        harness.device.boundary = false
        val retry = harness.apply(target = true, write = BoundaryWrite.CONFIRMED_RETRY)
        assertEquals("BOUNDARY_READBACK_MISMATCH", retry.optString("reason"))
        assertEquals(0, harness.device.writeCalls)
    }

    @Test
    fun `an interrupted reservation requires confirmation even on a fresh assignment`() {
        val harness = Harness(boundary = false)
        assertThrows(AssertionError::class.java) {
            harness.apply(target = true) { throw AssertionError("Simulated process death") }
        }
        assertEquals("BOUNDARY_RETRY_REQUIRED", harness.apply(target = true).optString("reason"))
        assertEquals(0, harness.device.writeCalls)
        val retry = harness.apply(target = true, write = BoundaryWrite.CONFIRMED_RETRY)
        assertEquals("waiting", retry.optString("status"))
        assertEquals(1, harness.device.writeCalls)
    }

    @Test
    fun `unsupported ledger schema is rejected`() {
        val file = File(temporaryFolder.newFolder("unsupported-ledger"), "state.json")
        file.writeText("""{"schema":1,"revisions":{}}""")

        assertThrows(JSONException::class.java) {
            TemporaryPlayBoundaryFileStore(file) {}.read()
        }
    }

    @Test
    fun `older revisions remain consumed after another revision is applied`() {
        val harness = Harness(boundary = false)
        val revisionB = ConfigurationVersion(PACKAGE_ID, REVISION_B)

        val aFirst = harness.apply(target = true)
        val b = harness.apply(version = revisionB, target = false)
        val aReplay = harness.apply(target = true)
        harness.device.boundary = false
        val aAfterReboot = harness.apply(target = true, boot = 1)

        assertEquals("waiting", aFirst.optString("status"))
        assertEquals("applied", b.optString("status"))
        assertEquals("waiting", aReplay.optString("status"))
        assertEquals("failed", aAfterReboot.optString("status"))
        assertEquals("BOUNDARY_READBACK_MISMATCH", aAfterReboot.optString("reason"))
        assertEquals(1, harness.device.writeCalls)
    }

    private class Harness(
        boundary: Boolean,
        storeOverride: TemporaryPlayBoundaryStore? = null,
    ) {
        val fakeStore = FakeStore()
        private val store: TemporaryPlayBoundaryStore = storeOverride ?: fakeStore
        val device = FakeDevice(boundary)
        private val controller = TemporaryPlayBoundary(store, device)
        var onWrite: (() -> Unit)? = null

        init {
            device.beforeWrite = { onWrite?.invoke() }
        }

        fun apply(
            version: ConfigurationVersion = VERSION,
            boot: Int = 0,
            target: Boolean,
            write: BoundaryWrite = BoundaryWrite.FIRST_ASSIGNMENT,
            checkpoint: () -> Boolean = { true },
        ) = controller.apply(version, boot, target, MAP_PATH, write, { true }, checkpoint)
    }

    private class FakeStore : TemporaryPlayBoundaryStore {
        private var ledger: TemporaryPlayBoundaryLedger? = null
        var writeCalls = 0
        var failOnWriteCall: Int? = null

        override fun read(): TemporaryPlayBoundaryLedger? = ledger

        override fun write(ledger: TemporaryPlayBoundaryLedger) {
            writeCalls += 1
            if (writeCalls == failOnWriteCall) throw IOException("simulated storage failure")
            this.ledger = ledger
        }

        fun record(version: ConfigurationVersion): TemporaryPlayBoundaryRecord? =
            ledger?.revisions?.get("${version.packageId}:${version.revision}")
    }

    private class FakeDevice(boundary: Boolean) : TemporaryPlayBoundaryDevice {
        var boundary = boundary
        var mapResult = ActiveLbeMap.MATCH
        val mapResults = mutableListOf<ActiveLbeMap>()
        var readCalls = 0
        var writeCalls = 0
        var failWrite = false
        var beforeWrite: (() -> Unit)? = null

        override fun activeMap(path: String): ActiveLbeMap {
            assertEquals(MAP_PATH, path)
            return if (mapResults.isEmpty()) mapResult else mapResults.removeAt(0)
        }

        override fun readBoundary(): Boolean {
            readCalls += 1
            return boundary
        }

        override fun writeBoundary(target: Boolean) {
            writeCalls += 1
            beforeWrite?.invoke()
            if (failWrite) throw IllegalStateException("simulated SDK failure")
        }
    }

    private companion object {
        const val PACKAGE_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        const val REVISION_A = "11111111-1111-4111-8111-111111111111"
        const val REVISION_B = "22222222-2222-4222-8222-222222222222"
        const val MAP_PATH = "/maps/package-map.zip"
        val VERSION = ConfigurationVersion(PACKAGE_ID, REVISION_A)
    }
}
