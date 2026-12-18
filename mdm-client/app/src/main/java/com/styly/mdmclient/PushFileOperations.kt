package com.styly.mdmclient

import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Remove job-owned entries without descending into symlinks on shared storage. */
internal fun deleteOwnedTree(entry: File) {
    if (!Files.isSymbolicLink(entry.toPath()) && entry.isDirectory) {
        val children = entry.listFiles() ?: throw IOException("Could not inspect Push staging")
        children.forEach(::deleteOwnedTree)
    }
    Files.deleteIfExists(entry.toPath())
}

/** Check containment first. Each format validates its own leaf and parent types. */
internal inline fun checkDestinationPath(
    root: File,
    target: File,
    onEscape: () -> Nothing,
    checkParent: (File) -> Unit,
) {
    val rootPath = root.canonicalPath
    if (!target.canonicalPath.startsWith(rootPath + File.separator)) onEscape()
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
