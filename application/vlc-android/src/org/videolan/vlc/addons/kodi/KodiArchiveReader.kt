package org.videolan.vlc.addons.kodi

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** An add-on that was unpacked into the staging area: its manifest and its folder (the files are not in their place yet) */
class KodiExtracted(val manifest: KodiManifest, val dir: File, val files: Int, val bytes: Long, val skipped: Int)

sealed class KodiExtractResult {
    /** [workDir] holds one folder for each add-on, named by its id, and is the only thing that the reader made */
    class Ok(val workDir: File, val addons: List<KodiExtracted>) : KodiExtractResult()

    /** Nothing was left behind */
    class Invalid(val reason: String) : KodiExtractResult()

    /** The phone has not the room for the files: [needed] bytes were asked for, [available] are free. Nothing was left behind. */
    class NoSpace(val needed: Long, val available: Long) : KodiExtractResult()

    /** The user stopped it. Nothing was left behind. */
    object Cancelled : KodiExtractResult()
}

/**
 * Unpacks a Kodi add-on archive (a zip file; the user's file ending in .kodi, or what GitHub gives as a zip of a repository)
 * into a fresh folder of the staging area, safely:
 *
 *  - every name of the archive is checked before anything is written (no "..", no absolute path, no backslash, no control
 *    characters, not too long or deep, no two entries that differ only in capitals), and each file that is written has its final
 *    path checked once more, so nothing can end up outside the folder of the add-on (Zip Slip);
 *  - limits on the size of the archive, the number of entries, the size of each file and of everything, and a check of the ratio
 *    between what an archive unpacks to and its own size, all counted while reading (what an archive says about its own sizes is
 *    not believed). They are sized for add-ons of up to a gigabyte ([KodiRules], [KodiLimits]);
 *  - room: before anything is written the sizes that the archive declares are compared with the free space of the phone (with a
 *    reserve that is left alone), and while the files are written the free space is looked at again every few megabytes, because
 *    the declared sizes are not believed either. A job that does not fit stops with [KodiExtractResult.NoSpace];
 *  - a long job can be stopped: [KodiControl.isCancelled] is asked for every block that is written, and [KodiControl.onProgress]
 *    hears how far the unpacking is;
 *  - programs (.so, .exe, .jar ... and files that start like an ELF, PE, dex or class file) are refused, never written;
 *  - the archive may hold several add-ons, as the repository of the reference add-on does (a plugin and the context add-on it
 *    needs, and a copy of the plugin's addon.xml at the top): an add-on is a folder with an addon.xml whose folder name is the
 *    id in it; if there is no such folder, a single addon.xml at the top (the zip that GitHub makes of a repository) is the
 *    add-on; the copy at the top is ignored when the folder is there;
 *  - on any failure the folder that this made is removed again, so a rejected archive leaves nothing.
 *
 * The archive is a file because a zip is read from its end (the list of entries is there); it is the staged copy of what the
 * user picked or of what was downloaded.
 */
object KodiArchiveReader {
    private class Rejected(message: String) : Exception(message)

    /** A file that is only the name of another addon.xml is shorter than this */
    private const val MAX_LINK_BYTES = 300

    private class Item(val path: String, val isDir: Boolean, val entry: ZipEntry) {
        /** The folder that holds it, "" at the top of the archive */
        val folder: String get() = path.substringBeforeLast('/', "")
        val baseName: String get() = path.substringAfterLast('/')
        val folderDepth: Int get() = if (folder.isEmpty()) 0 else folder.count { it == '/' } + 1
    }

    private class Root(val dir: String, val manifest: KodiManifest) {
        val folderName: String get() = dir.substringAfterLast('/')
        lateinit var out: File
        var files = 0
        var bytes = 0L
        var skipped = 0

        fun owns(path: String) = dir.isEmpty() || path.startsWith("$dir/")
    }

    /** A new name for a folder of the staging area that an unpacking works in; the caller may choose its own to know it in advance */
    fun newWorkDir(stagingDir: File): File = File(stagingDir, "x-" + UUID.randomUUID().toString().replace("-", "").take(16))

    /**
     * [workDir] is where the add-ons are unpacked to (made by this, removed again on any failure). [freeSpace] tells how many
     * bytes are free where a folder is (the real one is File.usableSpace; the tests have their own).
     */
    fun extract(
        archive: File,
        stagingDir: File,
        control: KodiControl = KodiControl.NONE,
        limits: KodiLimits = KodiLimits.DEFAULT,
        freeSpace: (File) -> Long = { it.usableSpace },
        workDir: File = newWorkDir(stagingDir)
    ): KodiExtractResult {
        if (!archive.isFile) return KodiExtractResult.Invalid("the file is not there")
        val length = archive.length()
        if (length == 0L) return KodiExtractResult.Invalid("the file is empty")
        if (length > limits.maxArchiveBytes) {
            return KodiExtractResult.Invalid("the file is bigger than ${megabytes(limits.maxArchiveBytes)} MB")
        }
        if (!hasZipHeader(archive)) return KodiExtractResult.Invalid("the file is not a zip archive")
        if (!stagingDir.isDirectory && !stagingDir.mkdirs()) return KodiExtractResult.Invalid("the folder for unpacking could not be made")
        return try {
            if (control.isCancelled()) throw KodiCancelled()
            if (!workDir.mkdirs()) throw Rejected("the folder for unpacking could not be made")
            val addons = unpack(archive, workDir, control, limits, freeSpace)
            KodiExtractResult.Ok(workDir, addons)
        } catch (e: KodiCancelled) {
            workDir.deleteRecursively()
            KodiExtractResult.Cancelled
        } catch (e: KodiNoSpace) {
            workDir.deleteRecursively()
            KodiExtractResult.NoSpace(e.needed, e.available)
        } catch (e: Rejected) {
            workDir.deleteRecursively()
            KodiExtractResult.Invalid(e.message ?: "the archive is not valid")
        } catch (e: ZipException) {
            workDir.deleteRecursively()
            KodiExtractResult.Invalid("the zip file is damaged")
        } catch (e: IOException) {
            workDir.deleteRecursively()
            // A disk that fills up while a file is written is told by its message, not by a class of its own
            if (isOutOfSpace(e)) KodiExtractResult.NoSpace(limits.freeSpaceFloorBytes, freeSpaceOrZero(freeSpace, stagingDir))
            else KodiExtractResult.Invalid("the archive could not be read (${e.javaClass.simpleName})")
        } catch (e: IllegalArgumentException) {
            // what the zip classes throw for a name that is not valid text
            workDir.deleteRecursively()
            KodiExtractResult.Invalid("the archive has names that cannot be read")
        } catch (e: SecurityException) {
            workDir.deleteRecursively()
            KodiExtractResult.Invalid("the files could not be written")
        }
    }

    internal fun isOutOfSpace(e: IOException): Boolean {
        val text = e.message?.lowercase(Locale.ROOT) ?: return false
        return text.contains("no space left") || text.contains("enospc") || text.contains("disk quota") || text.contains("edquot")
    }

    private fun freeSpaceOrZero(freeSpace: (File) -> Long, where: File): Long = try {
        freeSpace(where)
    } catch (e: Exception) {
        0L
    }

    private fun megabytes(bytes: Long) = bytes / (1024 * 1024)

    private fun hasZipHeader(file: File): Boolean = try {
        FileInputStream(file).use { input ->
            val head = ByteArray(4)
            val n = input.read(head)
            // a local file header, or the end record of an empty archive
            n == 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
                ((head[2].toInt() == 3 && head[3].toInt() == 4) || (head[2].toInt() == 5 && head[3].toInt() == 6))
        }
    } catch (e: IOException) {
        false
    }

    private fun unpack(archive: File, work: File, control: KodiControl, limits: KodiLimits, freeSpace: (File) -> Long): List<KodiExtracted> =
        ZipFile(archive).use { zip ->
            if (zip.size() > limits.maxEntries) throw Rejected("the archive has more than ${limits.maxEntries} entries")
            val items = listItems(zip, limits)
            val links = HashSet<String>()
            val roots = chooseRoots(zip, items, links, limits)
            // The deepest folder wins: a file belongs to the add-on whose folder is the longest start of its path
            val byDepth = roots.sortedByDescending { it.dir.length }
            for (root in roots) {
                root.out = File(work, root.manifest.id)
                if (!root.out.mkdirs()) throw Rejected("the folder of ${root.manifest.id} could not be made")
            }
            val outCanonical = HashMap<Root, String>()
            for (root in roots) outCanonical[root] = root.out.canonicalPath + File.separator

            // What the archive says it holds, for the room that it needs and for the bar of progress. It is not believed, only used:
            // the real count is kept while the files are written.
            var declared = 0L
            for (item in items) {
                if (item.isDir) continue
                if (byDepth.none { it.owns(item.path) } || item.path in links || KodiRules.isSkipped(item.path)) continue
                val size = item.entry.size
                if (size > limits.maxFileBytes) {
                    throw Rejected("the file ${KodiRules.printable(item.path.substringAfterLast('/'))} is bigger than ${megabytes(limits.maxFileBytes)} MB")
                }
                if (size > 0) declared += size
            }
            if (declared > limits.maxUnpackedBytes) {
                throw Rejected("the archive is bigger than ${megabytes(limits.maxUnpackedBytes)} MB when unpacked")
            }
            val needed = declared + limits.freeSpaceReserveBytes
            val available = freeSpace(work)
            if (available < needed) throw KodiNoSpace(needed, available)
            val progress = KodiProgressGate(control, KodiPhase.UNPACKING, declared)
            progress.finish(0L)

            var unpacked = 0L
            var compressed = 0L
            var sinceSpaceCheck = 0L
            val buffer = ByteArray(64 * 1024)
            val head = ByteArray(1024)
            for (item in items) {
                if (item.isDir) continue
                val root = byDepth.firstOrNull { it.owns(item.path) } ?: continue // the readme and the like at the top: not part of any add-on
                if (item.path in links || KodiRules.isSkipped(item.path)) {
                    root.skipped++
                    continue
                }
                val relative = if (root.dir.isEmpty()) item.path else item.path.substring(root.dir.length + 1)
                val extension = KodiRules.programExtension(relative)
                if (extension != null) {
                    throw Rejected("${root.manifest.id} holds a program (${KodiRules.printable(relative)}); add-ons of that kind cannot run here")
                }
                val destination = File(root.out, relative)
                val canonical = destination.canonicalPath
                if (!canonical.startsWith(outCanonical.getValue(root))) throw Rejected("the file ${KodiRules.printable(relative)} would leave its folder")
                val parent = destination.parentFile ?: throw Rejected("the file ${KodiRules.printable(relative)} has no folder")
                if (!parent.isDirectory && !parent.mkdirs()) throw Rejected("the folder of ${KodiRules.printable(relative)} could not be made")

                var size = 0L
                var headLength = 0
                zip.getInputStream(item.entry).use { input ->
                    FileOutputStream(destination).use { output ->
                        while (true) {
                            if (control.isCancelled()) throw KodiCancelled()
                            val n = input.read(buffer)
                            if (n < 0) break
                            size += n
                            unpacked += n
                            sinceSpaceCheck += n
                            if (size > limits.maxFileBytes) {
                                throw Rejected("the file ${KodiRules.printable(relative)} is bigger than ${megabytes(limits.maxFileBytes)} MB")
                            }
                            if (unpacked > limits.maxUnpackedBytes) {
                                throw Rejected("the archive is bigger than ${megabytes(limits.maxUnpackedBytes)} MB when unpacked")
                            }
                            if (headLength < head.size) {
                                val take = minOf(n, head.size - headLength)
                                System.arraycopy(buffer, 0, head, headLength, take)
                                headLength += take
                            }
                            output.write(buffer, 0, n)
                            if (sinceSpaceCheck >= limits.freeSpaceCheckEveryBytes) {
                                sinceSpaceCheck = 0L
                                val left = freeSpace(work)
                                if (left < limits.freeSpaceFloorBytes) throw KodiNoSpace(limits.freeSpaceFloorBytes, left)
                            }
                            progress.update(unpacked)
                        }
                    }
                }
                val kind = KodiRules.programKind(head, headLength)
                if (kind != null) throw Rejected("the file ${KodiRules.printable(relative)} is a program ($kind), not data")
                compressed += maxOf(item.entry.compressedSize, 0L)
                if (unpacked > limits.ratioFromBytes && unpacked > maxOf(compressed, 1L) * limits.maxRatio) {
                    throw Rejected("the archive unpacks to far more than its own size (a zip bomb?)")
                }
                root.files++
                root.bytes += size
            }
            progress.finish(unpacked)
            roots.map { root ->
                val manifest = root.manifest
                if (!File(root.out, KodiRules.ADDON_XML).isFile) throw Rejected("${manifest.id} has no addon.xml after unpacking")
                val library = manifest.pluginLibrary
                if (library != null && !File(root.out, library).isFile) {
                    throw Rejected("the main file ${KodiRules.printable(library, 40)} of ${manifest.id} is not in the archive")
                }
                KodiExtracted(manifest, root.out, root.files, root.bytes, root.skipped)
            }
        }

    /** Checks every name before anything is written */
    private fun listItems(zip: ZipFile, limits: KodiLimits): List<Item> {
        val items = ArrayList<Item>()
        val seen = HashSet<String>()
        val files = HashSet<String>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (items.size >= limits.maxEntries) throw Rejected("the archive has more than ${limits.maxEntries} entries")
            val problem = KodiRules.checkEntryName(entry.name)
            if (problem != null) throw Rejected("the entry \"${KodiRules.printable(entry.name)}\" is not allowed: $problem")
            val isDir = entry.isDirectory
            val path = if (isDir) entry.name.dropLast(1) else entry.name
            // two names that differ only in capitals are one name on some systems, so they are not accepted here either
            if (!seen.add(path.lowercase(Locale.ROOT))) throw Rejected("the entry \"${KodiRules.printable(path)}\" is in the archive twice")
            if (!isDir) files.add(path)
            items.add(Item(path, isDir, entry))
        }
        // A file and a folder with the same name (a/b and a/b/c) cannot both be written
        for (item in items) {
            var parent = item.folder
            while (parent.isNotEmpty()) {
                if (parent in files) throw Rejected("\"${KodiRules.printable(parent)}\" is both a file and a folder")
                parent = parent.substringBeforeLast('/', "")
            }
        }
        return items
    }

    /**
     * What a link to another addon.xml of the archive looks like once it is in a zip: the repository of the reference add-on has
     * an addon.xml at its top that is a link to plugin.video.otaku/addon.xml, and a zip made from it (by GitHub, or on a system
     * without links) holds the name of the target as the content of a small file. Returns true for such a file. Nothing here
     * makes or follows a link: the file is only recognised, so that it is left out.
     */
    private fun isLinkToAnother(item: Item, bytes: ByteArray, candidates: Set<String>): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_LINK_BYTES) return false
        val text = String(bytes, Charsets.UTF_8).trim()
        if (text.isEmpty() || text.contains('\n') || text.contains('\r') || text.contains('<') || text.contains('\u0000')) return false
        val parts = ArrayList<String>()
        if (item.folder.isNotEmpty()) parts.addAll(item.folder.split('/'))
        for (part in text.split('/')) {
            when (part) {
                "", "." -> {}
                ".." -> if (parts.isEmpty()) return false else parts.removeAt(parts.size - 1)
                else -> parts.add(part)
            }
        }
        val target = parts.joinToString("/")
        return target != item.path && target in candidates
    }

    /** Finds the add-ons of the archive (see the description above); [links] gets the names of the files that are links to another addon.xml */
    private fun chooseRoots(zip: ZipFile, items: List<Item>, links: MutableSet<String>, limits: KodiLimits): List<Root> {
        // addon.xml at the top, or one folder down, or two folders down (a repository zip of GitHub has one folder around it)
        val candidates = items.filter { !it.isDir && it.baseName == KodiRules.ADDON_XML && it.folderDepth <= 2 }
        if (candidates.isEmpty()) throw Rejected("there is no addon.xml in the archive (at its top, or in a folder at its top). The GitHub page of a library has none: use the Kodi add-on package of it, a .zip from kodi.tv or from the add-on's own repository")
        val names = candidates.map { it.path }.toSet()
        val found = ArrayList<Root>()
        for (item in candidates) {
            if (item.entry.size > KodiRules.MAX_ADDON_XML_BYTES) throw Rejected("an addon.xml is bigger than ${KodiRules.MAX_ADDON_XML_BYTES / 1024} KB")
            val bytes = readSmall(zip, item.entry, KodiRules.MAX_ADDON_XML_BYTES)
            if (isLinkToAnother(item, bytes, names)) {
                links.add(item.path)
                continue
            }
            when (val parsed = KodiManifestParser.parse(bytes)) {
                is KodiManifestResult.Ok -> found.add(Root(item.folder, parsed.manifest))
                is KodiManifestResult.Invalid -> throw Rejected("${KodiRules.printable(item.path)}: ${parsed.reason}")
            }
        }
        if (found.isEmpty()) throw Rejected("there is no addon.xml in the archive (at its top, or in a folder at its top). The GitHub page of a library has none: use the Kodi add-on package of it, a .zip from kodi.tv or from the add-on's own repository")
        val proper = found.filter { it.folderName == it.manifest.id }
        proper.groupBy { it.manifest.id }.forEach { (id, same) ->
            if (same.size > 1) throw Rejected("the archive has two folders for the add-on $id")
        }
        // Without a folder of that name the single addon.xml of an add-on is taken as it is (a zip of a whole repository)
        val orphans = found.filter { candidate -> candidate.folderName != candidate.manifest.id && proper.none { it.manifest.id == candidate.manifest.id } }
        orphans.groupBy { it.manifest.id }.forEach { (id, same) ->
            if (same.size > 1) throw Rejected("the add-on $id is in more than one folder of the archive")
        }
        val chosen = proper + orphans
        if (chosen.size > limits.maxAddons) throw Rejected("the archive has more than ${limits.maxAddons} add-ons")
        // The same id in two letter cases would be two folders that one system sees as one
        val ids = HashSet<String>()
        for (root in chosen) {
            if (!ids.add(root.manifest.id.lowercase(Locale.ROOT))) throw Rejected("the add-on ${root.manifest.id} is in the archive twice")
        }
        return chosen
    }

    private fun readSmall(zip: ZipFile, entry: ZipEntry, max: Int): ByteArray {
        zip.getInputStream(entry).use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (out.size() + n > max) throw Rejected("an addon.xml is bigger than ${max / 1024} KB")
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }
    }
}
