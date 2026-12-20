package org.videolan.vlc.addons.kodi

import java.util.Locale

/**
 * The rules of the Kodi add-on area: which names are allowed, the limits for an archive, and what is never written to disk.
 *
 * A Kodi add-on is a folder of files (Python, XML, images, translations) that comes in a zip archive from somebody else, so
 * nothing in it is trusted. The limits are sized for the biggest add-ons that are expected, not for the usual ones: the reference
 * add-on (Otaku) has 658 files and 11 MB, but an add-on that comes as one piece with everything it needs (its modules, its
 * images, its data) can be up to 1 GB, and a big one can also be split into several add-ons that name each other as dependencies
 * (see [KodiDependencies]). An installer such as Diggz Xenon even unpacks a whole Kodi set-up (a skin, dozens of add-ons and all their
 * images: 1.2 GB on a phone that was measured), so the number of files and of add-ons in one archive is sized for that too. Nothing
 * above these limits is accepted, and they are checked while the files are written, because what an archive says about its own sizes
 * is not believed.
 *
 * Nothing here uses Android classes, so the same code runs in the unit tests on a plain JVM.
 */
object KodiRules {
    const val ADDON_XML = "addon.xml"

    /** The archive that the user picks or that is downloaded: at most this many bytes (1 GiB) */
    const val MAX_ARCHIVE_BYTES = 1024L * 1024 * 1024
    /** Entries (files and folders) in one archive: a whole Kodi set-up has tens of thousands */
    const val MAX_ENTRIES = 100_000
    /** Folders on the way to a file (a file at the top of the archive is at depth 0) */
    const val MAX_DEPTH = 16
    const val MAX_FILE_BYTES = 1024L * 1024 * 1024
    /** Everything of one archive, once unpacked (2 GiB) */
    const val MAX_UNPACKED_BYTES = 2L * 1024 * 1024 * 1024
    const val MAX_ADDON_XML_BYTES = 256 * 1024
    /** An archive that holds a whole set (an add-on and the modules it needs, or all the add-ons of a Kodi set-up) */
    const val MAX_ADDONS_PER_ARCHIVE = 256

    /** An import is refused when it would leave less than this free on the phone (checked before the copy and before the unpacking) */
    const val FREE_SPACE_RESERVE_BYTES = 256L * 1024 * 1024
    /** While the files are written, the import stops when the free space falls below this */
    const val FREE_SPACE_FLOOR_BYTES = 64L * 1024 * 1024
    /** The free space is looked at again after this many bytes were written */
    const val FREE_SPACE_CHECK_EVERY_BYTES = 8L * 1024 * 1024
    const val MAX_PATH_LENGTH = 255
    const val MAX_SEGMENT_LENGTH = 100

    /** From this many unpacked bytes on, an archive that unpacks to more than [MAX_RATIO] times its own size is taken for a zip bomb */
    const val RATIO_CHECK_FROM_BYTES = 8L * 1024 * 1024
    const val MAX_RATIO = 200L

    private val ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{2,99}$")
    private val VERSION = Regex("^[0-9A-Za-z][0-9A-Za-z.+~_-]{0,63}$")
    private val VERSION_NUMBERS = Regex("^([0-9]+(?:\\.[0-9]+)*)(.*)$")

    /** Files that are programs of some system: never written, whatever their content */
    private val PROGRAM_EXTENSIONS = setOf(
        "so", "dll", "exe", "apk", "aab", "apex", "dex", "odex", "vdex", "oat", "art", "jar", "class", "dylib", "elf",
        "sh", "bat", "cmd", "com", "msi", "scr", "vbs", "ps1"
    )

    /** Folders of an add-on that are not needed to run it (screenshots of the store page) or that are none of its business */
    private val SKIPPED_FOLDERS = setOf("screenshots", "__macosx", "__pycache__")

    /** Kodi ids may use capitals (the standard add-ons of E-VLC may not): the two kinds live in separate folders */
    fun isValidId(id: String): Boolean = ID.matches(id)

    fun isValidVersion(version: String): Boolean = VERSION.matches(version)

    /**
     * Compares two Kodi versions: the dotted numbers first (1.10 is newer than 1.9, a missing number is 0), then the ending:
     * a pre-release ("1.0.0~beta1") is older than the release, any other ending is newer. Used to warn about an older version
     * only, so it does not have to be perfect.
     */
    fun compareVersions(a: String, b: String): Int {
        val (numbersA, endA) = splitVersion(a)
        val (numbersB, endB) = splitVersion(b)
        for (i in 0 until maxOf(numbersA.size, numbersB.size)) {
            val x = numbersA.getOrElse(i) { 0L }
            val y = numbersB.getOrElse(i) { 0L }
            if (x != y) return x.compareTo(y)
        }
        val byRank = rank(endA).compareTo(rank(endB))
        return if (byRank != 0) byRank else endA.compareTo(endB)
    }

    private fun rank(ending: String): Int = when {
        ending.isEmpty() -> 1
        ending.startsWith("~") -> 0
        else -> 2
    }

    private fun splitVersion(version: String): Pair<List<Long>, String> {
        val match = VERSION_NUMBERS.find(version) ?: return Pair(emptyList(), version)
        val numbers = match.groupValues[1].split('.').map { it.toLongOrNull() ?: Long.MAX_VALUE }
        return Pair(numbers, match.groupValues[2])
    }

    /**
     * Null when [name] (the name of an entry of a zip archive, "/" between the parts) is a safe relative path, else why not.
     * A folder entry may end in "/". Nothing absolute, nothing that leaves the folder ("..", a backslash that some systems read
     * as a separator, a drive letter), no control or invisible characters, no empty parts, nothing too long or too deep.
     */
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

    /**
     * True for what is left out of an add-on instead of being written: the screenshots of the store page, the files of version
     * control, what a Mac adds to a zip, compiled Python and the databases that an add-on makes itself (.db).
     */
    fun isSkipped(path: String): Boolean {
        val parts = path.lowercase(Locale.ROOT).split('/')
        for ((index, part) in parts.withIndex()) {
            if (part.startsWith(".git") || part == ".svn" || part == ".hg") return true
            if (index < parts.lastIndex && part in SKIPPED_FOLDERS) return true
        }
        val last = parts.last()
        return last == ".ds_store" || last == "thumbs.db" || last.endsWith(".db") || last.endsWith(".pyc") || last.endsWith(".pyo")
    }

    /** The ending of [path] when it is one of a program (".so", ".exe", ".jar" ...), else null */
    fun programExtension(path: String): String? {
        val last = path.substringAfterLast('/').lowercase(Locale.ROOT)
        val dot = last.lastIndexOf('.')
        if (dot < 0) return null
        val extension = last.substring(dot + 1)
        return if (extension in PROGRAM_EXTENSIONS) extension else null
    }

    /**
     * What kind of program the first bytes of a file show (ELF, a PE file of Windows, Dalvik bytecode, a Java class), else
     * null. The name of a file says nothing, so every file that is written is looked at.
     */
    fun programKind(head: ByteArray, length: Int): String? {
        val n = minOf(length, head.size)
        fun at(i: Int): Int = head[i].toInt() and 0xFF
        if (n >= 4 && at(0) == 0x7F && at(1) == 'E'.code && at(2) == 'L'.code && at(3) == 'F'.code) return "ELF"
        if (n >= 4 && at(0) == 0xCA && at(1) == 0xFE && at(2) == 0xBA && at(3) == 0xBE) return "Java class"
        if (n >= 8 && at(0) == 'd'.code && at(1) == 'e'.code && at(2) == 'x'.code && at(3) == 0x0A &&
            at(4) in '0'.code..'9'.code && at(5) in '0'.code..'9'.code && at(6) in '0'.code..'9'.code && at(7) == 0
        ) return "Dalvik bytecode"
        if (n >= 64 && at(0) == 'M'.code && at(1) == 'Z'.code) {
            val offset = at(0x3C) or (at(0x3D) shl 8) or (at(0x3E) shl 16) or (at(0x3F) shl 24)
            if (offset in 0..(n - 4) && at(offset) == 'P'.code && at(offset + 1) == 'E'.code && at(offset + 2) == 0 && at(offset + 3) == 0) {
                return "Windows program"
            }
        }
        return null
    }

    /** [text] as it can safely go into a message: control and invisible characters replaced, cut to [max] characters */
    fun printable(text: String, max: Int = 60): String {
        val sb = StringBuilder()
        for (ch in text) {
            if (sb.length >= max) {
                sb.append("...")
                break
            }
            val bad = ch < ' ' || ch == '\u007f' || Character.getType(ch) == Character.FORMAT.toInt()
            sb.append(if (bad) '?' else ch)
        }
        return sb.toString()
    }
}
