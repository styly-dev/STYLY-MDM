package com.styly.mdmclient

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class InstallPermissionsTest {
    private val pkg = "com.example.test"
    private val camera = GrantRequest("android.permission.CAMERA", GrantKind.PM)
    private val mic = GrantRequest("android.permission.RECORD_AUDIO", GrantKind.PM)
    private val files = GrantRequest("android.permission.MANAGE_EXTERNAL_STORAGE",
        GrantKind.APP_OP, "MANAGE_EXTERNAL_STORAGE")

    @Test fun classifyFromPlatformMetadata() {
        fun classify(name: String, base: Int = 2, flags: Int = 0, op: String? = null) =
            InstallPermissions.classify("android.permission.$name", base, flags, op, 34)
        assertEquals(camera, classify("CAMERA", PermissionInfo.PROTECTION_DANGEROUS))
        assertEquals(GrantKind.PM, classify("DUMP", flags = PermissionInfo.PROTECTION_FLAG_DEVELOPMENT).kind)
        assertEquals(files, classify("MANAGE_EXTERNAL_STORAGE"))
        assertEquals("GET_USAGE_STATS", classify("PACKAGE_USAGE_STATS").op)
        assertEquals("TEST_OP", classify("TEST", flags = PermissionInfo.PROTECTION_FLAG_APPOP, op = "android:test_op").op)
        assertEquals(GrantKind.UNKNOWN, classify("TEST", flags = PermissionInfo.PROTECTION_FLAG_APPOP).kind)
        assertEquals(GrantKind.UNSUPPORTED, classify("INTERNET", PermissionInfo.PROTECTION_NORMAL).kind)
        assertEquals(GrantKind.UNSUPPORTED, classify("INSTALL_PACKAGES").kind)
    }

    @Test fun installAndUpdateOnlyGrantMissingAccess() {
        val granted = mutableSetOf<String>()
        var mode = "default"
        val commands = mutableListOf<String>()
        fun install(requests: List<GrantRequest>) =
            InstallPermissions.apply(pkg, requests, granted::contains) { command ->
                commands.add(command)
                when (command) {
                    "appops get --user 0 $pkg MANAGE_EXTERNAL_STORAGE" -> "MANAGE_EXTERNAL_STORAGE: $mode; time=10"
                    "appops set --user 0 $pkg MANAGE_EXTERNAL_STORAGE allow" -> { mode = "allow"; "" }
                    "pm grant --user 0 $pkg ${camera.name}", "pm grant --user 0 $pkg ${mic.name}" -> {
                        granted.add(command.substringAfterLast(' '))
                        ""
                    }
                    else -> error(command)
                }
            }
        assertEquals("complete", install(listOf(camera, files)).status)
        assertEquals(4, commands.size)
        commands.clear()
        assertEquals("complete", install(listOf(camera, files, mic)).status)
        assertEquals(listOf("appops get --user 0 $pkg MANAGE_EXTERNAL_STORAGE",
            "pm grant --user 0 $pkg ${mic.name}"), commands)
    }

    @Test fun orderedGrantsContinueAfterIndividualFailures() {
        val attempts = mutableListOf<String>()
        val requests = listOf("ACCESS_BACKGROUND_LOCATION", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION")
            .map { GrantRequest("android.permission.$it", GrantKind.PM) }
        val result = InstallPermissions.apply(pkg, requests, { false }) {
            attempts.add(it.substringAfterLast('.'))
            if (attempts.size == 1) error("restricted")
            ""
        }
        assertEquals(listOf("ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION", "ACCESS_BACKGROUND_LOCATION"), attempts)
        assertEquals("incomplete", result.status)
        assertTrue(result.detail.contains("restricted"))
        assertTrue(result.detail.contains("ACCESS_BACKGROUND_LOCATION: Grant not confirmed"))
    }

    @Test fun successfulExitWithFailedReadbackIsIncomplete() {
        val result = InstallPermissions.apply(pkg, listOf(camera, mic, files), { it == camera.name }) { "" }
        assertEquals("incomplete", result.status)
        assertTrue(result.detail.contains("1 verified"))
        assertTrue(result.detail.contains("RECORD_AUDIO"))
        assertTrue(result.detail.contains("MANAGE_EXTERNAL_STORAGE"))
        assertFalse(InstallPermissions.appOpAllowed("Uid mode: TEST: ignore\nTEST: allow", "TEST"))
        assertFalse(InstallPermissions.appOpAllowed("OTHER: allow", "TEST"))
    }

    @Test fun closedPortOnlyAffectsItsOwnDevice() {
        var calls = 0
        val results = (1..100).map { device ->
            InstallPermissions.apply(pkg, listOf(camera, mic), { device > 5 }) {
                calls++
                throw IOException("Wireless ADB unavailable")
            }
        }
        assertEquals(5, calls)
        assertEquals(95, results.count { it.status == "complete" })
        assertEquals(5, results.count { it.status == "incomplete" && "Wireless ADB" in it.detail })
    }

    @Test fun unknownAndMalformedRequestsNeverRunCommands() {
        val result = InstallPermissions.apply(pkg, listOf(camera.copy(name = "a;id"),
            files.copy(op = "X;id"), mic.copy(kind = GrantKind.UNKNOWN)), { false }) { throw AssertionError(it) }
        assertEquals("incomplete", result.status)
        assertTrue("eligibility unknown" in result.detail)
        assertThrows(IllegalArgumentException::class.java) {
            InstallPermissions.apply("x;id", listOf(camera), { false }) { throw AssertionError(it) }
        }
    }

    @Test fun notificationGrantRequiresBothStoredAndEffectivePermission() {
        val flag = PackageInfo.REQUESTED_PERMISSION_GRANTED
        assertFalse(InstallPermissions.grantConfirmed(0, PackageManager.PERMISSION_GRANTED))
        assertFalse(InstallPermissions.grantConfirmed(flag, PackageManager.PERMISSION_DENIED))
        assertTrue(InstallPermissions.grantConfirmed(flag, PackageManager.PERMISSION_GRANTED))
    }

    @Test fun explicitUidModeWinsAndIsRepairedAtTheSameScope() {
        val op = "MANAGE_EXTERNAL_STORAGE"
        val get = "appops get --user 0 $pkg $op"
        val set = "appops set --user 0 --uid $pkg $op allow"
        val commands = mutableListOf<String>()
        var mode = "ignore"
        fun run() = InstallPermissions.apply(pkg, listOf(files), { false }) { command ->
            assertTrue(GrantAdb.supportsCommand(command))
            commands.add(command)
            when (command) {
                get -> "Uid mode: $op: $mode\n$op: allow"
                set -> { mode = "allow"; "" }
                else -> error(command)
            }
        }
        assertEquals("complete", run().status)
        assertEquals(listOf(get, set, get), commands)
        assertTrue(InstallPermissions.appOpAllowed("Uid mode: $op: allow\n$op: ignore", op))
        commands.clear()
        assertEquals("complete", run().status)
        assertEquals(listOf(get), commands)
    }
}
