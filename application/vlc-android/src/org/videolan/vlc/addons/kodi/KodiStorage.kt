package org.videolan.vlc.addons.kodi

import java.io.File
import java.io.IOException

/**
 * What the add-ons keep on the phone, and the safe way to empty a folder of an add-on.
 *
 * Every add-on has its own private folder inside E-VLC's own app data (data/<id>/ under the Kodi folder of the app): it needs no
 * permission, no other app can read it, and it goes away with the add-on. That is where its settings are kept, and where an add-on
 * that must store something (a database, a cache, a file that it downloaded) is to put it. An add-on may keep up to
 * [MAX_DATA_BYTES_PER_ADDON] there, because some of them unpack a whole set-up of 1 GB and more.
 *
 * Nothing here follows a link: a folder that is a link to somewhere else is neither measured nor entered, and when it is deleted only
 * the link goes. The folders of an add-on can hold links once an add-on is allowed to write there, and "delete everything in here" must
 * never reach out of the folder.
 */
object KodiStorage {
    /** What one add-on may keep in its data folder (2 GiB) */
    const val MAX_DATA_BYTES_PER_ADDON = 2L * 1024 * 1024 * 1024

    /** A walk through a folder stops after this many entries: what it counted so far is given, marked as not complete */
    const val MAX_WALK_ENTRIES = 500_000

    /** [bytes] is what the files hold; [complete] is false when the walk stopped early (too many entries, or it was cancelled) */
    class Usage(val files: Long, val folders: Long, val bytes: Long, val complete: Boolean) {
        companion object {
            val EMPTY = Usage(0, 0, 0, true)
        }
    }

    /** A folder that is a link to another place (a link to a file is harmless: it is deleted as a file and its size is that of the file) */
    fun isFolderLink(folder: File): Boolean {
        return try {
            val parent = folder.parentFile
            val checked = if (parent == null) folder else File(parent.canonicalFile, folder.name)
            checked.canonicalFile != checked.absoluteFile
        } catch (e: IOException) {
            // when it cannot be told, it is not entered
            true
        }
    }

    /** The files and folders under [dir] and the bytes that the files hold. A missing folder is empty. */
    fun measure(dir: File, cancelled: () -> Boolean = { false }, maxEntries: Int = MAX_WALK_ENTRIES): Usage {
        if (!dir.isDirectory || isFolderLink(dir)) return Usage.EMPTY
        var files = 0L
        var folders = 0L
        var bytes = 0L
        var entries = 0
        val stack = ArrayList<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            if (cancelled()) return Usage(files, folders, bytes, false)
            val current = stack.removeAt(stack.size - 1)
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (++entries > maxEntries) return Usage(files, folders, bytes, false)
                if (child.isDirectory) {
                    folders++
                    if (!isFolderLink(child)) stack.add(child)
                } else {
                    files++
                    bytes += child.length()
                }
            }
        }
        return Usage(files, folders, bytes, true)
    }

    /**
     * Deletes everything under [dir] except the entries of its top level whose names are in [keep]. [dir] itself stays. Returns true
     * when everything that was to go is gone.
     */
    fun clear(dir: File, keep: Set<String> = emptySet()): Boolean {
        if (!dir.isDirectory || isFolderLink(dir)) return !dir.exists()
        var ok = true
        val children = dir.listFiles() ?: return false
        for (child in children) {
            if (child.name in keep) continue
            if (!deleteTree(child)) ok = false
        }
        return ok
    }

    /** Deletes a file, or a folder with everything in it (and [target] itself). A link is removed, never followed. */
    fun deleteTree(target: File): Boolean {
        // a file, a link (also one to nowhere: removing it never looks at what it points to) or something that is not there at all
        if (!target.isDirectory || isFolderLink(target)) return target.delete() || !target.exists()
        // folders are found from the top, files are deleted on the way, and the folders are deleted from the deepest back up
        val folders = ArrayList<File>()
        val stack = ArrayList<File>()
        stack.add(target)
        var ok = true
        while (stack.isNotEmpty()) {
            val current = stack.removeAt(stack.size - 1)
            folders.add(current)
            // a folder that cannot be read keeps what is in it, and so it fails to go in the last step below (one that is already gone
            // is no failure)
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory && !isFolderLink(child)) stack.add(child)
                else if (!child.delete() && child.exists()) ok = false
            }
        }
        for (i in folders.indices.reversed()) {
            val folder = folders[i]
            if (!folder.delete() && folder.exists()) ok = false
        }
        return ok
    }

    /** What is left of the room of an add-on for its data, never below zero */
    fun roomLeft(usedBytes: Long): Long = (MAX_DATA_BYTES_PER_ADDON - usedBytes).coerceAtLeast(0L)
}
