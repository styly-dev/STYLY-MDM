package com.styly.mdmclient

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantAdbTest {
    @Test
    fun acceptsOnlyPermissionGrantCommands() {
        assertTrue(GrantAdb.supportsCommand("pm grant --user 0 com.example.app android.permission.CAMERA"))
        assertTrue(GrantAdb.supportsCommand("appops set --user 0 com.example.app MANAGE_EXTERNAL_STORAGE allow"))
        assertFalse(GrantAdb.supportsCommand("appops set com.example.app SYSTEM_ALERT_WINDOW allow"))
        assertFalse(GrantAdb.supportsCommand("pm grant --user 0 com.example.app android.permission.CAMERA; reboot"))
        assertFalse(GrantAdb.supportsCommand("shell,v2:pm grant --user 0 com.example.app android.permission.CAMERA"))
        assertFalse(GrantAdb.supportsCommand("pm install /sdcard/app.apk"))
        assertFalse(GrantAdb.supportsCommand("appops set com.example.app SYSTEM_ALERT_WINDOW ignore"))
        assertTrue(GrantAdb.supportsCommand("appops get --user 0 com.example.app MANAGE_EXTERNAL_STORAGE"))
    }

    @Test
    fun parsesShellV2SubpacketsAcrossFrameBoundaries() {
        val parser = GrantAdb.ShellV2Response()
        val stdout = byteArrayOf(1, 3, 0, 0, 0, 'o'.code.toByte(), 'k'.code.toByte(), '\n'.code.toByte())
        val exit = byteArrayOf(3, 1, 0, 0, 0, 0)
        assertTrue(parser.feed(stdout.copyOfRange(0, 2)) == null)
        assertTrue(parser.feed(stdout.copyOfRange(2, 6)) == null)
        parser.feed(stdout.copyOfRange(6, stdout.size))
        assertTrue(parser.feed(exit.copyOfRange(0, 3)) == null)
        assertTrue(parser.feed(exit.copyOfRange(3, exit.size)) == 0)
        assertTrue(parser.stdout() == "ok\n")
    }
}
