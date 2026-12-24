package com.styly.mdmclient

import android.app.AppOpsManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal data class PermissionResult(val status: String, val detail: String)

internal enum class GrantKind { PM, APP_OP, UNSUPPORTED, UNDEFINED }
internal data class GrantRequest(val name: String, val kind: GrantKind, val op: String? = null) {
    val label get() = name.removePrefix("android.permission.")
}

/** Grants the permissions an installed app requests, then reads each one back. */
internal object InstallPermissions {
    private val latestInstalls = ConcurrentHashMap<String, Any>()

    /** Call before installing. The returned check turns false once a newer install of the same app begins. */
    fun beginInstall(target: String): () -> Boolean {
        val install = Any()
        latestInstalls[target] = install
        return { latestInstalls[target] === install }
    }

    fun grantAll(pm: PackageManager, target: String, isLatestInstall: () -> Boolean): PermissionResult {
        val info = pm.getPackageInfo(target, PackageManager.GET_PERMISSIONS)
        check(info.sharedUserId == null) { "Shared UID could affect other apps" }
        val requests = info.requestedPermissions.orEmpty().map { name ->
            try {
                val permission = pm.getPermissionInfo(name, 0)
                classify(name, permission.protection, permission.protectionFlags, AppOpsManager.permissionToOp(name))
            } catch (_: PackageManager.NameNotFoundException) {
                GrantRequest(name, GrantKind.UNDEFINED)
            }
        }
        // A newer install may have grants turned off, so stop as soon as it begins.
        // The APK path also reveals a replacement made outside this client.
        fun ensureCurrent() {
            if (!isLatestInstall()) throw IOException("A newer install of this app started")
            if (pm.getApplicationInfo(target, 0).sourceDir != info.applicationInfo?.sourceDir) {
                throw IOException("App replaced during grants")
            }
        }
        fun granted(name: String): Boolean {
            val current = pm.getPackageInfo(target, PackageManager.GET_PERMISSIONS)
            return isGranted(name, current.requestedPermissions, current.requestedPermissionsFlags)
        }
        val result = apply(target, requests, ::granted) {
            ensureCurrent()
            GrantAdb.run(it)
        }
        ensureCurrent()
        return result
    }

    /** Reads the stored grant. On PUI 5.15.7 checkPermission also allows an unset POST_NOTIFICATIONS. */
    fun isGranted(name: String, requested: Array<String>?, flags: IntArray?): Boolean {
        val stored = flags?.getOrNull(requested?.indexOf(name) ?: -1) ?: 0
        return stored and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
    }

    fun classify(name: String, protection: Int, flags: Int, op: String?): GrantRequest = when {
        // Android maps every other special access permission to its app operation.
        name == "android.permission.PACKAGE_USAGE_STATS" -> GrantRequest(name, GrantKind.APP_OP, "GET_USAGE_STATS")
        flags and PermissionInfo.PROTECTION_FLAG_APPOP != 0 ->
            GrantRequest(name, GrantKind.APP_OP, op?.removePrefix("android:")?.uppercase())
        protection == PermissionInfo.PROTECTION_DANGEROUS ||
            flags and PermissionInfo.PROTECTION_FLAG_DEVELOPMENT != 0 -> GrantRequest(name, GrantKind.PM)
        else -> GrantRequest(name, GrantKind.UNSUPPORTED)
    }

    fun apply(
        target: String,
        requests: List<GrantRequest>,
        granted: (String) -> Boolean,
        shell: (String) -> String
    ): PermissionResult {
        // Background access must follow its foreground permission.
        val grants = requests.filter { it.kind == GrantKind.PM || it.kind == GrantKind.APP_OP }
            .sortedBy { "BACKGROUND" in it.name }
        val undefined = requests.filter { it.kind == GrantKind.UNDEFINED }
        val problems = mutableListOf<String>()
        var verified = 0
        for ((index, request) in grants.withIndex()) {
            try {
                if (request.kind == GrantKind.PM) grantPermission(target, request.name, granted, shell)
                else allowOperation(target, checkNotNull(request.op) { "No known app operation" }, shell)
                verified++
            } catch (e: Exception) {
                problems += "${request.label}: ${(e.message ?: e.toString()).trim().take(160)}"
                // ADB or the app is gone, so every later command would fail too.
                if (e is IOException) {
                    val rest = grants.drop(index + 1)
                    if (rest.isNotEmpty()) problems += "${rest.size} not checked: ${rest.joinToString { it.label }}"
                    break
                }
            }
        }
        val notes = listOf("$verified verified, ${requests.size - grants.size - undefined.size} not applicable") +
            problems + if (undefined.isEmpty()) emptyList()
            else listOf("Not defined on this headset: ${undefined.joinToString { it.label }}")
        return PermissionResult(if (problems.isEmpty()) "verified" else "incomplete", notes.joinToString("; "))
    }

    private fun grantPermission(
        target: String, name: String, granted: (String) -> Boolean, shell: (String) -> String
    ) {
        if (granted(name)) return
        val output = shell("pm grant --user 0 $target $name")
        check(granted(name)) { output.ifBlank { "Grant not confirmed" } }
    }

    private fun allowOperation(target: String, op: String, shell: (String) -> String) {
        val get = "appops get --user 0 $target $op"
        val before = shell(get)
        if (appOpAllowed(before, op)) return
        // An explicit UID mode overrides the package mode, so repair it where it is set.
        val scope = if ("Uid mode: $op:" in before) "--uid " else ""
        val output = shell("appops set --user 0 $scope$target $op allow")
        check(appOpAllowed(shell(get), op)) { output.ifBlank { "Access not confirmed" } }
    }

    fun appOpAllowed(output: String, op: String): Boolean {
        val lines = output.lines().map { it.trim() }
        val line = lines.find { it.startsWith("Uid mode: $op:") } ?: lines.find { it.startsWith("$op:") }
        return line?.substringAfter("$op:")?.substringBefore(';')?.trim() == "allow"
    }
}
