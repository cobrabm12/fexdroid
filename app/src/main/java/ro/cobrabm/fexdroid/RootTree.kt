package ro.cobrabm.fexdroid

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Guest trees contain symlinks to other trees. Never descend into those on cleanup. */
internal fun deleteRootTree(root: File) {
    if (Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        root.listFiles()?.forEach(::deleteRootTree)
    }
    Files.deleteIfExists(root.toPath())
}

internal fun recoverRootTree(root: File) {
    val old = File(root.parentFile, root.name + ".previous")
    if (!old.exists()) return
    if (root.exists()) deleteRootTree(old)
    else if (!old.renameTo(root)) throw IOException("cannot restore $root")
}

/** Keep the old installation until the staged directory is in place. */
internal fun replaceRootTree(staged: File, root: File) {
    recoverRootTree(root)
    val old = File(root.parentFile, root.name + ".previous")
    if (root.exists() && !root.renameTo(old)) throw IOException("cannot move $root aside")
    if (!staged.renameTo(root)) {
        recoverRootTree(root)
        throw IOException("cannot move $staged into place")
    }
    // A failed cleanup can be retried on the next install.
    try { deleteRootTree(old) } catch (_: IOException) {}
}
