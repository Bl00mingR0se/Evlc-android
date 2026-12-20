package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipInputStream

class KodiEngineZipTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun read(bytes: ByteArray): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                out.add(entry.name to zip.readBytes())
            }
        }
        return out
    }

    private fun file(dir: File, path: String, text: String) {
        val f = File(dir, path)
        f.parentFile.mkdirs()
        f.writeText(text)
    }

    @Test
    fun theFilesOfAnAddonGoInWithNamesRelativeToItsFolder() {
        val dir = temp.newFolder("plugin.video.test")
        file(dir, "addon.xml", "<addon/>")
        file(dir, "default.py", "print(1)\n")
        file(dir, "resources/lib/deep/x.py", "x = 1\n")
        file(dir, "resources/empty.txt", "")
        File(dir, "resources/emptyfolder").mkdirs()
        val out = ByteArrayOutputStream()
        val stats = KodiEngineZip.write(dir, out)
        val entries = read(out.toByteArray())
        assertEquals(
            setOf("addon.xml", "default.py", "resources/lib/deep/x.py", "resources/empty.txt", KodiEngineZip.END_MARKER),
            entries.map { it.first }.toSet()
        )
        assertEquals(4, stats.files)
        assertEquals(0, stats.skipped)
        assertEquals(8L + 9L + 6L + 0L, stats.bytes)
        assertArrayEquals("x = 1\n".toByteArray(), entries.first { it.first == "resources/lib/deep/x.py" }.second)
    }

    @Test
    fun theEndMarkerIsTheLastEntryAndEmpty() {
        val dir = temp.newFolder("plugin.video.marker")
        file(dir, "addon.xml", "<addon/>")
        file(dir, "a/b.py", "b")
        file(dir, "z.py", "z")
        val entries = read(ByteArrayOutputStream().also { KodiEngineZip.write(dir, it) }.toByteArray())
        assertEquals(KodiEngineZip.END_MARKER, entries.last().first)
        assertEquals(0, entries.last().second.size)
        assertEquals(1, entries.count { it.first == KodiEngineZip.END_MARKER })
    }

    @Test
    fun linksAndNamesThatAreNotAllowedAreLeftOut() {
        val dir = temp.newFolder("plugin.video.links")
        file(dir, "addon.xml", "<addon/>")
        file(dir, "real/inside.py", "1")
        val outside = temp.newFolder("outside")
        file(outside, "secret.txt", "secret")
        Files.createSymbolicLink(File(dir, "link.txt").toPath(), File(outside, "secret.txt").toPath())
        Files.createSymbolicLink(File(dir, "linkdir").toPath(), outside.toPath())
        file(dir, "bad\\name.py", "backslash")
        val entries = read(ByteArrayOutputStream().also { KodiEngineZip.write(dir, it) }.toByteArray())
        assertEquals(setOf("addon.xml", "real/inside.py", KodiEngineZip.END_MARKER), entries.map { it.first }.toSet())
        assertTrue(entries.none { String(it.second) == "secret" })
    }

    @Test
    fun aFolderThatDoesNotExistGivesAnArchiveWithTheMarkerOnly() {
        val entries = read(ByteArrayOutputStream().also { KodiEngineZip.write(File(temp.root, "nothing"), it) }.toByteArray())
        assertEquals(listOf(KodiEngineZip.END_MARKER), entries.map { it.first })
    }
}
