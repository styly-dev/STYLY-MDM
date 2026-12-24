package com.styly.mdmclient

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantAdbTest {
    @Test
    fun acceptsOnlyPermissionGrantCommands() {
        listOf(
            "pm grant --user 0 com.example.app android.permission.CAMERA",
            "appops get --user 0 com.example.app MANAGE_EXTERNAL_STORAGE",
            "appops set --user 0 com.example.app MANAGE_EXTERNAL_STORAGE allow",
            "appops set --user 0 --uid com.example.app MANAGE_EXTERNAL_STORAGE allow"
        ).forEach { assertTrue(it, GrantAdb.supportsCommand(it)) }
        listOf(
            "pm grant --user 0 com.example.app android.permission.CAMERA; reboot",
            "pm grant --user 0 com.example.app android.permission.CAMERA\nreboot",
            "pm grant --user 0 com.example.app \$(reboot)",
            "pm install /sdcard/app.apk",
            "appops set --user 0 com.example.app SYSTEM_ALERT_WINDOW ignore"
        ).forEach {
            assertFalse(it, GrantAdb.supportsCommand(it))
            assertThrows(IllegalArgumentException::class.java) { GrantAdb.run(it) }
        }
    }
}
