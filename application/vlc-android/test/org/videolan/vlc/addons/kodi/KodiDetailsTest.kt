package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class KodiDetailsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun file(root: File, path: String, text: String = "x"): File {
        val f = File(root, path)
        f.parentFile.mkdirs()
        f.writeText(text)
        return f
    }

    private fun po(language: String, vararg strings: Pair<Int, String>): String =
        "msgid \"\"\nmsgstr \"\"\n\"Language: $language\\n\"\n\n" + strings.joinToString("\n") { "msgctxt \"#${it.first}\"\nmsgid \"${it.second}\"\nmsgstr \"\"\n" }

    private val settingsXml = "<?xml version=\"1.0\" ?>\n<settings version=\"1\"><section id=\"plugin.video.test\">" +
        "<category id=\"general\" label=\"30000\"><group id=\"1\" label=\"30001\">" +
        "<setting id=\"quality\" type=\"integer\" label=\"30002\"><level>0</level><default>1</default><control type=\"spinner\" format=\"integer\"/></setting>" +
        "<setting id=\"user\" type=\"string\" label=\"30003\"><level>0</level><default></default><control type=\"edit\" format=\"string\"/></setting>" +
        "</group></category>" +
        "<category id=\"more\" label=\"30004\"><group id=\"2\"/>" +
        "<group id=\"4\"><setting id=\"extra\" type=\"boolean\" label=\"30005\"><level>0</level><default>true</default><control type=\"toggle\"/></setting></group></category>" +
        "</section></settings>"

    /** An add-on folder and its data folder, with some of everything */
    private fun fullAddon(): Pair<File, File> {
        val addon = temp.newFolder("addons", "plugin.video.test")
        val data = temp.newFolder("data", "plugin.video.test")
        file(addon, "resources/language/resource.language.en_gb/strings.po", po("en_GB", 30000 to "General", 30001 to "Quality", 30002 to "Name"))
        file(addon, "resources/language/resource.language.it_it/strings.po", po("it_IT", 30000 to "Generale"))
        file(addon, "resources/settings.xml", settingsXml)
        file(addon, "resources/skins/Default/1080i/Home.xml",
            "<window>" + (1..3).joinToString("") { "<textcolor>FFFFFFFF</textcolor>" } + "<focusedcolor>deepskyblue</focusedcolor>" +
                (1..3).joinToString("") { "<texture colordiffuse=\"FF101010\">white.png</texture>" } + "</window>")
        file(addon, "default.py", "print('hello')")
        file(data, KodiSettingsStore.FILE_NAME, "<settings version=\"2\"><setting id=\"quality\">3</setting><setting id=\"user\">me</setting></settings>")
        file(data, "cache/a.bin", "0123456789")
        file(data, "cache/deep/b.bin", "0123456789")
        return addon to data
    }

    @Test
    fun theDetailsOfAFullAddOn() {
        val (addon, data) = fullAddon()
        val details = KodiDetails.read(addon, data, "it_it")!!
        assertEquals(listOf("en_gb", "it_it"), details.languages.available)
        assertEquals("it_it", details.languages.used)
        // the three texts of English, one of them replaced by the Italian one
        assertEquals(3, details.languages.texts)
        val settings = details.settings as KodiSettingsInfo.Present
        assertEquals(3, settings.settings)
        assertEquals(2, settings.categories)
        assertEquals(3, settings.groups)
        assertEquals(0, settings.skipped)
        assertEquals(2, details.saved)
        assertEquals(true, details.theme.dark)
        assertEquals(KodiColor.WHITE, details.theme.colors[KodiTheme.TEXT])
        assertEquals(argb(0xFF00BFFF), details.theme.colors[KodiTheme.PRIMARY])
        assertEquals(argb(0xFF101010), details.theme.colors[KodiTheme.BACKGROUND])
        assertTrue(details.files.complete)
        assertEquals(5, details.files.files)
        assertEquals(7, details.files.folders)
        assertEquals(KodiStorage.measure(addon).bytes, details.files.bytes)
        assertEquals(3, details.data.files)
        assertEquals(2, details.data.folders)
        assertTrue(details.data.complete)
        assertTrue(details.data.bytes >= 20)
    }

    private fun argb(value: Long) = value.toInt()

    @Test
    fun theButtonsAreOnlyOfferedWhenTheyWouldDoSomething() {
        val (addon, data) = fullAddon()
        val full = KodiDetails.read(addon, data, null)!!
        assertTrue(full.hasSettingsFile)
        assertFalse(full.hasDamagedCopy)
        assertTrue(full.canClear)
        assertTrue(full.canReset)

        // only the settings file is there: nothing to clear, but the settings can be reset
        KodiDetails.clearSaved(data)
        val onlySettings = KodiDetails.read(addon, data, null)!!
        assertTrue(onlySettings.hasSettingsFile)
        assertFalse(onlySettings.canClear)
        assertTrue(onlySettings.canReset)

        // a damaged copy alone can be reset (removed), and also cleared
        KodiDetails.resetSettings(data)
        file(data, KodiSettingsStore.FILE_NAME + KodiSettingsStore.DAMAGED_SUFFIX, "old")
        val damagedOnly = KodiDetails.read(addon, data, null)!!
        assertFalse(damagedOnly.hasSettingsFile)
        assertTrue(damagedOnly.hasDamagedCopy)
        assertTrue(damagedOnly.canClear)
        assertTrue(damagedOnly.canReset)

        // nothing at all
        KodiDetails.resetSettings(data)
        val empty = KodiDetails.read(addon, data, null)!!
        assertFalse(empty.hasSettingsFile)
        assertFalse(empty.hasDamagedCopy)
        assertFalse(empty.canClear)
        assertFalse(empty.canReset)

        // an empty folder inside the data folder is something to clear
        File(data, "empty-folder").mkdirs()
        assertTrue(KodiDetails.read(addon, data, null)!!.canClear)
    }

    @Test
    fun aCountThatStoppedEarlyMayHideMoreToClear() {
        val addon = temp.newFolder("plugin.video.cut")
        val data = temp.newFolder("cut-data")
        val usage = KodiStorage.Usage(1L, 0L, 10L, false)
        val details = KodiDetails(
            KodiLanguageInfo(emptyList(), null, 0), KodiSettingsInfo.None, 0, KodiTheme.EMPTY,
            KodiStorage.measure(addon), usage, hasSettingsFile = true, hasDamagedCopy = false
        )
        assertTrue(details.canClear)
        val whole = KodiDetails(
            KodiLanguageInfo(emptyList(), null, 0), KodiSettingsInfo.None, 0, KodiTheme.EMPTY,
            KodiStorage.measure(addon), KodiStorage.Usage(1L, 0L, 10L, true), hasSettingsFile = true, hasDamagedCopy = false
        )
        assertFalse(whole.canClear)
        assertTrue(data.isDirectory)
    }

    @Test
    fun theLanguageThatWasAskedForIsTheOneShown() {
        val (addon, data) = fullAddon()
        assertEquals("en_gb", KodiDetails.read(addon, data, null)!!.languages.used)
        assertEquals("en_gb", KodiDetails.read(addon, data, "fr_fr")!!.languages.used)
        assertEquals("it_it", KodiDetails.read(addon, data, "it")!!.languages.used)
    }

    @Test
    fun anAddOnWithNothingInItGivesEmptyDetails() {
        val addon = temp.newFolder("plugin.video.empty")
        val data = File(temp.root, "no-data-yet")
        val details = KodiDetails.read(addon, data, "en_gb")!!
        assertTrue(details.languages.available.isEmpty())
        assertNull(details.languages.used)
        assertEquals(0, details.languages.texts)
        assertTrue(details.settings === KodiSettingsInfo.None)
        assertEquals(0, details.saved)
        assertTrue(details.theme.isEmpty)
        assertEquals(0, details.files.files)
        assertEquals(0, details.data.files)
        assertEquals(0, details.data.bytes)
        assertTrue(details.data.complete)
    }

    @Test
    fun settingsInTheOldFormatOrDamagedAreSaidSo() {
        val legacy = temp.newFolder("legacy")
        file(legacy, "resources/settings.xml", "<settings><setting id=\"a\" type=\"text\" label=\"1\" default=\"x\"/></settings>")
        assertTrue(KodiDetails.read(legacy, File(temp.root, "d1"), null)!!.settings === KodiSettingsInfo.Legacy)
        val broken = temp.newFolder("broken")
        file(broken, "resources/settings.xml", "<settings version=\"1\"><section")
        val info = KodiDetails.read(broken, File(temp.root, "d2"), null)!!.settings
        assertTrue(info is KodiSettingsInfo.Invalid)
        assertTrue((info as KodiSettingsInfo.Invalid).reason.isNotEmpty())
    }

    @Test
    fun aDamagedFileOfSavedSettingsCountsAsNothingSaved() {
        val (addon, data) = fullAddon()
        file(data, KodiSettingsStore.FILE_NAME, "not xml at all <<<")
        assertEquals(0, KodiDetails.read(addon, data, null)!!.saved)
    }

    @Test
    fun stoppingGivesNothing() {
        val (addon, data) = fullAddon()
        assertNull(KodiDetails.read(addon, data, null) { true })
        // asked again and again, it gives nothing whenever the answer turned to yes, wherever that was
        for (stopAt in 1..80) {
            var asked = 0
            val result = KodiDetails.read(addon, data, null) { ++asked >= stopAt }
            if (asked >= stopAt) assertNull("stop at $stopAt", result)
        }
        assertNotNull(KodiDetails.read(addon, data, null))
    }

    @Test
    fun theLongWalksAreAskedWhetherToStop() {
        val addon = temp.newFolder("plugin.video.big")
        val data = temp.newFolder("big-data")
        for (i in 1..30) {
            file(addon, "resources/skins/Default/1080i/f$i.xml", "<window><textcolor>FFFFFFFF</textcolor></window>")
            file(addon, "resources/extra/d$i/x.txt")
        }
        var asked = 0
        assertNotNull(KodiDetails.read(addon, data, null) { asked++; false })
        // the skin files are asked about one by one (30), the folders of the add-on one by one (62), the data folder once, and the end
        assertTrue("asked only $asked times", asked >= 60)
        // a stop in the middle of them gives nothing
        var count = 0
        assertNull(KodiDetails.read(addon, data, null) { ++count > 40 })
    }

    @Test
    fun settingsThatCannotBeUsedAreCounted() {
        val addon = temp.newFolder("plugin.video.skip")
        val one = "<setting id=\"ok\" type=\"boolean\"><level>0</level><default>true</default><control type=\"toggle\"/></setting>"
        file(addon, "resources/settings.xml", "<settings version=\"1\"><section id=\"s\"><category id=\"c\"><group id=\"g\">" +
            one + one + "<setting id=\"notype\"><level>0</level></setting></group></category></section></settings>")
        val info = KodiDetails.read(addon, File(temp.root, "none-yet"), null)!!.settings as KodiSettingsInfo.Present
        assertEquals(1, info.settings)
        assertEquals(2, info.skipped)
    }

    // ---- clearing -----------------------------------------------------------------------------------------------------------------

    @Test
    fun clearingTheSavedDataKeepsTheSettings() {
        val (_, data) = fullAddon()
        file(data, KodiSettingsStore.FILE_NAME + KodiSettingsStore.DAMAGED_SUFFIX, "old")
        assertTrue(KodiDetails.clearSaved(data))
        assertEquals(listOf(KodiSettingsStore.FILE_NAME), data.list()!!.toList())
        assertTrue(data.isDirectory)
    }

    @Test
    fun clearingNeverReachesThroughALink() {
        val (_, data) = fullAddon()
        val outside = temp.newFolder("outside")
        file(outside, "precious.txt", "keep")
        try {
            java.nio.file.Files.createSymbolicLink(File(data, "link").toPath(), outside.toPath())
        } catch (e: Exception) {
            assumeNoException("this system makes no links", e)
        }
        assertTrue(KodiDetails.clearSaved(data))
        assertEquals("keep", File(outside, "precious.txt").readText())
    }

    @Test
    fun resettingTheSettingsRemovesTheSavedValuesAndTheDamagedCopyButNothingElse() {
        val (addon, data) = fullAddon()
        file(data, KodiSettingsStore.FILE_NAME + KodiSettingsStore.DAMAGED_SUFFIX, "old")
        assertTrue(KodiDetails.resetSettings(data))
        assertFalse(File(data, KodiSettingsStore.FILE_NAME).exists())
        assertFalse(File(data, KodiSettingsStore.FILE_NAME + KodiSettingsStore.DAMAGED_SUFFIX).exists())
        assertTrue(File(data, "cache/a.bin").exists())
        assertEquals(0, KodiDetails.read(addon, data, null)!!.saved)
        // nothing to reset is fine too
        assertTrue(KodiDetails.resetSettings(data))
        assertTrue(KodiDetails.resetSettings(File(temp.root, "never-was")))
    }

    @Test
    fun resettingTellsWhenEitherFileCouldNotBeRemovedAndStillTriesTheOther() {
        for (failing in listOf(KodiSettingsStore.FILE_NAME, KodiSettingsStore.FILE_NAME + KodiSettingsStore.DAMAGED_SUFFIX)) {
            val data = temp.newFolder("reset-" + failing)
            file(data, KodiSettingsStore.FILE_NAME)
            file(data, KodiSettingsStore.FILE_NAME + KodiSettingsStore.DAMAGED_SUFFIX)
            val asked = ArrayList<String>()
            val result = KodiDetails.resetSettings(data) { target ->
                asked.add(target.name)
                if (target.name == failing) false else KodiStorage.deleteTree(target)
            }
            assertFalse("$failing failed", result)
            assertEquals(listOf(KodiSettingsStore.FILE_NAME, KodiSettingsStore.FILE_NAME + KodiSettingsStore.DAMAGED_SUFFIX), asked)
            // the one that could be removed is gone, the other was left
            for (name in asked) assertEquals(name == failing, File(data, name).exists())
        }
    }

    @Test
    fun theNamesOfTheSettingsFileAreTheOnesTheStoreWrites() {
        val (_, data) = fullAddon()
        val store = KodiSettingsStore(File(data, KodiSettingsStore.FILE_NAME))
        assertEquals(mapOf("quality" to "3", "user" to "me"), store.load().values)
        assertEquals("settings.xml", KodiSettingsStore.FILE_NAME)
        assertEquals(".bad", KodiSettingsStore.DAMAGED_SUFFIX)
    }
}
