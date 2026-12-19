package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.Random

class KodiImporterTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val root: File get() = File(temp.root, "kodi")
    private val staging: File get() = File(root, "staging")

    private fun handler(limits: KodiLimits = TestSupport.smallLimits(), free: (File) -> Long = TestSupport.PLENTY) =
        KodiAddonHandler(root, { _, _ -> }, limits, free)

    private fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val file = TestSupport.zip(File(temp.root, "made.zip"), entries)
        return file.readBytes()
    }

    private fun bytes(n: Int) = ByteArray(n).also { Random(5).nextBytes(it) }

    private fun nothingLeft() = assertTrue("left in staging: ${staging.list()?.toList()}", staging.list().isNullOrEmpty())

    @Test
    fun aGoodFileIsReadyForTheAnswerOfTheUser() {
        val data = zipBytes(TestSupport.addonEntries("plugin.video.test", "2.0.0", listOf("script.module.m")))
        val control = TestSupport.RecordingControl()
        val result = KodiImporter.fromStream(handler(), ByteArrayInputStream(data), data.size.toLong(), KodiOrigin.Local("x.kodi"), control)
        assertTrue(result is KodiImportResult.Ready)
        val pending = (result as KodiImportResult.Ready).pending
        assertEquals("plugin.video.test", pending.candidates.single().manifest.id)
        assertEquals(KodiInstallOrder.ADDON_FIRST, pending.candidates.single().planned.order)
        // every phase told how far it was
        assertTrue(control.of(KodiPhase.COPYING).isNotEmpty())
        assertTrue(control.of(KodiPhase.UNPACKING).isNotEmpty())
        // only the unpacked folder is left, and it goes with the answer
        assertEquals(1, staging.list()!!.size)
        handler().discard(pending)
        nothingLeft()
    }

    @Test
    fun theWholeWayEndsInAnInstall() {
        val h = handler()
        val data = zipBytes(TestSupport.addonEntries("plugin.video.test"))
        val ready = KodiImporter.fromStream(h, ByteArrayInputStream(data), -1L, KodiOrigin.Local("x.kodi")) as KodiImportResult.Ready
        assertTrue(h.commit(ready.pending) is KodiInstallResult.Ok)
        assertEquals(listOf("plugin.video.test"), h.list().map { it.id })
        nothingLeft()
    }

    @Test
    fun aFileThatIsNotAnArchiveIsInvalidAndLeavesNothing() {
        val result = KodiImporter.fromStream(handler(), ByteArrayInputStream("hello".toByteArray()), 5L, KodiOrigin.Local("x.kodi"))
        assertTrue(result is KodiImportResult.Invalid)
        nothingLeft()
    }

    @Test
    fun anArchiveWithoutAnAddonIsInvalidAndLeavesNothing() {
        val data = zipBytes(listOf("readme.txt" to "hi".toByteArray()))
        val result = KodiImporter.fromStream(handler(), ByteArrayInputStream(data), data.size.toLong(), KodiOrigin.Local())
        assertTrue(result is KodiImportResult.Invalid)
        nothingLeft()
    }

    @Test
    fun aFileThatIsTooBigIsToldWithTheLimit() {
        val small = TestSupport.smallLimits(maxArchiveBytes = 1_000L)
        val told = KodiImporter.fromStream(handler(small), ByteArrayInputStream(ByteArray(10)), 5_000L, KodiOrigin.Local())
        assertEquals(1_000L, (told as KodiImportResult.TooBig).limitBytes)
        // and one that does not tell its size
        val silent = KodiImporter.fromStream(handler(small), ByteArrayInputStream(ByteArray(5_000)), -1L, KodiOrigin.Local())
        assertTrue(silent is KodiImportResult.TooBig)
        nothingLeft()
    }

    @Test
    fun aPhoneWithoutRoomIsToldTheNumbers() {
        val data = zipBytes(TestSupport.addonEntries("plugin.video.test"))
        val result = KodiImporter.fromStream(handler(free = { 100L }), ByteArrayInputStream(data), data.size.toLong(), KodiOrigin.Local())
        assertTrue(result is KodiImportResult.NoSpace)
        assertEquals(100L, (result as KodiImportResult.NoSpace).availableBytes)
        assertTrue(result.neededBytes > 100L)
        nothingLeft()
    }

    @Test
    fun theUserCanStopItInEitherPhase() {
        val data = zipBytes(TestSupport.addonEntries("plugin.video.test", extra = mapOf("big.bin" to bytes(150_000))))
        assertEquals(KodiImportResult.Cancelled, KodiImporter.fromStream(handler(), ByteArrayInputStream(data), data.size.toLong(), KodiOrigin.Local(), TestSupport.RecordingControl(cancelAfterCalls = 0)))
        nothingLeft()
        // the copy is done after the first few blocks: stop later, in the unpacking
        val later = KodiImporter.fromStream(handler(), ByteArrayInputStream(data), data.size.toLong(), KodiOrigin.Local(), TestSupport.RecordingControl(cancelAfterCalls = 8))
        assertEquals(KodiImportResult.Cancelled, later)
        nothingLeft()
    }

    @Test
    fun aSourceThatBreaksIsFailedAndLeavesNothing() {
        val broken = object : InputStream() {
            override fun read(): Int = throw java.io.IOException("connection reset")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw java.io.IOException("connection reset")
        }
        assertTrue(KodiImporter.fromStream(handler(), broken, -1L, KodiOrigin.Local()) is KodiImportResult.Failed)
        nothingLeft()
    }
}
