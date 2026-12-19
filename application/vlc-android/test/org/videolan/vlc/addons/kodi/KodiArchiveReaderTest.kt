package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.Random

class KodiArchiveReaderTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val staging: File get() = File(temp.root, "staging")

    private fun archive(entries: List<Pair<String, ByteArray>>, name: String = "a.kodi"): File = TestSupport.zip(File(temp.root, name), entries)

    private fun extract(
        archive: File,
        limits: KodiLimits = KodiLimits.DEFAULT,
        control: KodiControl = KodiControl.NONE,
        free: (File) -> Long = TestSupport.PLENTY,
        work: File = File(staging, "x-test")
    ): KodiExtractResult = KodiArchiveReader.extract(archive, staging, control, limits, free, work)

    private fun ok(result: KodiExtractResult): KodiExtractResult.Ok {
        assertTrue("expected Ok but got ${describe(result)}", result is KodiExtractResult.Ok)
        return result as KodiExtractResult.Ok
    }

    private fun invalid(result: KodiExtractResult): String {
        assertTrue("expected Invalid but got ${describe(result)}", result is KodiExtractResult.Invalid)
        return (result as KodiExtractResult.Invalid).reason
    }

    private fun describe(result: KodiExtractResult) = when (result) {
        is KodiExtractResult.Ok -> "Ok(${result.addons.map { it.manifest.id }})"
        is KodiExtractResult.Invalid -> "Invalid(${result.reason})"
        is KodiExtractResult.NoSpace -> "NoSpace(${result.needed}, ${result.available})"
        KodiExtractResult.Cancelled -> "Cancelled"
    }

    private fun nothingLeft() {
        assertTrue("the staging area should be empty but holds ${staging.list()?.toList()}", staging.list().isNullOrEmpty())
    }

    private fun bytes(n: Int, seed: Long = 7L) = ByteArray(n).also { Random(seed).nextBytes(it) }

    @Test
    fun aSimpleAddonIsUnpackedIntoAFolderOfItsId() {
        val zip = archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("resources/lib/util.py" to "x = 1\n".toByteArray())))
        val ok = ok(extract(zip))
        assertEquals(File(staging, "x-test"), ok.workDir)
        val addon = ok.addons.single()
        assertEquals("plugin.video.test", addon.manifest.id)
        assertEquals(3, addon.files)
        assertEquals(File(ok.workDir, "plugin.video.test"), addon.dir)
        assertTrue(File(addon.dir, "addon.xml").isFile)
        assertTrue(File(addon.dir, "default.py").isFile)
        assertEquals("x = 1\n", File(addon.dir, "resources/lib/util.py").readText())
    }

    @Test
    fun theZipOfARepositoryWithOneAddonXmlAtTheTopIsTheAddon() {
        val zip = archive(TestSupport.addonEntries("plugin.video.test", prefix = "Test-master/", extra = mapOf("README.md" to "hi".toByteArray())))
        val addon = ok(extract(zip)).addons.single()
        assertEquals("plugin.video.test", addon.manifest.id)
        // the folder of the add-on is named by its id, not by the folder of the zip
        assertEquals("plugin.video.test", addon.dir.name)
        assertTrue(File(addon.dir, "default.py").isFile)
        assertTrue(File(addon.dir, "README.md").isFile)
    }

    @Test
    fun anArchiveWithTheAddonXmlAtItsTopNeedsNoFolder() {
        val zip = archive(TestSupport.addonEntries("plugin.video.test", prefix = ""))
        assertEquals("plugin.video.test", ok(extract(zip)).addons.single().manifest.id)
    }

    @Test
    fun theLayoutOfTheReferenceRepositoryGivesThePluginAndItsContextAddon() {
        // plugin.video.otaku/ + context.otaku/ side by side, and an addon.xml at the top that is a link to the plugin's one
        val entries = ArrayList<Pair<String, ByteArray>>()
        entries.add("Otaku-master/addon.xml" to "plugin.video.otaku/addon.xml".toByteArray())
        entries.add("Otaku-master/README.md" to "readme".toByteArray())
        entries.addAll(TestSupport.addonEntries("plugin.video.otaku", "5.3.6", listOf("script.module.beautifulsoup4", "context.otaku@1.0.34"), prefix = "Otaku-master/plugin.video.otaku/"))
        entries.addAll(TestSupport.addonEntries("context.otaku", "1.0.35", plugin = "context.py", prefix = "Otaku-master/context.otaku/"))
        val ok = ok(extract(archive(entries)))
        assertEquals(listOf("plugin.video.otaku", "context.otaku"), ok.addons.map { it.manifest.id })
        assertTrue(File(ok.workDir, "plugin.video.otaku/default.py").isFile)
        assertTrue(File(ok.workDir, "context.otaku/context.py").isFile)
        // the readme at the top belongs to no add-on, and the link is not written anywhere
        assertFalse(File(ok.workDir, "README.md").exists())
        assertEquals(setOf("plugin.video.otaku", "context.otaku"), ok.workDir.list()!!.toSet())
        assertFalse(File(ok.workDir, "plugin.video.otaku/addon.xml").readText().startsWith("plugin.video.otaku/addon.xml"))
    }

    @Test
    fun anAddonXmlThatIsNoLinkIsNotMistakenForOne() {
        // a short file that is only a name, but of nothing in the archive
        val entries = listOf("addon.xml" to "somewhere/else.xml".toByteArray())
        assertTrue(invalid(extract(archive(entries))).isNotEmpty())
        nothingLeft()
    }

    @Test
    fun whatIsOnlyForDevelopmentIsLeftOut() {
        val zip = archive(
            TestSupport.addonEntries(
                "plugin.video.test",
                extra = mapOf(
                    ".git/config" to "x".toByteArray(),
                    ".gitignore" to "x".toByteArray(),
                    "resources/screenshots/one.jpg" to bytes(100),
                    "lib/__pycache__/x.cpython-311.pyc" to bytes(100),
                    "kept.txt" to "k".toByteArray()
                )
            )
        )
        val addon = ok(extract(zip)).addons.single()
        assertEquals(3, addon.files)
        assertEquals(4, addon.skipped)
        assertFalse(File(addon.dir, ".git").exists())
        assertTrue(File(addon.dir, "kept.txt").isFile)
    }

    @Test
    fun namesThatLeaveTheFolderAreRefusedAndNothingIsWritten() {
        for (bad in listOf("../evil.py", "plugin.video.test/../../evil.py", "/abs/evil.py", "plugin.video.test\\evil.py", "plugin.video.test/a//b.py")) {
            val zip = archive(TestSupport.addonEntries("plugin.video.test") + (bad to "x".toByteArray()), "bad.kodi")
            invalid(extract(zip))
            nothingLeft()
            assertFalse(File(temp.root, "evil.py").exists())
        }
    }

    @Test
    fun aFileThatIsNotAZipIsRefused() {
        val file = File(temp.root, "text.kodi").also { it.writeText("this is not a zip file at all") }
        assertTrue(invalid(extract(file)).contains("zip"))
        nothingLeft()
    }

    @Test
    fun anEmptyOrMissingFileIsRefused() {
        invalid(extract(File(temp.root, "empty.kodi").also { it.createNewFile() }))
        invalid(extract(File(temp.root, "missing.kodi")))
    }

    @Test
    fun aDamagedZipIsRefused() {
        val good = archive(TestSupport.addonEntries("plugin.video.test"))
        val damaged = File(temp.root, "damaged.kodi")
        damaged.writeBytes(good.readBytes().copyOf((good.length() / 2).toInt()))
        invalid(extract(damaged))
        nothingLeft()
    }

    @Test
    fun anArchiveWithoutAnAddonXmlIsRefused() {
        val zip = archive(listOf("readme.txt" to "hi".toByteArray(), "lib/a.py" to "x".toByteArray()))
        assertTrue(invalid(extract(zip)).contains("addon.xml"))
        nothingLeft()
    }

    @Test
    fun aMainFileThatIsNotInTheArchiveIsRefused() {
        // the addon.xml says default.py but the archive has none
        val entries = listOf("plugin.video.test/addon.xml" to TestSupport.addonXml("plugin.video.test").toByteArray())
        assertTrue(invalid(extract(archive(entries, "nomain.kodi"))).contains("default.py"))
        nothingLeft()
    }

    @Test
    fun programsAreRefusedByNameAndByContent() {
        val so = archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("lib/libthing.so" to bytes(50))))
        assertTrue(invalid(extract(so)).contains("program"))
        nothingLeft()
        val elf = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0, 0, 0, 0, 0)
        val disguised = archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("data/notes.txt" to elf)), "elf.kodi")
        assertTrue(invalid(extract(disguised)).contains("ELF"))
        nothingLeft()
    }

    @Test
    fun twoNamesThatDifferOnlyInCapitalsAreRefused() {
        val zip = archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("Data.txt" to "a".toByteArray(), "data.txt" to "b".toByteArray())))
        assertTrue(invalid(extract(zip)).contains("twice"))
        nothingLeft()
    }

    @Test
    fun aFileAndAFolderWithTheSameNameAreRefused() {
        val zip = archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("lib" to "a".toByteArray(), "lib/x.py" to "b".toByteArray())))
        assertTrue(invalid(extract(zip)).contains("both a file and a folder"))
        nothingLeft()
    }

    @Test
    fun twoFoldersForTheSameAddonAreRefused() {
        val entries = TestSupport.addonEntries("plugin.video.test", prefix = "plugin.video.test/") +
            TestSupport.addonEntries("plugin.video.test", prefix = "other/plugin.video.test/")
        assertTrue(invalid(extract(archive(entries))).contains("two folders"))
        nothingLeft()
    }

    @Test
    fun anArchiveWithTooManyAddonsIsRefused() {
        val limits = TestSupport.smallLimits().copy(maxAddons = 2)
        val entries = (1..3).flatMap { TestSupport.addonEntries("script.module.m$it") }
        assertTrue(invalid(extract(archive(entries), limits)).contains("more than 2 add-ons"))
        nothingLeft()
    }

    @Test
    fun theLimitsOnSizeAndCountAreKept() {
        val limits = TestSupport.smallLimits(maxArchiveBytes = 5_000L)
        assertTrue(invalid(extract(archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("big.bin" to bytes(20_000)))), limits)).contains("bigger"))
        val entries = TestSupport.addonEntries("plugin.video.test") + (1..20).map { "plugin.video.test/f$it.txt" to "x".toByteArray() }
        assertTrue(invalid(extract(archive(entries, "many.kodi"), TestSupport.smallLimits(maxEntries = 10))).contains("entries"))
        assertTrue(
            invalid(
                extract(archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("a.bin" to bytes(40_000))), "file.kodi"), TestSupport.smallLimits(maxFileBytes = 30_000L))
            ).contains("bigger")
        )
        assertTrue(
            invalid(
                extract(
                    archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("a.bin" to bytes(40_000), "b.bin" to bytes(40_000))), "sum.kodi"),
                    TestSupport.smallLimits(maxUnpackedBytes = 60_000L)
                )
            ).contains("unpacked")
        )
        nothingLeft()
    }

    @Test
    fun theSizesThatAnArchiveClaimsAreNotBelieved() {
        // The list of the archive says that the big file is tiny; its real size is counted while it is written
        val zip = archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("big.bin" to bytes(100_000))))
        TestSupport.patchDeclaredSize(zip, "plugin.video.test/big.bin", 10)
        val reason = invalid(extract(zip, TestSupport.smallLimits(maxFileBytes = 50_000L)))
        assertTrue(reason, reason.contains("bigger"))
        nothingLeft()
    }

    @Test
    fun anArchiveThatUnpacksToFarMoreThanItsOwnSizeIsRefused() {
        val limits = TestSupport.smallLimits(maxFileBytes = 50_000_000L, maxUnpackedBytes = 100_000_000L).copy(ratioFromBytes = 1_000_000L)
        val zeros = ByteArray(10_000_000)
        val zip = archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("zeros.txt" to zeros)))
        assertTrue(zip.length() < 100_000)
        assertTrue(invalid(extract(zip, limits)).contains("zip bomb"))
        nothingLeft()
    }

    @Test
    fun aBigAddonOfSeveralBlocksIsUnpackedWithItsProgress() {
        val data = bytes(24 * 1024 * 1024)
        val zip = archive(TestSupport.addonEntries("plugin.video.big", extra = mapOf("media/data.bin" to data)))
        val control = TestSupport.RecordingControl()
        val ok = ok(extract(zip, KodiLimits.DEFAULT, control))
        val addon = ok.addons.single()
        assertEquals(data.size.toLong() + File(addon.dir, "addon.xml").length() + File(addon.dir, "default.py").length(), addon.bytes)
        assertEquals(data.size, File(addon.dir, "media/data.bin").length().toInt())
        val events = control.of(KodiPhase.UNPACKING)
        assertTrue(events.size >= 2)
        assertEquals(0L, events.first().second)
        assertEquals(addon.bytes, events.last().second)
        assertEquals(addon.bytes, events.last().third)
        assertTrue(events.zipWithNext().all { (a, b) -> b.second >= a.second })
    }

    @Test
    fun anArchiveThatDoesNotFitInTheFreeSpaceIsRefusedBeforeAnythingIsWritten() {
        val zip = archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("a.bin" to bytes(50_000))))
        val result = extract(zip, TestSupport.smallLimits(), free = { 10_000L })
        assertTrue(describe(result), result is KodiExtractResult.NoSpace)
        result as KodiExtractResult.NoSpace
        assertTrue(result.needed > 50_000L)
        assertEquals(10_000L, result.available)
        nothingLeft()
    }

    @Test
    fun theFreeSpaceIsLookedAtAgainWhileFilesAreWritten() {
        val zip = archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("a.bin" to bytes(50_000))))
        var calls = 0
        // enough at first (the archive says it is small), then the disk fills up
        val result = extract(zip, TestSupport.smallLimits(), free = { if (calls++ == 0) Long.MAX_VALUE / 4 else 10L })
        assertTrue(describe(result), result is KodiExtractResult.NoSpace)
        assertEquals(10L, (result as KodiExtractResult.NoSpace).available)
        nothingLeft()
    }

    @Test
    fun aDiskThatFillsUpIsRecognisedByItsMessage() {
        assertTrue(KodiArchiveReader.isOutOfSpace(IOException("No space left on device")))
        assertTrue(KodiArchiveReader.isOutOfSpace(IOException("write failed: ENOSPC (No space left on device)")))
        assertTrue(KodiArchiveReader.isOutOfSpace(IOException("Disk quota exceeded")))
        assertFalse(KodiArchiveReader.isOutOfSpace(IOException("Permission denied")))
        assertFalse(KodiArchiveReader.isOutOfSpace(IOException()))
    }

    @Test
    fun theUserCanStopALongUnpackingAndNothingIsLeft() {
        val zip = archive(TestSupport.addonEntries("plugin.video.test", extra = mapOf("a.bin" to bytes(150_000))))
        val result = extract(zip, TestSupport.smallLimits(), TestSupport.RecordingControl(cancelAfterCalls = 3))
        assertEquals("Cancelled", describe(result))
        nothingLeft()
        // and before it even starts
        assertEquals("Cancelled", describe(extract(zip, TestSupport.smallLimits(), TestSupport.RecordingControl(cancelAfterCalls = 0))))
        nothingLeft()
    }

    @Test
    fun theArchiveItselfIsNotTouchedByTheReader() {
        val zip = archive(TestSupport.addonEntries("plugin.video.test"))
        val before = zip.readBytes()
        ok(extract(zip))
        assertTrue(zip.isFile)
        assertTrue(before.contentEquals(zip.readBytes()))
    }
}
