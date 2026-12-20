package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class KodiStorageTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun file(path: String, size: Int = 10): File {
        val f = File(temp.root, path)
        f.parentFile.mkdirs()
        f.writeBytes(ByteArray(size) { 1 })
        return f
    }

    private fun link(at: String, to: File): File {
        val link = File(temp.root, at)
        link.parentFile.mkdirs()
        try {
            java.nio.file.Files.createSymbolicLink(link.toPath(), to.toPath())
        } catch (e: Exception) {
            assumeNoException("this system makes no links", e)
        }
        return link
    }

    // ---- measuring -------------------------------------------------------------------------------------------------------

    @Test
    fun filesFoldersAndBytesAreCounted() {
        file("a/one.bin", 100)
        file("a/b/two.bin", 250)
        file("a/b/c/three.bin", 1)
        File(temp.root, "a/empty").mkdirs()
        val usage = KodiStorage.measure(File(temp.root, "a"))
        assertEquals(3, usage.files)
        assertEquals(3, usage.folders)
        assertEquals(351, usage.bytes)
        assertTrue(usage.complete)
    }

    @Test
    fun aMissingFolderOrAFileIsEmpty() {
        assertEquals(0, KodiStorage.measure(File(temp.root, "nothing")).bytes)
        val f = file("plain.txt", 50)
        val usage = KodiStorage.measure(f)
        assertEquals(0, usage.bytes)
        assertEquals(0, usage.files)
        assertTrue(usage.complete)
    }

    @Test
    fun aFolderThatIsALinkIsNotEntered() {
        val outside = File(temp.root, "outside")
        file("outside/big.bin", 5000)
        file("data/own.bin", 20)
        link("data/link", outside)
        val usage = KodiStorage.measure(File(temp.root, "data"))
        assertEquals(1, usage.files)
        assertEquals(1, usage.folders)
        assertEquals(20, usage.bytes)
        assertTrue(usage.complete)
        // measuring through a link at the top is no better
        assertEquals(0, KodiStorage.measure(File(temp.root, "data/link")).bytes)
    }

    @Test
    fun aWalkThatIsCancelledOrTooLongSaysItIsNotComplete() {
        for (i in 1..20) file("w/f$i.bin", 1)
        val cancelled = KodiStorage.measure(File(temp.root, "w"), cancelled = { true })
        assertFalse(cancelled.complete)
        val cut = KodiStorage.measure(File(temp.root, "w"), maxEntries = 5)
        assertFalse(cut.complete)
        assertTrue(cut.files <= 5)
        val whole = KodiStorage.measure(File(temp.root, "w"), maxEntries = 20)
        assertTrue(whole.complete)
        assertEquals(20, whole.files)
    }

    // ---- clearing and deleting -------------------------------------------------------------------------------------------

    @Test
    fun clearingKeepsTheNamedEntriesAndTheFolderItself() {
        file("data/settings.xml", 5)
        file("data/cache/a.bin")
        file("data/cache/deep/b.bin")
        file("data/db.sqlite")
        assertTrue(KodiStorage.clear(File(temp.root, "data"), keep = setOf("settings.xml")))
        assertEquals(listOf("settings.xml"), File(temp.root, "data").list()!!.toList())
        assertTrue(KodiStorage.clear(File(temp.root, "data")))
        assertTrue(File(temp.root, "data").isDirectory)
        assertTrue(File(temp.root, "data").list()!!.isEmpty())
    }

    @Test
    fun aKeptNameIsOnlyKeptAtTheTopLevel() {
        file("data/settings.xml", 5)
        file("data/sub/settings.xml", 5)
        assertTrue(KodiStorage.clear(File(temp.root, "data"), keep = setOf("settings.xml")))
        assertTrue(File(temp.root, "data/settings.xml").exists())
        assertFalse(File(temp.root, "data/sub").exists())
    }

    @Test
    fun clearingNeverReachesThroughALink() {
        val outside = File(temp.root, "outside")
        file("outside/precious.txt", 9)
        file("outside/inner/precious2.txt", 9)
        file("data/own.txt")
        link("data/link", outside)
        assertTrue(KodiStorage.clear(File(temp.root, "data")))
        assertTrue(File(temp.root, "data").list()!!.isEmpty())
        assertTrue(File(outside, "precious.txt").exists())
        assertTrue(File(outside, "inner/precious2.txt").exists())
    }

    @Test
    fun clearingThroughALinkAtTheTopDoesNothing() {
        val outside = File(temp.root, "outside")
        file("outside/precious.txt", 9)
        val top = link("data-link", outside)
        assertFalse(KodiStorage.clear(top))
        assertTrue(File(outside, "precious.txt").exists())
    }

    @Test
    fun deletingAFolderWithALinkRemovesOnlyTheLink() {
        val outside = File(temp.root, "outside")
        file("outside/precious.txt", 9)
        file("gone/a/b/c.txt")
        link("gone/a/link", outside)
        assertTrue(KodiStorage.deleteTree(File(temp.root, "gone")))
        assertFalse(File(temp.root, "gone").exists())
        assertTrue(File(outside, "precious.txt").exists())
    }

    @Test
    fun aLinkToAFolderGivenAsTheTargetIsRemovedAndNotFollowed() {
        val outside = File(temp.root, "outside")
        file("outside/precious.txt", 9)
        val l = link("the-link", outside)
        assertTrue(KodiStorage.deleteTree(l))
        assertFalse(l.exists())
        assertTrue(File(outside, "precious.txt").exists())
    }

    @Test
    fun aLinkToNowhereIsRemoved() {
        val l = link("dangling", File(temp.root, "not-there"))
        assertTrue(KodiStorage.deleteTree(l))
        assertFalse(java.nio.file.Files.isSymbolicLink(l.toPath()))
    }

    @Test
    fun deletingWhatIsNotThereIsFine() {
        assertTrue(KodiStorage.deleteTree(File(temp.root, "never-was")))
        assertTrue(KodiStorage.clear(File(temp.root, "never-was")))
    }

    @Test
    fun aVeryDeepFolderIsDeletedWithoutRunningOutOfRoom() {
        var dir = File(temp.root, "deep")
        repeat(120) { dir = File(dir, "d") }
        dir.mkdirs()
        File(dir, "f.txt").writeText("x")
        assertTrue(KodiStorage.deleteTree(File(temp.root, "deep")))
        assertFalse(File(temp.root, "deep").exists())
    }

    @Test
    fun deletingAPlainFile() {
        val f = file("one.txt")
        assertTrue(KodiStorage.deleteTree(f))
        assertFalse(f.exists())
    }

    @Test
    fun clearingGoesOnAfterOneThingWillNotGoAndSaysSo() {
        val dir = File(temp.root, "data")
        val stubborn = file("data/stubborn.bin")
        val other = file("data/other.bin")
        // as the files of this test are the own files of whoever runs it, one that will not go has to be made up
        val wrapped = object : File(dir.path) {
            override fun listFiles(): Array<File>? = arrayOf(object : File(stubborn.path) {
                override fun delete() = false
            }, other)
        }
        assertFalse(KodiStorage.clear(wrapped))
        assertTrue(stubborn.exists())
        assertFalse(other.exists())
    }

    @Test
    fun aFolderThatCannotBeReadIsNotReportedAsDeletedAndKeepsItsContent() {
        val dir = File(temp.root, "locked")
        val inner = file("locked/inner.bin")
        val unreadable = object : File(dir.path) {
            override fun listFiles(): Array<File>? = null
        }
        assertFalse(KodiStorage.deleteTree(unreadable))
        assertTrue(inner.exists())
        assertTrue(dir.exists())
    }

    @Test
    fun aFolderThatIsGoneWhileItIsDeletedIsNoFailure() {
        val gone = object : File(File(temp.root, "vanished").path) {
            override fun isDirectory() = true
            override fun listFiles(): Array<File>? = null
        }
        assertTrue(KodiStorage.deleteTree(gone))
    }

    @Test
    fun aPathThatCannotBeCheckedCountsAsALinkSoItIsNotEntered() {
        // a name with a zero character is no path that the system can look at
        assertTrue(KodiStorage.isFolderLink(File(temp.root, "bad\u0000name")))
        assertFalse(KodiStorage.isFolderLink(temp.root))
    }

    // ---- the room -----------------------------------------------------------------------------------------------------------

    @Test
    fun theRoomThatIsLeftNeverGoesBelowZero() {
        assertEquals(KodiStorage.MAX_DATA_BYTES_PER_ADDON, KodiStorage.roomLeft(0))
        assertEquals(KodiStorage.MAX_DATA_BYTES_PER_ADDON - 1000, KodiStorage.roomLeft(1000))
        assertEquals(0, KodiStorage.roomLeft(KodiStorage.MAX_DATA_BYTES_PER_ADDON))
        assertEquals(0, KodiStorage.roomLeft(KodiStorage.MAX_DATA_BYTES_PER_ADDON + 5))
        assertTrue(KodiStorage.MAX_DATA_BYTES_PER_ADDON >= 1_300_000_000L)
    }
}
