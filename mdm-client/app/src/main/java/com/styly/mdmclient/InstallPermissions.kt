package com.styly.mdmclient

import android.app.AppOpsManager
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.Process
import android.os.UserHandle
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class PermissionResult(val status: String, val detail: String) {
    companion object {
        fun incomplete(reason: String) = PermissionResult("incomplete", reason.take(1000))
    }
}

internal enum class GrantKind { PM, APP_OP, UNSUPPORTED, UNKNOWN }
internal data class GrantRequest(val name: String, val kind: GrantKind, val op: String? = null)

/** Only fixed commands and validated identifiers can reach the local shell. */
internal object InstallPermissions {
    private val identifier = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)*")
    private val operation = Regex("[A-Z][A-Z0-9_]*")

    fun afterInstall(
        pm: PackageManager,
        target: String,
        version: Long,
        expectedHash: String,
        hash: (File) -> String,
        active: () -> Boolean
    ): PermissionResult {
        check(expectedHash.isNotBlank()) { "Missing APK hash. Upload the APK through Quick Install." }
        check(Process.myUserHandle() == UserHandle.getUserHandleForUid(0)) {
            "Permission grants require the primary Android user"
        }
        val info = pm.getPackageInfo(target, PackageManager.GET_PERMISSIONS)
        val app = checkNotNull(info.applicationInfo) { "Installed app not visible" }
        check(info.longVersionCode == version && hash(File(app.sourceDir)).equals(expectedHash, true)) {
            "Installed APK does not match the distribution"
        }
        check(info.sharedUserId == null) { "Shared UID could affect other apps" }
        val requests = info.requestedPermissions.orEmpty().distinct().map { name ->
            try {
                val permission = pm.getPermissionInfo(name, 0)
                classify(name, permission.protection, permission.protectionFlags,
                    AppOpsManager.permissionToOp(name), Build.VERSION.SDK_INT)
            } catch (_: PackageManager.NameNotFoundException) {
                GrantRequest(name, GrantKind.UNKNOWN)
            }
        }
        // Package paths change on replacement. Stop before issuing another command
        // if this installation has been superseded or the service was destroyed.
        fun ensureCurrent() {
            if (!active()) throw IOException("Service stopped")
            val current = pm.getApplicationInfo(target, 0)
            if (current.uid != app.uid || current.sourceDir != app.sourceDir) {
                throw IOException("App replaced during grants")
            }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        val result = apply(target, requests, { pm.checkPermission(it, target) == PackageManager.PERMISSION_GRANTED }) {
            ensureCurrent()
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (left <= 0) throw IOException("Permission verification timed out")
            GrantAdb.run(it, minOf(left, 5000).toInt())
        }
        ensureCurrent()
        return result
    }

    fun classify(name: String, protection: Int, flags: Int, op: String?, sdk: Int): GrantRequest {
        val special = when (name) {
            "android.permission.PACKAGE_USAGE_STATS" -> "GET_USAGE_STATS"
            "android.permission.MANAGE_EXTERNAL_STORAGE" -> "MANAGE_EXTERNAL_STORAGE"
            "android.permission.SYSTEM_ALERT_WINDOW" -> "SYSTEM_ALERT_WINDOW"
            "android.permission.WRITE_SETTINGS" -> "WRITE_SETTINGS"
            "android.permission.REQUEST_INSTALL_PACKAGES" -> "REQUEST_INSTALL_PACKAGES"
            "android.permission.SCHEDULE_EXACT_ALARM" -> "SCHEDULE_EXACT_ALARM"
            "android.permission.MANAGE_MEDIA" -> "MANAGE_MEDIA"
            "android.permission.USE_FULL_SCREEN_INTENT" -> if (sdk >= 34) "USE_FULL_SCREEN_INTENT" else null
            else -> null
        }
        return when {
            special != null -> GrantRequest(name, GrantKind.APP_OP, special)
            protection == PermissionInfo.PROTECTION_DANGEROUS ||
                flags and PermissionInfo.PROTECTION_FLAG_DEVELOPMENT != 0 -> GrantRequest(name, GrantKind.PM)
            flags and PermissionInfo.PROTECTION_FLAG_APPOP != 0 -> {
                val mapped = op?.removePrefix("android:")?.uppercase()
                if (mapped == null) GrantRequest(name, GrantKind.UNKNOWN)
                else GrantRequest(name, GrantKind.APP_OP, mapped)
            }
            else -> GrantRequest(name, GrantKind.UNSUPPORTED)
        }
    }

    fun apply(
        target: String,
        requests: List<GrantRequest>,
        granted: (String) -> Boolean,
        shell: (String) -> String
    ): PermissionResult {
        require(identifier.matches(target)) { "Invalid package name" }
        val problems = mutableListOf<String>()
        var verified = 0
        var excluded = 0
        // Foreground location and body sensors must precede their background grants.
        val ordered = requests.sortedBy {
            when (it.name) {
                "android.permission.ACCESS_COARSE_LOCATION" -> 0
                "android.permission.ACCESS_BACKGROUND_LOCATION", "android.permission.BODY_SENSORS_BACKGROUND" -> 2
                else -> 1
            }
        }
        for ((name, kind, op) in ordered) {
            val label = name.removePrefix("android.permission.").take(100)
            try {
                require(identifier.matches(name)) { "Invalid permission identifier" }
                when (kind) {
                    GrantKind.UNSUPPORTED -> { excluded++; continue }
                    GrantKind.UNKNOWN -> { problems.add("$label: eligibility unknown"); continue }
                    GrantKind.PM -> {
                        if (!granted(name)) shell("pm grant --user 0 $target $name")
                        check(granted(name)) { "Grant not confirmed" }
                    }
                    GrantKind.APP_OP -> {
                        require(op != null && operation.matches(op)) { "Invalid app operation" }
                        val args = "--user 0 $target $op"
                        fun allowed() = appOpAllowed(shell("appops get $args"), op)
                        if (!allowed()) {
                            shell("appops set $args allow")
                            check(allowed()) { "Access not confirmed" }
                        }
                    }
                }
                verified++
            } catch (e: Exception) {
                problems.add("$label: ${e.message?.take(160) ?: "Verification failed"}")
                if (e is IOException) break
            }
        }
        val summary = "$verified verified, $excluded not applicable"
        return if (problems.isEmpty()) PermissionResult("complete", summary)
        else PermissionResult.incomplete("$summary. " + problems.joinToString("; "))
    }

    fun appOpAllowed(output: String, op: String): Boolean {
        val modes = output.lineSequence().map { it.trim().removePrefix("Uid mode: ") }
            .filter { it.startsWith("$op:") }
            .map { it.substringAfter(':').substringBefore(';').trim() }.toList()
        return modes.isNotEmpty() && modes.all { it == "allow" }
    }
}
