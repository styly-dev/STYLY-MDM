package com.styly.mdmclient

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

/** Remove job-owned entries without descending into symlinks on shared storage. */
internal fun deleteOwnedTree(entry: File) {
    if (!Files.isSymbolicLink(entry.toPath()) && entry.isDirectory) {
        val children = entry.listFiles() ?: throw IOException("Could not inspect Push staging")
        children.forEach(::deleteOwnedTree)
    }
    Files.deleteIfExists(entry.toPath())
}

/** Returns null only when the path cannot exist. Other errors propagate, unlike [File.isFile]. */
internal fun readAttributesOrNull(file: File): BasicFileAttributes? = try {
    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
} catch (_: NoSuchFileException) {
    null
} catch (error: IOException) {
    // A parent that is not a directory is reported as a general error.
    val parent = file.parentFile ?: throw error
    val parentIsDirectory = try {
        Files.readAttributes(parent.toPath(), BasicFileAttributes::class.java).isDirectory
    } catch (_: IOException) {
        throw error
    }
    if (parentIsDirectory) throw error
    null
}

/** A local read error does not prove that the data is gone. Keep it and wait for a manual Resume. */
internal inline fun <T> readResumeState(read: () -> T): T = try {
    read()
} catch (error: IOException) {
    throw PushWorkerException(
        "storage_write_failed", error.message ?: "Could not read Push/Sync resume data", error,
        recovery = PushFailureRecovery.AwaitOperatorResume,
    )
}

/** Check containment in the canonical [root] first. Each format validates its own leaf and parent types. */
internal inline fun checkDestinationPath(
    root: File,
    target: File,
    onEscape: () -> Nothing,
    checkParent: (File) -> Unit,
) {
    if (!target.canonicalPath.startsWith(root.path + File.separator)) onEscape()
    var parent = target.parentFile
    while (parent != null && parent.absolutePath != root.absolutePath) {
        checkParent(parent)
        parent = parent.parentFile
    }
}

/** Include links themselves in the deletion candidates, never their contents. */
internal fun destinationEntriesBottomUp(root: File, listingFailure: () -> Exception): List<File> {
    val entries = ArrayList<File>()
    fun visit(directory: File) {
        if (Files.isSymbolicLink(directory.toPath())) return
        val children = directory.listFiles() ?: throw listingFailure()
        for (child in children) {
            if (!Files.isSymbolicLink(child.toPath()) && child.isDirectory) visit(child)
            entries.add(child)
        }
    }
    visit(root)
    return entries
}
