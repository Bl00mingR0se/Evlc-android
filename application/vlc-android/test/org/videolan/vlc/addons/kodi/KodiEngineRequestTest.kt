package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class KodiEngineRequestTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun rec(id: String, enabled: Boolean = true, vararg requires: String) = TestSupport.record(id, "1.0.0", enabled, *requires)

    // ---- which add-ons go to the engine -----------------------------------------------------------------------------------------

    @Test
    fun theAddonComesFirstThenWhatItNeedsEachOnce() {
        val records = listOf(
            rec("plugin.video.a", true, "script.module.b", "script.module.c", "xbmc.python@3.0.1"),
            rec("script.module.b", true, "script.module.c"),
            rec("script.module.c")
        )
        val plan = KodiEngineRequest.plan(records, "plugin.video.a")
        assertEquals(listOf("plugin.video.a", "script.module.b", "script.module.c"), plan.ids)
        assertTrue(plan.ready)
        assertTrue(plan.missing.isEmpty() && plan.turnedOff.isEmpty() && !plan.tooMany)
    }

    @Test
    fun anOptionalAddonGoesAlongWhenItIsThereAndIsNeverMissed() {
        val without = KodiEngineRequest.plan(listOf(rec("plugin.video.a", true, "script.module.o?")), "plugin.video.a")
        assertEquals(listOf("plugin.video.a"), without.ids)
        assertTrue(without.ready)
        val with = KodiEngineRequest.plan(listOf(rec("plugin.video.a", true, "script.module.o?"), rec("script.module.o")), "plugin.video.a")
        assertEquals(listOf("plugin.video.a", "script.module.o"), with.ids)
        val off = KodiEngineRequest.plan(listOf(rec("plugin.video.a", true, "script.module.o?"), rec("script.module.o", false)), "plugin.video.a")
        assertEquals(listOf("plugin.video.a"), off.ids)
        assertTrue(off.ready)
    }

    @Test
    fun whatIsMissingOrTurnedOffIsReportedAndTheAddonIsNotReady() {
        val plan = KodiEngineRequest.plan(
            listOf(rec("plugin.video.a", true, "script.module.b", "script.module.c"), rec("script.module.c", false)),
            "plugin.video.a"
        )
        assertEquals(listOf("plugin.video.a"), plan.ids)
        assertEquals(listOf("script.module.b"), plan.missing)
        assertEquals(listOf("script.module.c"), plan.turnedOff)
        assertFalse(plan.ready)
        assertEquals("not imported: script.module.b; turned off: script.module.c", plan.problems())
        assertEquals("", KodiEngineRequest.plan(listOf(rec("plugin.video.a")), "plugin.video.a").problems())
    }

    @Test
    fun anAddonThatIsNotThereOrTurnedOffCannotRun() {
        val none = KodiEngineRequest.plan(emptyList(), "plugin.video.x")
        assertTrue(none.ids.isEmpty())
        assertEquals(listOf("plugin.video.x"), none.missing)
        assertFalse(none.ready)
        val off = KodiEngineRequest.plan(listOf(rec("plugin.video.x", false)), "plugin.video.x")
        assertEquals(listOf("plugin.video.x"), off.turnedOff)
        assertFalse(off.ready)
    }

    @Test
    fun aCircleOfNeedsEndsAndAVeryLongChainIsReported() {
        val circle = KodiEngineRequest.plan(listOf(rec("plugin.video.a", true, "script.module.b"), rec("script.module.b", true, "plugin.video.a")), "plugin.video.a")
        assertEquals(listOf("plugin.video.a", "script.module.b"), circle.ids)
        assertTrue(circle.ready)
        val chain = (0 until 40).map { rec("script.module.m$it", true, "script.module.m${it + 1}") }
        val long = KodiEngineRequest.plan(chain, "script.module.m0")
        assertEquals(KodiEngineRequest.MAX_ADDONS, long.ids.size)
        assertTrue(long.tooMany)
        assertFalse(long.ready)
    }

    @Test
    fun theStampChangesWithEveryInstall() {
        val a = TestSupport.record("plugin.video.a")
        assertEquals("1.0.0|0|0|", KodiEngineRequest.stampOf(a))
        assertTrue(KodiEngineRequest.stampOf(a) != KodiEngineRequest.stampOf(a.copy(installedAt = 5L)))
        assertTrue(KodiEngineRequest.stampOf(a) != KodiEngineRequest.stampOf(a.copy(version = "1.0.1")))
        assertTrue(KodiEngineRequest.stampOf(a) != KodiEngineRequest.stampOf(a.copy(sha256 = "ab")))
    }

    // ---- what is read from the files -------------------------------------------------------------------------------------------

    private fun addonWithFiles(): Pair<File, File> {
        val dir = temp.newFolder("addons", "plugin.video.test")
        File(dir, "addon.xml").writeText(TestSupport.addonXml("plugin.video.test", plugin = "main.py", name = "Test add-on"))
        File(dir, "resources").mkdirs()
        File(dir, "resources/settings.xml").writeText(
            "<settings version=\"1\"><section id=\"plugin.video.test\"><category id=\"c\" label=\"1\"><group id=\"g\">" +
                "<setting id=\"perpage\" type=\"integer\"><default>20</default></setting>" +
                "<setting id=\"history\" type=\"boolean\"/>" +
                "<setting id=\"title\" type=\"string\"><default>x</default></setting>" +
                "</group></category></section></settings>"
        )
        File(dir, "resources/language/resource.language.en_gb").mkdirs()
        File(dir, "resources/language/resource.language.en_gb/strings.po").writeText(
            "msgid \"\"\nmsgstr \"\"\n\"Language: en_GB\\n\"\n\nmsgctxt \"#30000\"\nmsgid \"Search\"\nmsgstr \"\"\n"
        )
        val data = temp.newFolder("data", "plugin.video.test")
        return dir to data
    }

    @Test
    fun aPartHasTheSettingsTheStringsAndTheFactsOfTheAddon() {
        val (dir, data) = addonWithFiles()
        File(data, "settings.xml").writeText("<settings version=\"2\"><setting id=\"perpage\">30</setting><setting id=\"unknown\">u</setting></settings>")
        val part = KodiEngineRequest.part(dir, data, TestSupport.record("plugin.video.test"), "en_gb")
        assertEquals("plugin.video.test", part.id)
        assertEquals("Test add-on", part.name)
        assertEquals("main.py", part.entry)
        assertNull(part.library)
        // what the person chose wins over the default of the file; what they never chose shows the default; an unknown key is kept
        assertEquals(mapOf("perpage" to "30", "history" to "false", "title" to "x", "unknown" to "u"), part.settings)
        assertEquals(mapOf(30000 to "Search"), part.strings)
        assertEquals("Tests", part.info["author"])
        assertEquals("Test add-on summary", part.info["summary"])
    }

    @Test
    fun anAddonWithoutSettingsOrTextsStillGivesAPart() {
        val dir = temp.newFolder("plugin.video.bare")
        File(dir, "addon.xml").writeText(TestSupport.addonXml("plugin.video.bare"))
        val part = KodiEngineRequest.part(dir, File(temp.root, "data/plugin.video.bare"), TestSupport.record("plugin.video.bare"), null)
        assertTrue(part.settings.isEmpty())
        assertTrue(part.strings.isEmpty())
        // a broken addon.xml: the part is made from the record
        File(dir, "addon.xml").writeText("not xml")
        val broken = KodiEngineRequest.part(dir, File(temp.root, "data/plugin.video.bare"), TestSupport.record("plugin.video.bare"), null)
        assertEquals("plugin.video.bare", broken.name)
        assertNull(broken.entry)
    }

    @Test
    fun aModuleHasALibraryAndNoEntry() {
        val dir = temp.newFolder("script.module.m")
        File(dir, "addon.xml").writeText("<addon id=\"script.module.m\" name=\"M\" version=\"2.0.0\" provider-name=\"P\"><extension point=\"xbmc.python.module\" library=\"lib\"/></addon>")
        val part = KodiEngineRequest.part(dir, File(temp.root, "data/script.module.m"), TestSupport.record("script.module.m"), null)
        assertEquals("lib", part.library)
        assertNull(part.entry)
        assertEquals("2.0.0", part.version)
    }

    // ---- the request ------------------------------------------------------------------------------------------------------------

    @Test
    fun theRequestHasTheShapeThatTheEngineReads() {
        val main = KodiEngineRequest.Part("plugin.video.a", "A", "1.0.0", "default.py", null, mapOf("k" to "v"), mapOf(30000 to "Search", 30001 to "Say \"hi\""), mapOf("author" to "Me"))
        val module = KodiEngineRequest.Part("script.module.b", "B", "2.0.0", null, "lib", emptyMap(), emptyMap(), emptyMap())
        val root = KodiJson.parse(KodiEngineRequest.json("plugin://plugin.video.a/?x=1", 1, false, "plugin.video.a", listOf(main, module))!!) as Map<*, *>
        assertEquals("plugin://plugin.video.a/?x=1", root["url"])
        assertEquals(1L, root["handle"])
        assertEquals(false, root["resume"])
        assertEquals("plugin.video.a", root["addon"])
        val addons = root["addons"] as Map<*, *>
        assertEquals(listOf("plugin.video.a", "script.module.b"), addons.keys.toList())
        val a = addons["plugin.video.a"] as Map<*, *>
        assertEquals("default.py", a["entry"])
        assertFalse(a.containsKey("library"))
        assertEquals(mapOf("k" to "v"), a["settings"])
        // the ids of the strings are text in JSON
        assertEquals(mapOf("30000" to "Search", "30001" to "Say \"hi\""), a["strings"])
        assertEquals(mapOf("author" to "Me"), a["info"])
        val b = addons["script.module.b"] as Map<*, *>
        assertEquals("lib", b["library"])
        assertFalse(b.containsKey("entry"))
        assertEquals("2.0.0", b["version"])
    }

    @Test
    fun aRequestThatWouldBeTooBigForOneMessageIsNotMade() {
        val big = KodiEngineRequest.Part("plugin.video.a", "A", "1.0.0", "default.py", null, emptyMap(), mapOf(1 to "x".repeat(KodiEngineRequest.MAX_REQUEST_CHARS)), emptyMap())
        assertNull(KodiEngineRequest.json("plugin://plugin.video.a/", 1, false, "plugin.video.a", listOf(big)))
    }

    // ---- a setting that the add-on keeps ------------------------------------------------------------------------------------------

    @Test
    fun aSettingThatTheAddonKeepsIsWrittenToItsFileAndRead() {
        val (dir, data) = addonWithFiles()
        assertTrue(KodiEngineRequest.saveSetting(data, "perpage", "45"))
        assertTrue(KodiEngineRequest.saveSetting(data, "token", "abc<&>\"def"))
        val part = KodiEngineRequest.part(dir, data, TestSupport.record("plugin.video.test"), null)
        assertEquals("45", part.settings["perpage"])
        assertEquals("abc<&>\"def", part.settings["token"])
        assertNotNull(File(data, "settings.xml").takeIf { it.isFile })
    }

    @Test
    fun aSettingThatTheFileCannotHoldIsRefused() {
        val data = temp.newFolder("data", "x")
        assertFalse(KodiEngineRequest.saveSetting(data, "", "v"))
        assertFalse(KodiEngineRequest.saveSetting(data, "k".repeat(300), "v"))
        assertFalse(KodiEngineRequest.saveSetting(data, "k", "bad\u0001char"))
        assertFalse(KodiEngineRequest.saveSetting(data, "k", "x".repeat(KodiSettingValues.MAX_VALUE + 1)))
        assertFalse(File(data, "settings.xml").exists())
    }
}
