package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class KodiAddonHandlerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val root: File get() = File(temp.root, "kodi")
    private val staging: File get() = File(root, "staging")
    private val problems = ArrayList<String>()

    private fun handler(
        limits: KodiLimits = TestSupport.smallLimits(),
        free: (File) -> Long = TestSupport.PLENTY
    ) = KodiAddonHandler(root, { text, _ -> problems.add(text) }, limits, free)

    private fun bytes(n: Int, seed: Long = 3L) = ByteArray(n).also { Random(seed).nextBytes(it) }

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** An archive in the staging area, as stageCopy would leave it */
    private fun archive(entries: List<Pair<String, ByteArray>>, name: String = "in-test.kodi"): File {
        staging.mkdirs()
        return TestSupport.zip(File(staging, name), entries)
    }

    private fun addon(id: String, version: String = "1.0.0", vararg requires: String, extra: Map<String, ByteArray> = emptyMap()) =
        TestSupport.addonEntries(id, version, requires.toList(), extra)

    private fun prepared(h: KodiAddonHandler, entries: List<Pair<String, ByteArray>>, origin: KodiOrigin = KodiOrigin.Local("a.kodi")): KodiPending {
        val result = h.prepare(archive(entries), origin)
        assertTrue("expected Ok but got ${describe(result)}", result is KodiPrepareResult.Ok)
        return (result as KodiPrepareResult.Ok).pending
    }

    private fun install(h: KodiAddonHandler, entries: List<Pair<String, ByteArray>>): KodiInstallResult.Ok {
        val result = h.commit(prepared(h, entries))
        assertTrue("expected Ok but got ${(result as? KodiInstallResult.Failed)?.reason}", result is KodiInstallResult.Ok)
        return result as KodiInstallResult.Ok
    }

    private fun describe(result: KodiPrepareResult) = when (result) {
        is KodiPrepareResult.Ok -> "Ok"
        is KodiPrepareResult.Invalid -> "Invalid(${result.reason})"
        is KodiPrepareResult.NoSpace -> "NoSpace(${result.needed}, ${result.available})"
        is KodiPrepareResult.Blocked -> "Blocked(${result.reports.joinToString { r -> r.addonId }})"
        KodiPrepareResult.Cancelled -> "Cancelled"
    }

    private fun stagingIsEmpty() {
        assertTrue("the staging area should be empty but holds ${staging.list()?.toList()}", staging.list().isNullOrEmpty())
    }

    // ------------------------------------------------------------------ getting a file into the staging area

    @Test
    fun aCopyIsMadeWithItsChecksumAndSize() {
        val h = handler()
        val data = bytes(300_000)
        val control = TestSupport.RecordingControl()
        val result = h.stageCopy(ByteArrayInputStream(data), data.size.toLong(), control = control)
        assertTrue(result is KodiStageResult.Ok)
        result as KodiStageResult.Ok
        assertEquals(data.size.toLong(), result.bytes)
        assertEquals(sha256(data), result.sha256)
        assertTrue(data.contentEquals(result.file.readBytes()))
        assertEquals(staging.canonicalFile, result.file.parentFile.canonicalFile)
        val events = control.of(KodiPhase.COPYING)
        assertEquals(data.size.toLong(), events.last().second)
        assertEquals(data.size.toLong(), events.last().third)
        h.deleteStagedFile(result.file)
        assertFalse(result.file.exists())
    }

    @Test
    fun aCopyThatIsToldToBeTooBigIsRefusedBeforeTheFirstByte() {
        val h = handler(TestSupport.smallLimits(maxArchiveBytes = 1_000L))
        val result = h.stageCopy(ByteArrayInputStream(ByteArray(10)), expectedBytes = 5_000L)
        assertTrue(result is KodiStageResult.TooBig)
        assertEquals(1_000L, (result as KodiStageResult.TooBig).limit)
        stagingIsEmpty()
    }

    @Test
    fun aCopyThatTurnsOutBiggerThanToldIsStoppedAndDeleted() {
        val h = handler()
        // it says nothing about its length, and gives more than the limit
        val result = h.stageCopy(ByteArrayInputStream(ByteArray(5_000)), expectedBytes = -1L, maxBytes = 1_000L)
        assertTrue(result is KodiStageResult.TooBig)
        stagingIsEmpty()
        // it says that it is small and it is not
        val liar = h.stageCopy(ByteArrayInputStream(ByteArray(5_000)), expectedBytes = 10L, maxBytes = 1_000L)
        assertTrue(liar is KodiStageResult.TooBig)
        stagingIsEmpty()
    }

    @Test
    fun aCopyThatDoesNotFitIsRefusedWithTheNumbers() {
        val h = handler(free = { 500L })
        val result = h.stageCopy(ByteArrayInputStream(ByteArray(10)), expectedBytes = 50_000L)
        assertTrue(result is KodiStageResult.NoSpace)
        result as KodiStageResult.NoSpace
        assertTrue(result.needed >= 50_000L)
        assertEquals(500L, result.available)
        stagingIsEmpty()
    }

    @Test
    fun aDiskThatFillsUpDuringACopyStopsItAndLeavesNothing() {
        var calls = 0
        val h = handler(free = { if (calls++ == 0) Long.MAX_VALUE / 4 else 1L })
        val result = h.stageCopy(ByteArrayInputStream(ByteArray(10_000)), expectedBytes = -1L)
        assertTrue(result is KodiStageResult.NoSpace)
        stagingIsEmpty()
        // or the system says so itself
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("No space left on device")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("No space left on device")
        }
        assertTrue(handler().stageCopy(failing) is KodiStageResult.NoSpace)
        stagingIsEmpty()
    }

    @Test
    fun aCopyThatCannotBeReadFailsAndLeavesNothing() {
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("connection reset")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("connection reset")
        }
        assertTrue(handler().stageCopy(failing) is KodiStageResult.Failed)
        stagingIsEmpty()
    }

    @Test
    fun aCopyCanBeStopped() {
        val h = handler()
        assertTrue(h.stageCopy(ByteArrayInputStream(ByteArray(200_000)), control = TestSupport.RecordingControl(cancelAfterCalls = 0)) is KodiStageResult.Cancelled)
        assertTrue(h.stageCopy(ByteArrayInputStream(ByteArray(300_000)), control = TestSupport.RecordingControl(cancelAfterCalls = 2)) is KodiStageResult.Cancelled)
        stagingIsEmpty()
    }

    // ------------------------------------------------------------------ install

    @Test
    fun anArchiveIsReadThenInstalledThenListed() {
        val h = handler()
        val file = archive(addon("plugin.video.test", "1.2.3", "xbmc.python", extra = mapOf("lib/u.py" to "x = 1".toByteArray())))
        val result = h.prepare(file, KodiOrigin.Local("test.kodi"))
        assertTrue(describe(result), result is KodiPrepareResult.Ok)
        val pending = (result as KodiPrepareResult.Ok).pending
        // the archive is used up as soon as it is unpacked
        assertFalse(file.exists())
        assertEquals(64, pending.sha256.length)
        val candidate = pending.candidates.single()
        assertEquals("plugin.video.test", candidate.manifest.id)
        assertNull(candidate.installed)
        assertNull(candidate.change)
        assertEquals(KodiInstallOrder.STANDALONE, candidate.planned.order)
        assertEquals(pending.totalBytes, candidate.bytes)
        // not installed yet
        assertTrue(h.list().isEmpty())

        val installed = h.commit(pending)
        assertTrue(installed is KodiInstallResult.Ok)
        installed as KodiInstallResult.Ok
        val one = installed.installed.single()
        assertFalse(one.replaced)
        assertNull(one.previousVersion)
        assertEquals("plugin.video.test", one.record.id)
        assertEquals(3, one.record.files)
        assertTrue(one.record.sizeBytes > 0)
        assertEquals("local", one.record.origin)
        assertEquals("test.kodi", one.record.asset)
        assertEquals(pending.sha256, one.record.sha256)
        assertTrue(installed.dependents.isEmpty())

        val list = h.list()
        assertEquals(listOf("plugin.video.test"), list.map { it.id })
        assertTrue(list.single().enabled)
        assertTrue(File(h.addonDir("plugin.video.test")!!, "lib/u.py").isFile)
        assertEquals("plugin.video.test", h.get("plugin.video.test")?.id)
        assertNull(h.get("plugin.video.other"))
        stagingIsEmpty()
        assertTrue(problems.isEmpty())
    }

    @Test
    fun theChecksumOfTheCopyIsKeptAndNotWorkedOutTwice() {
        val h = handler()
        val file = archive(addon("plugin.video.test"))
        val given = "ab".repeat(32)
        val pending = (h.prepare(file, KodiOrigin.Local(), given) as KodiPrepareResult.Ok).pending
        assertEquals(given, pending.sha256)
        h.discard(pending)
    }

    @Test
    fun theChecksumIsWorkedOutWhenItIsNotGiven() {
        val h = handler()
        val file = archive(addon("plugin.video.test"))
        val expected = sha256(file.readBytes())
        val control = TestSupport.RecordingControl()
        val pending = (h.prepare(file, KodiOrigin.Local(), null, control) as KodiPrepareResult.Ok).pending
        assertEquals(expected, pending.sha256)
        assertTrue(control.of(KodiPhase.CHECKING).isNotEmpty())
        h.discard(pending)
    }

    @Test
    fun aFileThatIsNotAnArchiveIsRefusedAndRemovedFromTheStagingArea() {
        val h = handler()
        staging.mkdirs()
        val file = File(staging, "in-text.kodi").also { it.writeText("not a zip") }
        val result = h.prepare(file, KodiOrigin.Local())
        assertTrue(describe(result), result is KodiPrepareResult.Invalid)
        stagingIsEmpty()
        assertTrue(h.list().isEmpty())
    }

    @Test
    fun anArchiveThatDoesNotFitIsToldSoAndLeavesNothing() {
        val h = handler(free = { 2_000L })
        val result = h.prepare(archive(addon("plugin.video.test", extra = mapOf("big.bin" to bytes(100_000)))), KodiOrigin.Local())
        assertTrue(describe(result), result is KodiPrepareResult.NoSpace)
        stagingIsEmpty()
    }

    @Test
    fun anImportCanBeStoppedWhileTheChecksumIsWorkedOutAndWhileUnpacking() {
        val h = handler()
        val entries = addon("plugin.video.test", extra = mapOf("big.bin" to bytes(150_000)))
        assertTrue(h.prepare(archive(entries), KodiOrigin.Local(), null, TestSupport.RecordingControl(cancelAfterCalls = 0)) is KodiPrepareResult.Cancelled)
        stagingIsEmpty()
        assertTrue(h.prepare(archive(entries), KodiOrigin.Local(), "cd".repeat(32), TestSupport.RecordingControl(cancelAfterCalls = 3)) is KodiPrepareResult.Cancelled)
        stagingIsEmpty()
    }

    @Test
    fun saidNoTheUnpackedFilesAreDeleted() {
        val h = handler()
        val pending = prepared(h, addon("plugin.video.test"))
        assertTrue(pending.work.isDirectory)
        h.discard(pending)
        assertFalse(pending.work.exists())
        stagingIsEmpty()
        assertTrue(h.list().isEmpty())
    }

    @Test
    fun unpackedFilesThatAreGoneMakeTheInstallFailAtOnce() {
        val h = handler()
        val pending = prepared(h, addon("plugin.video.test"))
        pending.work.deleteRecursively()
        val result = h.commit(pending)
        assertTrue(result is KodiInstallResult.Failed)
        assertTrue((result as KodiInstallResult.Failed).reason.contains("gone"))
        assertTrue(h.list().isEmpty())
    }

    @Test
    fun anUpdateKeepsTheDataAndWhetherTheAddonWasOn() {
        val h = handler()
        install(h, addon("plugin.video.test", "1.0.0", extra = mapOf("old.txt" to "old".toByteArray())))
        assertTrue(h.setEnabled("plugin.video.test", false).ok)
        val data = File(h.dataDirOf("plugin.video.test")!!, "settings.xml")
        data.parentFile.mkdirs()
        data.writeText("kept")

        val pending = prepared(h, addon("plugin.video.test", "2.0.0", extra = mapOf("new.txt" to "new".toByteArray())))
        val candidate = pending.candidates.single()
        assertEquals("1.0.0", candidate.installed?.version)
        assertEquals(1, candidate.change)
        val result = h.commit(pending) as KodiInstallResult.Ok
        val one = result.installed.single()
        assertTrue(one.replaced)
        assertEquals("1.0.0", one.previousVersion)
        assertEquals("2.0.0", one.record.version)
        assertFalse(one.record.enabled)
        assertEquals("kept", data.readText())
        val dir = h.addonDir("plugin.video.test")!!
        assertFalse(File(dir, "old.txt").exists())
        assertTrue(File(dir, "new.txt").isFile)
        assertEquals("2.0.0", h.list().single().version)
        assertFalse(File(h.addonsDir, ".old-plugin.video.test").exists())
    }

    @Test
    fun theSameVersionAndAnOlderVersionAreToldApart() {
        val h = handler()
        install(h, addon("plugin.video.test", "2.0.0"))
        val same = prepared(h, addon("plugin.video.test", "2.0.0"))
        assertEquals(0, same.candidates.single().change)
        h.discard(same)
        val older = prepared(h, addon("plugin.video.test", "1.0.0"))
        assertEquals(-1, older.candidates.single().change)
        h.discard(older)
    }

    @Test
    fun theSameNameInOtherCapitalsIsRefused() {
        val h = handler()
        install(h, addon("plugin.video.Test"))
        val result = h.prepare(archive(addon("plugin.video.test")), KodiOrigin.Local())
        assertTrue(describe(result), result is KodiPrepareResult.Invalid)
        stagingIsEmpty()
    }

    @Test
    fun anInstallThatCannotWriteTheListGivesTheOldVersionBack() {
        val h = handler()
        install(h, addon("plugin.video.test", "1.0.0", extra = mapOf("old.txt" to "old".toByteArray())))
        // the list of the add-ons cannot be replaced: a folder with something in it is in its way
        val index = File(root, "index.json")
        assertTrue(index.delete())
        index.mkdirs()
        File(index, "block").writeText("x")

        val result = h.commit(prepared(h, addon("plugin.video.test", "2.0.0", extra = mapOf("new.txt" to "new".toByteArray()))))
        assertTrue(result is KodiInstallResult.Failed)
        val dir = h.addonDir("plugin.video.test")!!
        assertTrue(File(dir, "old.txt").isFile)
        assertFalse(File(dir, "new.txt").exists())
        assertTrue(File(dir, "addon.xml").readText().contains("version=\"1.0.0\""))
        assertFalse(File(h.addonsDir, ".old-plugin.video.test").exists())
        stagingIsEmpty()
    }

    // ------------------------------------------------------------------ dependencies first, add-on first, together

    @Test
    fun theModuleFirstThenTheAddonWorksAtOnce() {
        val h = handler()
        val module = install(h, addon("script.module.m", "1.0.0", "xbmc.python"))
        assertEquals(KodiInstallOrder.STANDALONE, module.installed.single().planned.order)
        val plugin = install(h, addon("plugin.video.a", "1.0.0", "xbmc.python", "script.module.m"))
        val planned = plugin.installed.single().planned
        assertEquals(KodiInstallOrder.DEPENDENCIES_FIRST, planned.order)
        assertEquals(KodiReadiness.READY, planned.outlook.readiness)
        assertTrue(plugin.dependents.isEmpty())
        assertEquals(KodiReadiness.READY, h.graph().outlookOf("plugin.video.a")!!.readiness)
    }

    @Test
    fun theAddonFirstWaitsAndTheModuleThatComesLaterUnlocksIt() {
        val h = handler()
        val plugin = install(h, addon("plugin.video.a", "1.0.0", "xbmc.python", "script.module.m"))
        val planned = plugin.installed.single().planned
        assertEquals(KodiInstallOrder.ADDON_FIRST, planned.order)
        assertEquals(KodiReadiness.WAITING, planned.outlook.readiness)
        assertEquals(listOf("script.module.m"), planned.outlook.needs.map { it.id })
        assertEquals(KodiReadiness.WAITING, h.graph().outlookOf("plugin.video.a")!!.readiness)

        val module = install(h, addon("script.module.m", "1.0.0", "xbmc.python"))
        val change = module.dependents.single()
        assertEquals("plugin.video.a", change.record.id)
        assertTrue(change.unlocked)
        assertEquals(KodiReadiness.READY, h.graph().outlookOf("plugin.video.a")!!.readiness)
    }

    @Test
    fun theAddonAndItsModuleInOneArchiveAreTogether() {
        val h = handler()
        val result = install(h, addon("plugin.video.a", "1.0.0", "script.module.m") + addon("script.module.m", "1.0.0", "xbmc.python"))
        assertEquals(setOf("plugin.video.a", "script.module.m"), result.installed.map { it.record.id }.toSet())
        val plugin = result.installed.first { it.record.id == "plugin.video.a" }
        assertEquals(KodiInstallOrder.TOGETHER, plugin.planned.order)
        assertEquals(KodiReadiness.READY, plugin.planned.outlook.readiness)
        assertEquals(listOf("script.module.m"), plugin.planned.inSameArchive)
        assertTrue(result.dependents.isEmpty())
    }

    @Test
    fun theReadingOfAnArchiveAlreadyTellsHowTheAddonWouldStand() {
        val h = handler()
        val pending = prepared(h, addon("plugin.video.a", "1.0.0", "script.module.m", "script.module.n"))
        val planned = pending.candidates.single().planned
        assertEquals(KodiInstallOrder.ADDON_FIRST, planned.order)
        assertEquals(listOf("script.module.m", "script.module.n"), planned.outlook.needs.map { it.id })
        h.discard(pending)
    }

    // ------------------------------------------------------------------ remove, turn on and off

    @Test
    fun removingAModuleStopsWhatNeededItAndIsToldBeforehand() {
        val h = handler()
        install(h, addon("script.module.m", "1.0.0"))
        install(h, addon("plugin.video.a", "1.0.0", "script.module.m"))
        val data = File(h.dataDirOf("script.module.m")!!, "x.txt")
        data.parentFile.mkdirs()
        data.writeText("x")

        val preview = h.previewRemove("script.module.m")
        assertEquals(listOf("plugin.video.a"), preview.map { it.record.id })
        assertTrue(preview.single().stopped)
        assertEquals(2, h.list().size)

        val removed = h.remove("script.module.m")
        assertTrue(removed.ok)
        assertEquals(listOf("plugin.video.a"), removed.affected.map { it.record.id })
        assertTrue(removed.affected.single().stopped)
        assertEquals(listOf("plugin.video.a"), h.list().map { it.id })
        assertFalse(h.addonDir("script.module.m")!!.exists())
        assertFalse(data.exists())
        assertEquals(KodiReadiness.WAITING, h.graph().outlookOf("plugin.video.a")!!.readiness)
        assertEquals(listOf("script.module.m"), h.graph().outlookOf("plugin.video.a")!!.needs.map { it.id })
    }

    @Test
    fun removingAnAddOnNeverReachesOutOfItsDataFolderThroughALink() {
        val h = handler()
        install(h, addon("plugin.video.a"))
        val outside = temp.newFolder("outside")
        File(outside, "precious.txt").writeText("keep me")
        val data = h.dataDirOf("plugin.video.a")!!
        data.mkdirs()
        File(data, "own.txt").writeText("x")
        try {
            java.nio.file.Files.createSymbolicLink(File(data, "link").toPath(), outside.toPath())
        } catch (e: Exception) {
            org.junit.Assume.assumeNoException("this system makes no links", e)
        }
        assertTrue(h.remove("plugin.video.a").ok)
        assertFalse(data.exists())
        assertEquals("keep me", File(outside, "precious.txt").readText())
    }

    @Test
    fun removingWhatIsNotThereOrIsNotAnIdChangesNothing() {
        val h = handler()
        install(h, addon("plugin.video.a"))
        assertFalse(h.remove("plugin.video.nothing").ok)
        assertFalse(h.remove("../plugin.video.a").ok)
        assertFalse(h.remove("").ok)
        assertEquals(1, h.list().size)
    }

    @Test
    fun turningAModuleOffStopsWhatNeedsItAndOnAgainUnlocksIt() {
        val h = handler()
        install(h, addon("script.module.m"))
        install(h, addon("plugin.video.a", "1.0.0", "script.module.m"))

        val preview = h.previewEnabled("script.module.m", false)
        assertTrue(preview.single().stopped)
        val off = h.setEnabled("script.module.m", false)
        assertTrue(off.ok)
        assertTrue(off.affected.single().stopped)
        assertFalse(h.get("script.module.m")!!.enabled)
        assertEquals(listOf("script.module.m"), h.graph().outlookOf("plugin.video.a")!!.needs.map { it.id })

        val on = h.setEnabled("script.module.m", true)
        assertTrue(on.ok)
        assertTrue(on.affected.single().unlocked)
        assertTrue(h.get("script.module.m")!!.enabled)
    }

    @Test
    fun switchingToWhatItAlreadyIsDoesNothingAndAnUnknownAddonIsNotOk() {
        val h = handler()
        install(h, addon("plugin.video.a"))
        val same = h.setEnabled("plugin.video.a", true)
        assertTrue(same.ok)
        assertTrue(same.affected.isEmpty())
        assertFalse(h.setEnabled("plugin.video.nothing", false).ok)
    }

    @Test
    fun dependentsAreFoundByWhatTheyNeed() {
        val h = handler()
        install(h, addon("script.module.m"))
        install(h, addon("plugin.video.a", "1.0.0", "script.module.m"))
        install(h, addon("plugin.video.b", "1.0.0", "xbmc.python"))
        assertEquals(listOf("plugin.video.a"), h.dependentsOf("script.module.m").map { it.id })
        assertTrue(h.dependentsOf("plugin.video.b").isEmpty())
    }

    // ------------------------------------------------------------------ the list is the folders

    @Test
    fun aFolderWithoutARecordIsStillAnAddonAndARecordWithoutAFolderIsNot() {
        val h = handler()
        install(h, addon("plugin.video.a"))
        install(h, addon("plugin.video.b"))
        // the list is lost
        assertTrue(File(root, "index.json").delete())
        assertEquals(listOf("plugin.video.a", "plugin.video.b"), h.list().map { it.id })
        assertEquals("local", h.list().first().origin)
        // a folder that is taken away leaves a record that is not shown
        install(h, addon("plugin.video.c"))
        assertTrue(File(h.addonsDir, "plugin.video.c").deleteRecursively())
        assertFalse(h.list().any { it.id == "plugin.video.c" })
    }

    @Test
    fun aFolderThatIsNotNamedByItsIdIsNotAnAddon() {
        val h = handler()
        val folder = File(h.addonsDir, "plugin.video.liar")
        folder.mkdirs()
        File(folder, "addon.xml").writeText(TestSupport.addonXml("plugin.video.other"))
        assertTrue(h.list().isEmpty())
    }

    // ------------------------------------------------------------------ the lock and the long work

    @Test
    fun theListStaysUsableWhileABigArchiveIsBeingUnpacked() {
        val h = handler()
        install(h, addon("plugin.video.installed"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val control = object : KodiControl {
            private var calls = 0
            override fun isCancelled(): Boolean {
                // in the middle of the files: after the start and the first file of the add-on were written
                if (++calls == 4) {
                    entered.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
                return false
            }

            override fun onProgress(phase: KodiPhase, done: Long, total: Long) {}
        }
        val outcome = AtomicReference<KodiPrepareResult>()
        val worker = Thread { outcome.set(h.prepare(archive(addon("plugin.video.big", extra = mapOf("a.bin" to bytes(100_000)))), KodiOrigin.Local(), "ef".repeat(32), control)) }
        worker.start()
        try {
            assertTrue(entered.await(30, TimeUnit.SECONDS))
            // the unpacking waits inside its work; the list, the switch and a removal must not wait for it
            val answered = CountDownLatch(1)
            val seen = AtomicReference<List<String>>()
            Thread {
                seen.set(h.list().map { it.id })
                h.setEnabled("plugin.video.installed", false)
                h.setEnabled("plugin.video.installed", true)
                answered.countDown()
            }.start()
            assertTrue("the list waited for the unpacking", answered.await(10, TimeUnit.SECONDS))
            assertEquals(listOf("plugin.video.installed"), seen.get())
            assertTrue(worker.isAlive)
        } finally {
            release.countDown()
            worker.join(30_000)
        }
        val result = outcome.get()
        assertTrue(describe(result), result is KodiPrepareResult.Ok)
        h.discard((result as KodiPrepareResult.Ok).pending)
    }

    // ------------------------------------------------------------------ sweeping

    @Test
    fun oldLeftoversOfTheStagingAreSweptAndNewOnesStay() {
        val h = handler()
        staging.mkdirs()
        val old = File(staging, "in-old.kodi").also { it.writeText("old"); it.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L) }
        val oldFolder = File(staging, "x-old").also { it.mkdirs(); File(it, "f").writeText("x"); it.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L) }
        val fresh = File(staging, "in-fresh.kodi").also { it.writeText("fresh") }
        h.sweep()
        assertFalse(old.exists())
        assertFalse(oldFolder.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun whatAJobStillWorksWithIsNotSweptEvenWhenItIsOld() {
        val h = handler()
        val staged = (h.stageCopy(ByteArrayInputStream(bytes(2_000))) as KodiStageResult.Ok).file
        staged.setLastModified(System.currentTimeMillis() - 5 * 60 * 60 * 1000L)
        h.sweep()
        assertTrue("a file that waits for the user was swept", staged.exists())
        // after a day nobody waits any more
        h.sweep(now = System.currentTimeMillis() + KodiAddonHandler.ACTIVE_MAX_AGE_MILLIS + 60_000L)
        assertFalse(staged.exists())
    }

    @Test
    fun anUnpackedFolderThatWaitsForTheAnswerIsNotSwept() {
        val h = handler()
        val pending = prepared(h, addon("plugin.video.a"))
        pending.work.setLastModified(System.currentTimeMillis() - 5 * 60 * 60 * 1000L)
        h.sweep()
        assertTrue(pending.work.isDirectory)
        assertTrue(h.commit(pending) is KodiInstallResult.Ok)
        assertEquals(listOf("plugin.video.a"), h.list().map { it.id })
    }

    @Test
    fun aStagedFileThatIsDeletedIsNotKeptSafeAnyMore() {
        val h = handler()
        val staged = (h.stageCopy(ByteArrayInputStream(bytes(2_000))) as KodiStageResult.Ok).file
        h.deleteStagedFile(staged)
        assertFalse(staged.exists())
        // a file with the same name that turns up later is an ordinary one
        staged.writeText("again")
        staged.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L)
        h.sweep()
        assertFalse(staged.exists())
    }

    @Test
    fun theOldVersionOfAnInterruptedUpdateIsBroughtBackAndOtherLeftoversAreRemoved() {
        val h = handler()
        h.addonsDir.mkdirs()
        // an update died after the old folder was moved aside and before the new one was in place
        val aside = File(h.addonsDir, ".old-plugin.video.a")
        aside.mkdirs()
        File(aside, "addon.xml").writeText(TestSupport.addonXml("plugin.video.a"))
        // an update that died later: both are there, the new one wins
        val both = File(h.addonsDir, "plugin.video.b").also { it.mkdirs(); File(it, "addon.xml").writeText(TestSupport.addonXml("plugin.video.b")) }
        File(h.addonsDir, ".old-plugin.video.b").also { it.mkdirs(); File(it, "x").writeText("x") }
        File(h.addonsDir, ".gone-plugin.video.c").also { it.mkdirs(); File(it, "x").writeText("x") }
        File(h.addonsDir, ".tmp-plugin.video.d").also { it.mkdirs() }
        h.sweep()
        assertTrue(File(h.addonsDir, "plugin.video.a/addon.xml").isFile)
        assertFalse(aside.exists())
        assertTrue(both.isDirectory)
        assertFalse(File(h.addonsDir, ".old-plugin.video.b").exists())
        assertFalse(File(h.addonsDir, ".gone-plugin.video.c").exists())
        assertFalse(File(h.addonsDir, ".tmp-plugin.video.d").exists())
        assertEquals(listOf("plugin.video.a", "plugin.video.b"), h.list().map { it.id })
    }

    // ------------------------------------------------------------------ names and places

    @Test
    fun foldersAreOnlyGivenForValidIds() {
        val h = handler()
        assertNotNull(h.addonDir("plugin.video.a"))
        assertNotNull(h.dataDirOf("plugin.video.a"))
        assertNull(h.addonDir("../x"))
        assertNull(h.dataDirOf("a/b"))
        assertNull(h.addonDir(""))
        // not the folder that the standard add-ons of the app live in
        assertFalse(h.addonsDir.canonicalPath.contains("/files/addons/kodi"))
        assertEquals(File(root, "addons").canonicalPath, h.addonsDir.canonicalPath)
    }

    @Test
    fun theChecksumOfAFileIsTheOneOfItsContent() {
        val file = temp.newFile("sum.bin")
        val data = bytes(200_000)
        file.writeBytes(data)
        assertEquals(sha256(data), KodiAddonHandler.sha256(file))
    }
}
