package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class KodiIndexTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun store(): Pair<KodiIndexStore, File> {
        val file = File(temp.root, "kodi/index.json")
        return KodiIndexStore(file) to file
    }

    @Test
    fun originsAreLabelsThatAreChecked() {
        assertEquals("local", KodiOrigin.Local("x.kodi").encode())
        assertEquals("github:Goldenfreddy0703/Otaku", KodiOrigin.GitHub("Goldenfreddy0703", "Otaku", "master", null).encode())
        assertTrue(KodiOrigin.isValidEncoded("local"))
        assertTrue(KodiOrigin.isValidEncoded("github:a/b.c_d-e"))
        assertFalse(KodiOrigin.isValidEncoded("github:a"))
        assertFalse(KodiOrigin.isValidEncoded("github:a/b/c"))
        assertFalse(KodiOrigin.isValidEncoded("github:-a/b"))
        assertFalse(KodiOrigin.isValidEncoded("github:a/.."))
        assertFalse(KodiOrigin.isValidEncoded("github:a/b c"))
        assertFalse(KodiOrigin.isValidEncoded("https://x"))
        assertFalse(KodiOrigin.isValidEncoded(""))
        assertFalse(KodiOrigin.isValidOwner("a".repeat(40)))
        assertTrue(KodiOrigin.isValidOwner("a".repeat(39)))
    }

    @Test
    fun aMissingListIsEmptyAndNotDamaged() {
        val (store, _) = store()
        val loaded = store.load()
        assertTrue(loaded.records.isEmpty())
        assertFalse(loaded.damaged)
    }

    @Test
    fun recordsKeepEverythingOnTheWayThroughTheFile() {
        val (store, _) = store()
        val sha = "ab".repeat(32)
        val record = TestSupport.record("plugin.video.otaku", "5.3.6", true, "script.module.a@1.2", "script.module.b?").copy(
            name = "Otaku \"video\"", provider = "Team", summary = "line\nbreak", origin = "github:Goldenfreddy0703/Otaku",
            ref = "master", asset = "otaku.zip", sha256 = sha, installedAt = 1234567890123L, hasService = true,
            sizeBytes = 3L * 1024 * 1024 * 1024, files = 9876
        )
        assertTrue(store.save(listOf(record, TestSupport.record("script.module.a", "1.2.0", false))))
        val loaded = store.load()
        assertFalse(loaded.damaged)
        assertEquals(2, loaded.records.size)
        assertEquals(record, loaded.records[0])
        assertFalse(loaded.records[1].enabled)
        assertEquals(3L * 1024 * 1024 * 1024, loaded.records[0].sizeBytes)
    }

    @Test
    fun dependenciesKeepTheirVersionAndOptionalMark() {
        val (store, _) = store()
        store.save(listOf(TestSupport.record("plugin.video.x", "1.0.0", true, "script.module.a@1.2", "script.module.b?", "script.module.c@2.0?")))
        val requires = store.load().records.single().requires
        assertEquals(KodiDependency("script.module.a", "1.2", false), requires[0])
        assertEquals(KodiDependency("script.module.b", null, true), requires[1])
        assertEquals(KodiDependency("script.module.c", "2.0", true), requires[2])
    }

    @Test
    fun theFirstVersionOfTheListWithPlainIdsIsStillRead() {
        val (store, file) = store()
        file.parentFile.mkdirs()
        file.writeText(
            """{"format":1,"addons":[{"id":"plugin.video.old","name":"Old","version":"1.0.0","origin":"local","enabled":true,
            "requires":["script.module.a","xbmc.python"],"plugin":true,"service":false}]}"""
        )
        val loaded = store.load()
        assertFalse(loaded.damaged)
        val record = loaded.records.single()
        assertEquals(listOf("script.module.a", "xbmc.python"), record.requires.map { it.id })
        assertTrue(record.requires.none { it.optional })
        assertEquals(0L, record.sizeBytes)
        assertEquals(0, record.files)
    }

    @Test
    fun badEntriesAreLeftOutAndTheRestIsKept() {
        val (store, file) = store()
        file.parentFile.mkdirs()
        file.writeText(
            """{"format":1,"addons":[
            {"id":"plugin.video.good","version":"1.0.0"},
            {"id":"../evil","version":"1.0.0"},
            {"id":"plugin.video.noversion"},
            {"version":"1.0.0"},
            "just a string",
            {"id":"plugin.video.good","version":"2.0.0"},
            {"id":"plugin.video.odd","version":"1.0.0","origin":"https://elsewhere","sha256":"not a hash","size":-5,"files":-3,
             "requires":[{"id":"bad id"},{"id":"script.module.ok","version":"x y"},5]}
            ]}"""
        )
        val loaded = store.load()
        assertFalse(loaded.damaged)
        assertEquals(listOf("plugin.video.good", "plugin.video.odd"), loaded.records.map { it.id })
        // the first of two with the same id wins
        assertEquals("1.0.0", loaded.records[0].version)
        val odd = loaded.records[1]
        assertEquals("local", odd.origin)
        assertNull(odd.sha256)
        assertEquals(0L, odd.sizeBytes)
        assertEquals(0, odd.files)
        assertEquals(listOf("script.module.ok"), odd.requires.map { it.id })
        assertNull(odd.requires[0].version)
    }

    @Test
    fun aDamagedListIsEmptyAndSaysSo() {
        val (store, file) = store()
        file.parentFile.mkdirs()
        file.writeText("{ this is not json")
        assertTrue(store.load().damaged)
        assertTrue(store.load().records.isEmpty())
        file.writeText("[1,2,3]")
        assertTrue(store.load().damaged)
        file.writeText("{\"format\":1}")
        assertTrue(store.load().damaged)
    }

    @Test
    fun aListThatIsTooBigIsNotRead() {
        val (store, file) = store()
        file.parentFile.mkdirs()
        file.writeText("{\"format\":1,\"addons\":[]}" + " ".repeat((KodiIndexStore.MAX_FILE_BYTES + 10).toInt()))
        assertTrue(store.load().damaged)
    }

    @Test
    fun saveReplacesTheOldListAndLeavesNoTemporaryFile() {
        val (store, file) = store()
        assertTrue(store.save(listOf(TestSupport.record("plugin.video.a"))))
        assertTrue(store.save(listOf(TestSupport.record("plugin.video.b"))))
        assertEquals(listOf("plugin.video.b"), store.load().records.map { it.id })
        assertFalse(File(file.parentFile, "index.json.tmp").exists())
    }

    @Test
    fun theIdsThatMustBeInstalledLeaveOutWhatTheAppProvidesAndWhatIsOptional() {
        val record = TestSupport.record("plugin.video.x", "1.0.0", true, "xbmc.python@3.0.1", "kodi.resource.images", "script.module.a", "script.module.b?")
        assertEquals(listOf("script.module.a"), record.neededIds)
    }
}
