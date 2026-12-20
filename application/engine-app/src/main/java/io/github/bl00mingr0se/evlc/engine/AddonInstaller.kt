package io.github.bl00mingr0se.evlc.engine

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * EVLC: add-on engine (branch py-spike). Puts the files of an add-on into the folder of this app. EVLC (the main app) sends them as a
 * zip archive through a pipe, because this app cannot read the files of EVLC. Nothing in the archive is trusted: the names are checked
 * (nothing absolute, nothing that leaves the folder), the sizes are limited, and the files are written to a staging folder first and
 * moved into place in one step, so an archive that fails, or is cut short, leaves the add-on as it was. No Android class is used here:
 * the same code runs in the local checks (tools/AddonInstallerCheck.kt).
 *
 * Layout under [root]: addons/<id> the files, stamps/<id> the stamp EVLC gave with them (it says which install of the add-on this is),
 * staging/ the work folders. The data of an add-on (userdata/<id>) is not touched here.
 */
class AddonInstaller(
    private val root: File,
    /** ids that belong to the engine itself (the demo add-on): they are never installed over or removed */
    private val reservedIds: Set<String> = emptySet(),
    private val limits: Limits = Limits()
) {
    class Limits(
        val maxEntries: Int = 100_000,
        val maxFileBytes: Long = 1024L * 1024 * 1024,
        val maxUnpackedBytes: Long = 2L * 1024 * 1024 * 1024,
        val freeSpaceFloorBytes: Long = 64L * 1024 * 1024
    )

    companion object {
        /** The last entry of an archive that EVLC finished: the same name as KodiEngineZip.END_MARKER in the main app */
        const val END_MARKER = ".evlc-complete"
        const val MAX_STAMP_CHARS = 300
        private const val MAX_PATH_LENGTH = 255
        private const val MAX_SEGMENT_LENGTH = 100
        private const val MAX_DEPTH = 16
        private val ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}\$")

        /** Null when [id] is an add-on id (the same rule as the Python side of the engine), else why not */
        fun checkId(id: String): String? = if (ID.matches(id) && !id.contains("..")) null else "not an add-on id"

        /** Null when [name] is a safe relative path inside an archive, else why not (the rule of KodiRules.checkEntryName in the main app) */
        fun checkEntryName(name: String): String? {
            if (name.isEmpty()) return "the name is empty"
            if (name.length > MAX_PATH_LENGTH) return "the name is too long"
            if (name.startsWith("/")) return "it is an absolute path"
            if (name.indexOf('\\') >= 0) return "it has a backslash"
            if (name.length >= 2 && name[1] == ':' && (name[0] in 'a'..'z' || name[0] in 'A'..'Z')) return "it starts with a drive letter"
            for (ch in name) {
                if (ch < ' ' || ch == '\u007f') return "it has a control character"
                if (Character.getType(ch) == Character.FORMAT.toInt()) return "it has an invisible formatting character"
            }
            val trimmed = if (name.endsWith("/")) name.dropLast(1) else name
            if (trimmed.isEmpty()) return "the name is empty"
            val parts = trimmed.split('/')
            if (parts.size - 1 > MAX_DEPTH) return "it is more than $MAX_DEPTH folders deep"
            for (part in parts) {
                if (part.isEmpty()) return "it has an empty part"
                if (part == "." || part == "..") return "it has \"$part\" in it"
                if (part.length > MAX_SEGMENT_LENGTH) return "a part of it is too long"
            }
            return null
        }

        private fun printable(text: String): String {
            val sb = StringBuilder()
            for (ch in text.take(60)) sb.append(if (ch < ' ' || ch == '\u007f') '?' else ch)
            return sb.toString()
        }
    }

    /** Null when the add-on is in place, else the reason it is not. [zip] is read to its end; the caller closes it. */
    fun install(id: String, stamp: String, zip: InputStream): String? {
        checkId(id)?.let { return it + ": " + printable(id) }
        if (id in reservedIds) return "the add-on $id is part of the engine"
        if (stamp.length > MAX_STAMP_CHARS || stamp.any { it < ' ' }) return "the stamp is not valid"
        val addons = File(root, "addons")
        val staging = File(root, "staging")
        val stamps = File(root, "stamps")
        for (folder in listOf(addons, staging, stamps)) {
            if (!folder.isDirectory && !folder.mkdirs()) return "the engine could not make its folder " + folder.name
        }
        // what an earlier install left behind when the process was stopped in the middle
        staging.listFiles()?.forEach { deleteTree(it) }
        if (root.usableSpace < limits.freeSpaceFloorBytes) return "the phone has too little free space"
        val work = File(staging, id + "." + System.nanoTime())
        if (!work.mkdirs()) return "the engine could not make a work folder"
        var inPlace = false
        try {
            unpack(zip, work)?.let { return it }
            if (!File(work, "addon.xml").isFile) return "the archive has no addon.xml"
            val target = File(addons, id)
            val old = File(staging, "old-" + id + "." + System.nanoTime())
            if (target.exists() && !target.renameTo(old)) return "the old files could not be moved away"
            if (!work.renameTo(target)) {
                if (old.exists()) old.renameTo(target)
                return "the new files could not be put in place"
            }
            inPlace = true
            deleteTree(old)
            return writeStamp(id, stamp)
        } catch (e: IOException) {
            return "the files could not be written (" + e.message + ")"
        } finally {
            if (!inPlace) deleteTree(work)
        }
    }

    private fun unpack(input: InputStream, work: File): String? {
        val zip = ZipInputStream(input)
        val buffer = ByteArray(64 * 1024)
        val inside = work.canonicalPath + File.separator
        val seen = HashSet<String>()
        var entries = 0
        var total = 0L
        var complete = false
        while (true) {
            val entry = zip.nextEntry ?: break
            if (complete) return "the archive goes on after its end marker"
            val name = entry.name
            if (name == END_MARKER) {
                complete = true
                continue
            }
            checkEntryName(name)?.let { return "the name \"" + printable(name) + "\" in the archive is refused: " + it }
            entries++
            if (entries > limits.maxEntries) return "the archive has too many files"
            // EVLC sends files only; a folder entry carries nothing
            if (entry.isDirectory) continue
            if (!seen.add(name)) return "the archive has two entries named \"" + printable(name) + "\""
            val target = File(work, name)
            if (!target.canonicalPath.startsWith(inside)) return "the name \"" + printable(name) + "\" leaves the folder of the add-on"
            val parent = target.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) return "a folder for \"" + printable(name) + "\" could not be made"
            var size = 0L
            FileOutputStream(target).use { out ->
                while (true) {
                    val n = zip.read(buffer)
                    if (n < 0) break
                    size += n
                    total += n
                    if (size > limits.maxFileBytes) return "a file in the archive is too big"
                    if (total > limits.maxUnpackedBytes) return "the archive is too big"
                    out.write(buffer, 0, n)
                }
            }
        }
        if (!complete) return "the archive ended too early (EVLC did not finish sending it)"
        return null
    }

    private fun writeStamp(id: String, stamp: String): String? {
        val file = File(root, "stamps/$id")
        val tmp = File(root, "staging/stamp-$id.tmp")
        tmp.writeText(stamp, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            if (file.exists() && !file.delete()) return "the stamp could not be written"
            if (!tmp.renameTo(file)) return "the stamp could not be written"
        }
        return null
    }

    /** Null when the files and the stamp of the add-on are gone (its data stays), else the reason they are not */
    fun remove(id: String): String? {
        checkId(id)?.let { return it + ": " + printable(id) }
        if (id in reservedIds) return "the add-on $id is part of the engine"
        // the stamp goes first: with no stamp EVLC sends the files again, with a stamp and no files it would believe they are there
        val stamp = File(root, "stamps/$id")
        if (stamp.exists() && !stamp.delete()) return "the stamp could not be removed"
        val folder = File(root, "addons/$id")
        deleteTree(folder)
        return if (folder.exists()) "the files could not be removed" else null
    }

    /** The add-ons the engine holds for EVLC, by id, with the stamp that came with their files (an add-on without files is not listed) */
    fun stamps(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val files = File(root, "stamps").listFiles() ?: return out
        for (file in files.sortedBy { it.name }) {
            if (!file.isFile || checkId(file.name) != null) continue
            if (!File(root, "addons/" + file.name).isDirectory) continue
            val text = try {
                file.readText(Charsets.UTF_8)
            } catch (e: IOException) {
                continue
            }
            if (text.length <= MAX_STAMP_CHARS) out[file.name] = text
        }
        return out
    }

    private fun deleteTree(file: File) {
        // a link is removed itself and never followed (this code makes none, but a folder is only as clean as what was put in it)
        val isLink = try {
            file.canonicalPath != file.absoluteFile.path
        } catch (e: IOException) {
            true
        }
        if (!isLink && file.isDirectory) file.listFiles()?.forEach { deleteTree(it) }
        file.delete()
    }
}
