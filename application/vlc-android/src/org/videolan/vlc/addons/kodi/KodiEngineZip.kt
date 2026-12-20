package org.videolan.vlc.addons.kodi

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * EVLC: add-on engine (branch py-spike). Packs the files of one imported add-on as a zip archive, to hand them to the engine (a second
 * app that cannot read the files of EVLC) through a pipe. Only real files go in, with names relative to the folder of the add-on; a
 * link, or a name that [KodiRules.checkEntryName] does not allow, is left out. The last entry is [END_MARKER]: the engine only takes the
 * add-on when it has seen it, so an archive that was cut short (the pipe closed, EVLC stopped) is never installed half.
 */
object KodiEngineZip {
    /** An empty entry that ends the archive (the engine knows the same name) */
    const val END_MARKER = ".evlc-complete"

    class Stats(val files: Int, val bytes: Long, val skipped: Int)

    /** Writes the archive to [out] and flushes it; [out] stays open (the caller closes it). Throws what the files or [out] throw. */
    fun write(dir: File, out: OutputStream): Stats {
        val root = dir.canonicalFile
        val zip = ZipOutputStream(BufferedOutputStream(out, 64 * 1024))
        zip.setLevel(Deflater.BEST_SPEED)
        val buffer = ByteArray(64 * 1024)
        var files = 0
        var bytes = 0L
        var skipped = 0
        // a list of folders still to read instead of a recursion: a folder tree can be deep
        val folders = ArrayList<File>()
        folders.add(root)
        while (folders.isNotEmpty()) {
            val folder = folders.removeAt(folders.size - 1)
            val children = folder.listFiles()?.sortedBy { it.name } ?: continue
            for (child in children) {
                val real = try {
                    child.canonicalFile
                } catch (e: IOException) {
                    skipped++
                    continue
                }
                // the root is already resolved, so a different real path means a link somewhere on the way: not followed
                if (real != child.absoluteFile) {
                    skipped++
                    continue
                }
                if (child.isDirectory) {
                    folders.add(child)
                    continue
                }
                if (!child.isFile) {
                    skipped++
                    continue
                }
                val name = child.relativeTo(root).path.replace(File.separatorChar, '/')
                if (KodiRules.checkEntryName(name) != null || files >= KodiRules.MAX_ENTRIES) {
                    skipped++
                    continue
                }
                zip.putNextEntry(ZipEntry(name))
                FileInputStream(child).use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        zip.write(buffer, 0, n)
                        bytes += n
                    }
                }
                zip.closeEntry()
                files++
            }
        }
        zip.putNextEntry(ZipEntry(END_MARKER))
        zip.closeEntry()
        zip.finish()
        zip.flush()
        return Stats(files, bytes, skipped)
    }
}
