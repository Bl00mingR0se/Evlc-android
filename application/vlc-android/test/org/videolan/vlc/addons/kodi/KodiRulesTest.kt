package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KodiRulesTest {
    @Test
    fun idsFollowTheRules() {
        assertTrue(KodiRules.isValidId("plugin.video.otaku"))
        assertTrue(KodiRules.isValidId("script.module.BeautifulSoup4"))
        assertTrue(KodiRules.isValidId("context.otaku"))
        assertFalse(KodiRules.isValidId("ab"))
        assertFalse(KodiRules.isValidId("has space"))
        assertFalse(KodiRules.isValidId("-leading.dash"))
        assertFalse(KodiRules.isValidId(".hidden"))
        assertFalse(KodiRules.isValidId("a/b"))
        assertFalse(KodiRules.isValidId("a".repeat(101)))
    }

    @Test
    fun versionsFollowTheRules() {
        assertTrue(KodiRules.isValidVersion("5.3.6"))
        assertTrue(KodiRules.isValidVersion("1.0.0~beta1"))
        assertFalse(KodiRules.isValidVersion(""))
        assertFalse(KodiRules.isValidVersion("1 0"))
        assertFalse(KodiRules.isValidVersion("../1"))
    }

    @Test
    fun versionsAreComparedNumberByNumber() {
        assertTrue(KodiRules.compareVersions("1.10", "1.9") > 0)
        assertTrue(KodiRules.compareVersions("5.3.6", "5.3.10") < 0)
        assertEquals(0, KodiRules.compareVersions("1.0", "1.0.0"))
        assertEquals(0, KodiRules.compareVersions("2.0.1", "2.0.1"))
        assertTrue(KodiRules.compareVersions("3.0.1", "3.0.0") > 0)
    }

    @Test
    fun aPreReleaseIsOlderThanTheReleaseAndAnyOtherEndingIsNewer() {
        assertTrue(KodiRules.compareVersions("1.0.0~beta1", "1.0.0") < 0)
        assertTrue(KodiRules.compareVersions("1.0.0", "1.0.0~beta1") > 0)
        assertTrue(KodiRules.compareVersions("1.0.0-1", "1.0.0") > 0)
    }

    @Test
    fun goodEntryNamesPass() {
        assertNull(KodiRules.checkEntryName("addon.xml"))
        assertNull(KodiRules.checkEntryName("resources/lib/utils.py"))
        assertNull(KodiRules.checkEntryName("resources/"))
        assertNull(KodiRules.checkEntryName("a/b/c/d/e/f/g/h/i/j/k.txt"))
    }

    @Test
    fun badEntryNamesAreRefused() {
        assertNotNull(KodiRules.checkEntryName(""))
        assertNotNull(KodiRules.checkEntryName("/etc/passwd"))
        assertNotNull(KodiRules.checkEntryName("../evil"))
        assertNotNull(KodiRules.checkEntryName("a/../../b"))
        assertNotNull(KodiRules.checkEntryName("a/./b"))
        assertNotNull(KodiRules.checkEntryName("a\\b"))
        assertNotNull(KodiRules.checkEntryName("C:/windows/x"))
        assertNotNull(KodiRules.checkEntryName("a//b"))
        assertNotNull(KodiRules.checkEntryName("a/\u0001b"))
        assertNotNull(KodiRules.checkEntryName("a/\u200Bb"))
        assertNotNull(KodiRules.checkEntryName("x".repeat(KodiRules.MAX_PATH_LENGTH + 1)))
        assertNotNull(KodiRules.checkEntryName("a".repeat(KodiRules.MAX_SEGMENT_LENGTH + 1)))
        assertNotNull(KodiRules.checkEntryName((1..KodiRules.MAX_DEPTH + 1).joinToString("/") { "d" } + "/f.txt"))
    }

    @Test
    fun whatIsSkippedIsNotNeededToRun() {
        assertTrue(KodiRules.isSkipped(".git/config"))
        assertTrue(KodiRules.isSkipped("a/.gitignore"))
        assertTrue(KodiRules.isSkipped("resources/screenshots/one.jpg"))
        assertTrue(KodiRules.isSkipped("lib/__pycache__/x.cpython-311.pyc"))
        assertTrue(KodiRules.isSkipped("lib/x.pyc"))
        assertTrue(KodiRules.isSkipped("cache/Textures13.db"))
        assertTrue(KodiRules.isSkipped(".DS_Store"))
        assertTrue(KodiRules.isSkipped("__MACOSX/._x"))
        assertFalse(KodiRules.isSkipped("default.py"))
        assertFalse(KodiRules.isSkipped("resources/lib/database.py"))
        assertFalse(KodiRules.isSkipped("resources/screenshots.py"))
    }

    @Test
    fun programsAreRecognisedByName() {
        assertEquals("so", KodiRules.programExtension("lib/libx.so"))
        assertEquals("exe", KodiRules.programExtension("tools/Setup.EXE"))
        assertEquals("jar", KodiRules.programExtension("a.jar"))
        assertNull(KodiRules.programExtension("default.py"))
        assertNull(KodiRules.programExtension("README"))
    }

    @Test
    fun programsAreRecognisedByTheirFirstBytes() {
        val elf = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0)
        assertEquals("ELF", KodiRules.programKind(elf, elf.size))
        val clazz = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(), 0, 0, 0, 52)
        assertEquals("Java class", KodiRules.programKind(clazz, clazz.size))
        val dex = "dex\n035\u0000".toByteArray(Charsets.ISO_8859_1)
        assertEquals("Dalvik bytecode", KodiRules.programKind(dex, dex.size))
        val pe = ByteArray(128)
        pe[0] = 'M'.code.toByte(); pe[1] = 'Z'.code.toByte(); pe[0x3C] = 0x40
        pe[0x40] = 'P'.code.toByte(); pe[0x41] = 'E'.code.toByte()
        assertEquals("Windows program", KodiRules.programKind(pe, pe.size))
        val text = "import xbmc\n".toByteArray()
        assertNull(KodiRules.programKind(text, text.size))
        assertNull(KodiRules.programKind(ByteArray(0), 0))
    }

    @Test
    fun printableTextHasNothingThatCanHideOrBreakAMessage() {
        assertEquals("a?b", KodiRules.printable("a\u0001b"))
        assertEquals("a?b", KodiRules.printable("a\u202Eb"))
        val cut = KodiRules.printable("x".repeat(100), 10)
        assertEquals("x".repeat(10) + "...", cut)
    }

    @Test
    fun theLimitsFitAnAddonOfAGigabyte() {
        assertTrue(KodiRules.MAX_ARCHIVE_BYTES >= 1024L * 1024 * 1024)
        assertTrue(KodiRules.MAX_FILE_BYTES >= 1024L * 1024 * 1024)
        assertTrue(KodiRules.MAX_UNPACKED_BYTES >= 2 * KodiRules.MAX_ARCHIVE_BYTES)
        assertTrue(KodiRules.MAX_ADDONS_PER_ARCHIVE >= 32)
    }

    @Test
    fun theLimitsFitAWholeKodiSetUp() {
        // a Kodi that was measured on a phone: 1.21 GB, made by an installer that unpacks a skin and dozens of add-ons
        assertTrue(KodiRules.MAX_UNPACKED_BYTES >= 1_300_000_000L)
        assertTrue(KodiRules.MAX_ENTRIES >= 100_000)
        assertTrue(KodiRules.MAX_ADDONS_PER_ARCHIVE >= 256)
        assertNull(KodiRules.checkEntryName((1..KodiRules.MAX_DEPTH).joinToString("/") { "d" } + "/f.txt"))
        assertNotNull(KodiRules.checkEntryName((1..KodiRules.MAX_DEPTH + 1).joinToString("/") { "d" } + "/f.txt"))
    }
}
