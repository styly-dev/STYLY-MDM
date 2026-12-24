package com.styly.mdmclient

import android.content.pm.PackageInfo
import android.content.pm.PermissionInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class InstallPermissionsTest {
    private val pkg = "com.example.test"
    private val op = "MANAGE_EXTERNAL_STORAGE"
    private val camera = GrantRequest("android.permission.CAMERA", GrantKind.PM)
    private val mic = GrantRequest("android.permission.RECORD_AUDIO", GrantKind.PM)
    private val files = GrantRequest("android.permission.$op", GrantKind.APP_OP, op)
    private val internet = GrantRequest("android.permission.INTERNET", GrantKind.UNSUPPORTED)
    private val meta = GrantRequest("com.oculus.permission.HAND_TRACKING", GrantKind.UNDEFINED)
    private val getFiles = "appops get --user 0 $pkg $op"

    @Test fun classifyFromPlatformMetadata() {
        fun classify(name: String, base: Int = PermissionInfo.PROTECTION_SIGNATURE, flags: Int = 0, op: String? = null) =
            InstallPermissions.classify("android.permission.$name", base, flags, op)
        val appOp = PermissionInfo.PROTECTION_FLAG_APPOP
        val development = PermissionInfo.PROTECTION_FLAG_DEVELOPMENT
        assertEquals(camera, classify("CAMERA", PermissionInfo.PROTECTION_DANGEROUS, op = "android:camera"))
        assertEquals(GrantKind.PM, classify("DUMP", flags = development).kind)
        assertEquals(files, classify(op, flags = appOp, op = "android:manage_external_storage"))
        // Both flags are set on these two. The app operation decides access.
        assertEquals("SYSTEM_ALERT_WINDOW",
            classify("SYSTEM_ALERT_WINDOW", flags = appOp or development, op = "android:system_alert_window").op)
        assertEquals("GET_USAGE_STATS", classify("PACKAGE_USAGE_STATS", flags = appOp or development).op)
        assertEquals(internet, classify("INTERNET", PermissionInfo.PROTECTION_NORMAL))
        assertEquals(GrantKind.UNSUPPORTED, classify("INSTALL_PACKAGES").kind)
    }

    @Test fun grantIsReadFromTheStoredFlag() {
        val names = arrayOf(camera.name, mic.name)
        val flags = intArrayOf(0, PackageInfo.REQUESTED_PERMISSION_GRANTED)
        assertFalse(InstallPermissions.isGranted(camera.name, names, flags))
        assertTrue(InstallPermissions.isGranted(mic.name, names, flags))
        assertFalse(InstallPermissions.isGranted(files.name, names, flags))
    }

    @Test fun newerInstallOfTheSameAppStopsOlderGrants() {
        val first = InstallPermissions.beginInstall(pkg)
        val other = InstallPermissions.beginInstall("com.example.other")
        assertTrue(first())
        val second = InstallPermissions.beginInstall(pkg)
        assertFalse(first())
        assertTrue(second())
        assertTrue(other())
    }

    @Test fun updateGrantsOnlyMissingAccess() {
        val granted = mutableSetOf<String>()
        var mode = "default"
        val commands = mutableListOf<String>()
        fun install(vararg requests: GrantRequest) =
            InstallPermissions.apply(pkg, requests.toList(), granted::contains) { command ->
                assertTrue(command, GrantAdb.supportsCommand(command))
                commands += command
                when {
                    command == getFiles -> return@apply "$op: $mode; time=10"
                    command.startsWith("pm grant") -> granted += command.substringAfterLast(' ')
                    else -> mode = "allow"
                }
                ""
            }
        assertEquals(PermissionResult("verified", "2 verified, 1 not applicable"), install(camera, internet, files))
        commands.clear()
        assertEquals("verified", install(camera, files, mic).status)
        assertEquals(listOf(getFiles, "pm grant --user 0 $pkg ${mic.name}"), commands)
    }

    @Test fun oneFailureKeepsItsReasonAndDoesNotStopTheRest() {
        val background = GrantRequest("android.permission.ACCESS_BACKGROUND_LOCATION", GrantKind.PM)
        val attempts = mutableListOf<String>()
        val unmapped = GrantRequest("android.permission.TEST", GrantKind.APP_OP)
        val result = InstallPermissions.apply(pkg, listOf(background, unmapped, camera, mic), { it == mic.name }) {
            attempts += it.substringAfterLast('.')
            if (it.endsWith("CAMERA")) "SecurityException: restricted\n" else ""
        }
        assertEquals(listOf("CAMERA", "ACCESS_BACKGROUND_LOCATION"), attempts)
        assertEquals(PermissionResult("incomplete", "1 verified, 0 not applicable; TEST: No known app operation; " +
            "CAMERA: SecurityException: restricted; ACCESS_BACKGROUND_LOCATION: Grant not confirmed"), result)
    }

    @Test fun specialAccessThatStaysDeniedIsIncomplete() {
        val result = InstallPermissions.apply(pkg, listOf(files), { false }) {
            if (it == getFiles) "$op: ignore" else "Error: not allowed"
        }
        assertEquals(PermissionResult("incomplete",
            "0 verified, 0 not applicable; MANAGE_EXTERNAL_STORAGE: Error: not allowed"), result)
    }

    @Test fun closedPortStopsAndNamesEveryUncheckedPermission() {
        var calls = 0
        val result = InstallPermissions.apply(pkg, listOf(camera, mic, files), { false }) {
            calls++
            throw IOException("port closed")
        }
        assertEquals(1, calls)
        assertEquals(PermissionResult("incomplete", "0 verified, 0 not applicable; CAMERA: port closed; " +
            "2 not checked: RECORD_AUDIO, MANAGE_EXTERNAL_STORAGE"), result)
    }

    @Test fun undefinedPermissionsAreNamedWithoutFailing() {
        val result = InstallPermissions.apply(pkg, listOf(meta, camera), { true }) { throw AssertionError(it) }
        assertEquals(PermissionResult("verified", "1 verified, 0 not applicable; " +
            "Not defined on this headset: com.oculus.permission.HAND_TRACKING"), result)
    }

    @Test fun explicitUidModeWinsAndIsRepairedAtTheSameScope() {
        val commands = mutableListOf<String>()
        var mode = "ignore"
        val result = InstallPermissions.apply(pkg, listOf(files), { false }) { command ->
            commands += command
            if (command != getFiles) mode = "allow"
            "Uid mode: $op: $mode\n$op: allow"
        }
        assertEquals("verified", result.status)
        assertEquals(listOf(getFiles, "appops set --user 0 --uid $pkg $op allow", getFiles), commands)
        assertTrue(InstallPermissions.appOpAllowed("Uid mode: $op: allow\n$op: ignore", op))
        assertFalse(InstallPermissions.appOpAllowed("OTHER: allow", op))
    }
}
