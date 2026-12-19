package org.videolan.vlc.addons.kodi

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What the tests of the Kodi area build their archives and records from */
object TestSupport {
    /**
     * The text of an addon.xml. [requires] entries are "id", "id@1.2.3" (the version it asks for), and a trailing "?" for an optional
     * one ("id?" or "id@1.2.3?").
     */
    fun addonXml(
        id: String,
        version: String = "1.0.0",
        requires: List<String> = emptyList(),
        plugin: String? = "default.py",
        service: Boolean = false,
        name: String = id
    ): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
        sb.append("<addon id=\"$id\" name=\"$name\" provider-name=\"Tests\" version=\"$version\">\n")
        sb.append("  <requires>\n")
        sb.append("    <import addon=\"xbmc.python\" version=\"3.0.1\"/>\n")
        for (spec in requires) {
            val optional = spec.endsWith("?")
            val body = spec.removeSuffix("?")
            val dependency = body.substringBefore('@')
            val minimum = if (body.contains('@')) body.substringAfter('@') else null
            sb.append("    <import addon=\"$dependency\"")
            if (minimum != null) sb.append(" version=\"$minimum\"")
            if (optional) sb.append(" optional=\"true\"")
            sb.append("/>\n")
        }
        sb.append("  </requires>\n")
        if (plugin != null) {
            sb.append("  <extension point=\"xbmc.python.pluginsource\" library=\"$plugin\"><provides>video</provides></extension>\n")
        }
        if (service) sb.append("  <extension point=\"xbmc.service\" library=\"service.py\"/>\n")
        sb.append("  <extension point=\"xbmc.addon.metadata\"><summary lang=\"en_GB\">$name summary</summary>")
        sb.append("<assets><icon>icon.png</icon></assets></extension>\n")
        sb.append("</addon>\n")
        return sb.toString()
    }

    /** The entries of a folder-style add-on: <id>/addon.xml, its main file and [extra] files (path inside the add-on to content) */
    fun addonEntries(
        id: String,
        version: String = "1.0.0",
        requires: List<String> = emptyList(),
        extra: Map<String, ByteArray> = emptyMap(),
        plugin: String? = "default.py",
        prefix: String = "$id/"
    ): List<Pair<String, ByteArray>> {
        val entries = ArrayList<Pair<String, ByteArray>>()
        entries.add(prefix + "addon.xml" to addonXml(id, version, requires, plugin).toByteArray())
        if (plugin != null) entries.add(prefix + plugin to "print('hello')\n".toByteArray())
        for ((path, content) in extra) entries.add(prefix + path to content)
        return entries
    }

    /** Writes a zip archive. A name that ends with "/" is a folder (its content is ignored). */
    fun zip(file: File, entries: List<Pair<String, ByteArray>>): File {
        file.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) zip.write(content)
                zip.closeEntry()
            }
        }
        return file
    }

    /**
     * Changes the size that the list of entries of a zip (its central directory) gives for one entry: an archive that lies about what
     * it holds. The entry itself is left as it is.
     */
    fun patchDeclaredSize(file: File, entryName: String, newSize: Long) {
        val bytes = file.readBytes()
        fun u16(at: Int) = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
        fun u32(at: Int) = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
        var end = bytes.size - 22
        while (end >= 0 && !(u32(end) == 0x06054b50L)) end--
        require(end >= 0) { "not a zip" }
        var at = u32(end + 16).toInt()
        repeat(u16(end + 10)) {
            require(u32(at) == 0x02014b50L) { "damaged list" }
            val nameLength = u16(at + 28)
            val name = String(bytes, at + 46, nameLength, Charsets.UTF_8)
            if (name == entryName) {
                for (k in 0 until 4) bytes[at + 24 + k] = ((newSize shr (8 * k)) and 0xFF).toByte()
                file.writeBytes(bytes)
                return
            }
            at += 46 + nameLength + u16(at + 30) + u16(at + 32)
        }
        throw IllegalArgumentException("no entry $entryName")
    }

    fun record(
        id: String,
        version: String = "1.0.0",
        enabled: Boolean = true,
        vararg requires: String
    ): KodiRecord = KodiRecord(
        id = id, name = id, version = version, provider = "", summary = "", origin = "local", ref = null, asset = null,
        sha256 = null, installedAt = 0L, enabled = enabled,
        requires = requires.map { spec ->
            val optional = spec.endsWith("?")
            val body = spec.removeSuffix("?")
            KodiDependency(body.substringBefore('@'), if (body.contains('@')) body.substringAfter('@') else null, optional)
        },
        isPlugin = true, hasService = false
    )

    /** Free space that a test says the phone has */
    val PLENTY: (File) -> Long = { Long.MAX_VALUE / 4 }

    /** Small limits so that the tests do not have to write much: nothing is checked against the real gigabytes here */
    fun smallLimits(
        maxArchiveBytes: Long = 1_000_000L,
        maxEntries: Int = 100,
        maxFileBytes: Long = 200_000L,
        maxUnpackedBytes: Long = 1_000_000L,
        reserve: Long = 1_000L,
        floor: Long = 500L,
        checkEvery: Long = 1_000L
    ) = KodiLimits(
        maxArchiveBytes = maxArchiveBytes, maxEntries = maxEntries, maxFileBytes = maxFileBytes, maxUnpackedBytes = maxUnpackedBytes,
        maxAddons = 8, freeSpaceReserveBytes = reserve, freeSpaceFloorBytes = floor, freeSpaceCheckEveryBytes = checkEvery,
        ratioFromBytes = 8L * 1024 * 1024, maxRatio = 200L
    )

    /** A control that remembers what it was told and can be set to cancel */
    class RecordingControl(var cancelAfterCalls: Int = Int.MAX_VALUE) : KodiControl {
        val events = ArrayList<Triple<KodiPhase, Long, Long>>()
        private var calls = 0

        override fun isCancelled(): Boolean {
            calls++
            return calls > cancelAfterCalls
        }

        override fun onProgress(phase: KodiPhase, done: Long, total: Long) {
            synchronized(events) { events.add(Triple(phase, done, total)) }
        }

        fun of(phase: KodiPhase): List<Triple<KodiPhase, Long, Long>> = synchronized(events) { events.filter { it.first == phase } }
    }
}
