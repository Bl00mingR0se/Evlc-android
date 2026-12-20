package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class KodiSettingValuesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun schemaOf(inner: String): KodiSettingsSchema {
        val xml = "<settings version=\"1\"><section id=\"s\"><category id=\"c\" label=\"1\"><group id=\"g\">$inner</group></category></section></settings>"
        val result = KodiSettingsParser.parse(xml.toByteArray())
        assertTrue("should be read, was $result", result is KodiSettingsResult.Ok)
        return (result as KodiSettingsResult.Ok).schema
    }

    private fun values(inner: String, stored: Map<String, String> = emptyMap()) = KodiSettingValues(schemaOf(inner), stored)

    private fun KodiSetResult.problem(): KodiSetProblem? = (this as? KodiSetResult.Refused)?.problem

    // ---- reading ------------------------------------------------------------------------------------------------------------

    @Test
    fun aSettingShowsItsDefaultUntilItIsChanged() {
        val v = values("<setting id=\"a\" type=\"integer\"><default>20</default></setting><setting id=\"b\" type=\"boolean\"/><setting id=\"c\" type=\"string\"/>")
        assertEquals("20", v.get("a"))
        assertEquals("false", v.get("b"))
        assertEquals("", v.get("c"))
        assertEquals("", v.get("nothing"))
        assertTrue(v.isDefault("a"))
        assertEquals(KodiSetResult.Ok, v.set("a", "30"))
        assertEquals("30", v.get("a"))
        assertFalse(v.isDefault("a"))
        assertEquals(mapOf("a" to "30"), v.stored())
        v.reset("a")
        assertEquals("20", v.get("a"))
        assertTrue(v.stored().isEmpty())
    }

    @Test
    fun valuesThatAreTheDefaultAreNotKept() {
        val v = values(
            "<setting id=\"a\" type=\"integer\"><default>20</default></setting><setting id=\"b\" type=\"string\"><default>x</default></setting>",
            mapOf("a" to "20", "b" to "y", "unknown" to "kept")
        )
        assertEquals(mapOf("b" to "y", "unknown" to "kept"), v.stored())
        assertEquals("y", v.get("b"))
        assertEquals("kept", v.get("unknown"))
    }

    @Test
    fun aValueThatTheSettingWouldNotTakeIsStillShownAsItIs() {
        val v = values("<setting id=\"n\" type=\"integer\"><constraints><maximum>5</maximum></constraints></setting>", mapOf("n" to "99"))
        assertEquals("99", v.get("n"))
        assertEquals(KodiSetProblem.TOO_BIG, v.set("n", "99").problem())
        assertEquals("99", v.get("n"))
    }

    @Test
    fun resetAllGoesBackToTheDefaults() {
        val v = values("<setting id=\"a\" type=\"integer\"/><setting id=\"b\" type=\"integer\"/>", mapOf("a" to "1", "b" to "2", "x" to "3"))
        v.resetAll()
        assertTrue(v.stored().isEmpty())
    }

    @Test
    fun theNumberOfStoredValuesIsLimited() {
        val many = (0 until KodiSettingValues.MAX_STORED + 50).associate { "k$it" to "v" }
        assertEquals(KodiSettingValues.MAX_STORED, KodiSettingValues(schemaOf(""), many).stored().size)
        val tooLongId = KodiSettingValues(schemaOf(""), mapOf("x".repeat(KodiSettingsParser.MAX_ID + 1) to "v", "" to "v", "ok" to "v"))
        assertEquals(mapOf("ok" to "v"), tooLongId.stored())
    }

    // ---- setting a value -----------------------------------------------------------------------------------------------------

    @Test
    fun aSwitchIsTrueOrFalse() {
        val v = values("<setting id=\"a\" type=\"boolean\"><default>false</default></setting>")
        assertEquals(KodiSetResult.Ok, v.set("a", "true"))
        assertEquals("true", v.get("a"))
        assertEquals(KodiSetResult.Ok, v.set("a", " TRUE "))
        assertEquals("true", v.get("a"))
        assertEquals(KodiSetProblem.NOT_TRUE_OR_FALSE, v.set("a", "yes").problem())
        assertEquals(KodiSetProblem.NOT_TRUE_OR_FALSE, v.set("a", "1").problem())
        assertEquals(KodiSetProblem.NOT_TRUE_OR_FALSE, v.set("a", "").problem())
        assertEquals("true", v.get("a"))
        assertEquals(KodiSetResult.Ok, v.set("a", "False"))
        assertTrue(v.isDefault("a"))
    }

    @Test
    fun anIntegerIsKeptInItsRange() {
        val v = values("<setting id=\"n\" type=\"integer\"><default>20</default><constraints><minimum>1</minimum><maximum>50</maximum></constraints></setting>")
        assertEquals(KodiSetResult.Ok, v.set("n", "50"))
        assertEquals(KodiSetResult.Ok, v.set("n", "1"))
        assertEquals(KodiSetProblem.TOO_BIG, v.set("n", "51").problem())
        assertEquals(KodiSetProblem.TOO_SMALL, v.set("n", "0").problem())
        assertEquals(KodiSetProblem.NOT_A_NUMBER, v.set("n", "2.5").problem())
        assertEquals(KodiSetProblem.NOT_A_NUMBER, v.set("n", "abc").problem())
        assertEquals(KodiSetProblem.NOT_A_NUMBER, v.set("n", "").problem())
        assertEquals(KodiSetProblem.NOT_A_NUMBER, v.set("n", "99999999999999999999").problem())
        assertEquals("1", v.get("n"))
        assertEquals(KodiSetResult.Ok, v.set("n", " 007 "))
        assertEquals("7", v.get("n"))
    }

    @Test
    fun anIntegerWithChoicesTakesOnlyThem() {
        val v = values("<setting id=\"n\" type=\"integer\"><constraints><options><option label=\"a\">0</option><option label=\"b\">1</option></options></constraints></setting>")
        assertEquals(KodiSetResult.Ok, v.set("n", "1"))
        assertEquals(KodiSetResult.Ok, v.set("n", "01"))
        assertEquals(KodiSetProblem.NOT_A_CHOICE, v.set("n", "2").problem())
    }

    @Test
    fun aNumberIsADecimalInItsRange() {
        val v = values("<setting id=\"n\" type=\"number\"><constraints><minimum>0</minimum><step>0.1</step><maximum>30</maximum></constraints></setting>")
        assertEquals(KodiSetResult.Ok, v.set("n", "2.5"))
        assertEquals("2.5", v.get("n"))
        assertEquals(KodiSetResult.Ok, v.set("n", "30"))
        assertEquals(KodiSetProblem.TOO_BIG, v.set("n", "30.1").problem())
        assertEquals(KodiSetProblem.TOO_SMALL, v.set("n", "-0.5").problem())
        for (bad in listOf("1e3", "NaN", "Infinity", ".5", "5.", "1,5", "0x10", "", "1".repeat(16))) {
            assertEquals("$bad", KodiSetProblem.NOT_A_NUMBER, v.set("n", bad).problem())
        }
    }

    @Test
    fun aTextIsNotEmptyUnlessTheSettingAllowsIt() {
        val v = values(
            "<setting id=\"strict\" type=\"string\"><default>x</default></setting>" +
                "<setting id=\"loose\" type=\"string\"><default>x</default><constraints><allowempty>true</allowempty></constraints></setting>" +
                "<setting id=\"folder\" type=\"path\"><default>x</default></setting>"
        )
        assertEquals(KodiSetProblem.EMPTY, v.set("strict", "").problem())
        assertEquals(KodiSetResult.Ok, v.set("loose", ""))
        assertEquals("", v.get("loose"))
        assertEquals(KodiSetProblem.EMPTY, v.set("folder", "").problem())
        assertEquals(KodiSetResult.Ok, v.set("folder", "/sdcard/Movies"))
        assertEquals(KodiSetResult.Ok, v.set("strict", "  keeps its spaces  "))
        assertEquals("  keeps its spaces  ", v.get("strict"))
    }

    @Test
    fun aTextWithChoicesTakesOnlyThem() {
        val v = values("<setting id=\"v\" type=\"string\"><default>Default</default><constraints><options><option label=\"1\">Default</option><option label=\"2\">Poster</option></options></constraints></setting>")
        assertEquals(KodiSetResult.Ok, v.set("v", "Poster"))
        assertEquals(KodiSetProblem.NOT_A_CHOICE, v.set("v", "poster").problem())
        val dynamic = values("<setting id=\"v\" type=\"string\"><constraints><options>script://x</options></constraints></setting>")
        assertEquals(KodiSetResult.Ok, dynamic.set("v", "anything"))
    }

    @Test
    fun aListHoldsOnlyItsChoicesJoinedByItsDelimiter() {
        val v = values(
            "<setting id=\"l\" type=\"list[string]\"><default>a,b</default><constraints><delimiter>,</delimiter>" +
                "<options><option>a</option><option>b</option><option>c</option></options></constraints></setting>"
        )
        assertEquals(KodiSetResult.Ok, v.set("l", "c,a"))
        assertEquals("c,a", v.get("l"))
        assertEquals(KodiSetProblem.NOT_A_CHOICE, v.set("l", "a,d").problem())
        assertEquals(KodiSetProblem.EMPTY, v.set("l", "").problem())
        val free = values("<setting id=\"l\" type=\"list[string]\"><constraints><allowempty>true</allowempty></constraints></setting>")
        assertEquals(KodiSetResult.Ok, free.set("l", ""))
        assertEquals(KodiSetResult.Ok, free.set("l", "anything|goes"))
    }

    @Test
    fun aListWithoutADelimiterIsSeparatedByTheBar() {
        val v = values("<setting id=\"l\" type=\"list[string]\"><constraints><options><option>a</option><option>b</option></options></constraints></setting>")
        assertEquals(KodiSetResult.Ok, v.set("l", "a|b"))
        assertEquals(KodiSetProblem.NOT_A_CHOICE, v.set("l", "a,b").problem())
    }

    @Test
    fun anActionAndAnUnknownSettingTakeNoValue() {
        val v = values("<setting id=\"act\" type=\"action\"><data>RunPlugin(x)</data></setting>")
        assertEquals(KodiSetProblem.ACTION, v.set("act", "x").problem())
        assertEquals(KodiSetProblem.NOT_A_SETTING, v.set("nothing", "x").problem())
        assertTrue(v.stored().isEmpty())
    }

    @Test
    fun aTypeThatIsNotKnownTakesAnyText() {
        val v = values("<setting id=\"o\" type=\"addon\"/>")
        assertEquals(KodiSetResult.Ok, v.set("o", ""))
        assertEquals(KodiSetResult.Ok, v.set("o", "plugin.video.other"))
        assertEquals("plugin.video.other", v.get("o"))
    }

    @Test
    fun aValueThatIsTooLongOrHasCharactersThatXmlCannotHoldIsRefused() {
        val v = values("<setting id=\"s\" type=\"string\"><constraints><allowempty>true</allowempty></constraints></setting>")
        assertEquals(KodiSetProblem.TOO_LONG, v.set("s", "x".repeat(KodiSettingValues.MAX_VALUE + 1)).problem())
        assertEquals(KodiSetResult.Ok, v.set("s", "x".repeat(KodiSettingValues.MAX_VALUE)))
        assertEquals(KodiSetProblem.BAD_CHARACTERS, v.set("s", "a\u0000b").problem())
        assertEquals(KodiSetProblem.BAD_CHARACTERS, v.set("s", "a\u0007b").problem())
        for (code in listOf(0x01, 0x08, 0x0B, 0x0C, 0x0E, 0x1F)) {
            assertEquals("U+%04X".format(code), KodiSetProblem.BAD_CHARACTERS, v.set("s", "a${code.toChar()}b").problem())
        }
        assertEquals(KodiSetResult.Ok, v.set("s", "a b\u007Fc \u0080 \u00A0"))
        assertEquals(KodiSetProblem.BAD_CHARACTERS, v.set("s", "lone \uD83D half").problem())
        assertEquals(KodiSetProblem.BAD_CHARACTERS, v.set("s", "lone \uDE00 half").problem())
        assertEquals(KodiSetProblem.BAD_CHARACTERS, v.set("s", "x\uFFFFy").problem())
        assertEquals(KodiSetResult.Ok, v.set("s", "line\nbreak\ttab\rreturn"))
        assertEquals(KodiSetResult.Ok, v.set("s", "pair \uD83D\uDE00 ok, accents \u00E9, 日本語"))
    }

    // ---- rules ---------------------------------------------------------------------------------------------------------------

    private val rulesSchema = """
        <setting id="enabled" type="boolean"><default>false</default></setting>
        <setting id="mode" type="integer"><default>0</default></setting>
        <setting id="name" type="string"><default>abc</default></setting>
        <setting id="tags" type="list[string]"><default>x,y</default><constraints><delimiter>,</delimiter></constraints></setting>
        <setting id="qty" type="number"><default>2.5</default></setting>
    """.trimIndent()

    private fun visibleWhen(rules: String, stored: Map<String, String> = emptyMap()): Boolean {
        val v = values(rulesSchema + "<setting id=\"t\" type=\"string\"><dependencies>$rules</dependencies></setting>", stored)
        return v.isVisible(v.schema["t"]!!)
    }

    @Test
    fun aSettingWithoutRulesIsVisibleAndEnabled() {
        val v = values("<setting id=\"a\" type=\"string\"/>")
        assertTrue(v.isVisible(v.schema["a"]!!))
        assertTrue(v.isEnabled(v.schema["a"]!!))
    }

    @Test
    fun aSwitchRuleFollowsTheValue() {
        val rule = "<dependency type=\"visible\" setting=\"enabled\">true</dependency>"
        assertFalse(visibleWhen(rule))
        assertTrue(visibleWhen(rule, mapOf("enabled" to "true")))
        assertTrue(visibleWhen(rule, mapOf("enabled" to "TRUE")))
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"enabled\">false</dependency>", mapOf("enabled" to "true")))
    }

    @Test
    fun aNumberRuleComparesNumbersNotTexts() {
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"mode\">3</dependency>", mapOf("mode" to "3")))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"mode\">3</dependency>", mapOf("mode" to "03")))
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"mode\">3</dependency>", mapOf("mode" to "4")))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"qty\">2.50</dependency>"))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"mode\" operator=\"lessthan\">3</dependency>", mapOf("mode" to "2")))
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"mode\" operator=\"lessthan\">3</dependency>", mapOf("mode" to "3")))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"mode\" operator=\"greaterthan\">3</dependency>", mapOf("mode" to "10")))
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"mode\" operator=\"greaterthan\">3</dependency>", mapOf("mode" to "2")))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"mode\" operator=\"!greaterthan\">3</dependency>", mapOf("mode" to "2")))
    }

    @Test
    fun aComparisonOfSomethingThatIsNotANumberIsNeverTrue() {
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"mode\" operator=\"lessthan\">many</dependency>"))
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"mode\" operator=\"greaterthan\">many</dependency>"))
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"enabled\" operator=\"lessthan\">1</dependency>"))
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"mode\" operator=\"lessthan\">5</dependency>", mapOf("mode" to "junk")))
    }

    @Test
    fun aTextRuleComparesTextsExactly() {
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"name\">abc</dependency>"))
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"name\">ABC</dependency>"))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"name\" operator=\"!is\">abd</dependency>"))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"name\" operator=\"contains\">bc</dependency>"))
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"name\" operator=\"contains\">x</dependency>"))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"name\" operator=\"!contains\">x</dependency>"))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"name\" operator=\"lessthan\">abd</dependency>"))
    }

    @Test
    fun containsOnAListLooksForAnItemNotForALetter() {
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"tags\" operator=\"contains\">x</dependency>"))
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"tags\" operator=\"contains\">x,y</dependency>"))
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"tags\" operator=\"contains\">z</dependency>"))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"tags\" operator=\"contains\">z</dependency>", mapOf("tags" to "a,z")))
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"tags\" operator=\"contains\">a</dependency>", mapOf("tags" to "ab,c")))
    }

    @Test
    fun severalRulesOfOneTypeAreAllNeeded() {
        val rules = "<dependency type=\"visible\" setting=\"enabled\">true</dependency><dependency type=\"visible\" setting=\"mode\">3</dependency>"
        assertFalse(visibleWhen(rules, mapOf("enabled" to "true")))
        assertFalse(visibleWhen(rules, mapOf("mode" to "3")))
        assertTrue(visibleWhen(rules, mapOf("enabled" to "true", "mode" to "3")))
    }

    @Test
    fun andOrAndNegation() {
        val and = "<dependency type=\"visible\"><and><condition setting=\"enabled\">true</condition><condition setting=\"mode\" operator=\"!is\">1</condition></and></dependency>"
        assertTrue(visibleWhen(and, mapOf("enabled" to "true")))
        assertFalse(visibleWhen(and, mapOf("enabled" to "true", "mode" to "1")))
        assertFalse(visibleWhen(and))
        val or = "<dependency type=\"visible\"><or><condition setting=\"enabled\">true</condition><condition setting=\"mode\">1</condition></or></dependency>"
        assertFalse(visibleWhen(or))
        assertTrue(visibleWhen(or, mapOf("mode" to "1")))
        assertTrue(visibleWhen(or, mapOf("enabled" to "true")))
    }

    @Test
    fun whatKodiAloneCouldAnswerCountsAsMetAndAnUnknownSettingIsEmpty() {
        assertTrue(visibleWhen("<dependency type=\"visible\"><condition on=\"property\" name=\"InfoBool\">Player.HasMedia</condition></dependency>"))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"x\" operator=\"sortof\">1</dependency>"))
        // a setting that is not in the file has the empty text
        assertFalse(visibleWhen("<dependency type=\"visible\" setting=\"ghost\">1</dependency>"))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"ghost\" operator=\"!is\">1</dependency>"))
        assertTrue(visibleWhen("<dependency type=\"visible\" setting=\"ghost\"></dependency>"))
    }

    @Test
    fun anEmptyAndOrOrCountsAsMet() {
        val v = values("<setting id=\"a\" type=\"string\"/>")
        assertTrue(v.holds(KodiExpr.All(emptyList())))
        assertTrue(v.holds(KodiExpr.Any(emptyList())))
    }

    @Test
    fun theFlagsOfTheFileDecide_beforeTheRules() {
        val v = values(
            "<setting id=\"a\" type=\"string\"><visible>false</visible></setting><setting id=\"b\" type=\"string\"><enable>false</enable></setting>"
        )
        assertFalse(v.isVisible(v.schema["a"]!!))
        assertTrue(v.isEnabled(v.schema["a"]!!))
        assertTrue(v.isVisible(v.schema["b"]!!))
        assertFalse(v.isEnabled(v.schema["b"]!!))
    }

    @Test
    fun aSettingCanBeChangedOnlyWhileItsEnableRulesHoldAndItsParentCanBeChanged() {
        val v = values(
            "<setting id=\"p\" type=\"boolean\"><default>true</default></setting>" +
                "<setting id=\"gate\" type=\"boolean\"><default>false</default></setting>" +
                "<setting id=\"child\" type=\"string\" parent=\"p\"/>" +
                "<setting id=\"gated\" type=\"string\"><dependencies><dependency type=\"enable\" setting=\"gate\">true</dependency></dependencies></setting>" +
                "<setting id=\"grandchild\" type=\"string\" parent=\"gated\"/>"
        )
        assertTrue(v.isEnabled(v.schema["child"]!!))
        assertFalse(v.isEnabled(v.schema["gated"]!!))
        assertFalse(v.isEnabled(v.schema["grandchild"]!!))
        // a rule to be enabled does not hide the setting
        assertTrue(v.isVisible(v.schema["gated"]!!))
        v.set("gate", "true")
        assertTrue(v.isEnabled(v.schema["gated"]!!))
        assertTrue(v.isEnabled(v.schema["grandchild"]!!))
        // an enable rule does not hide a setting, a visible rule does not lock it
        assertTrue(v.isVisible(v.schema["gated"]!!))
    }

    @Test
    fun aRuleToBeVisibleDoesNotLockTheSetting() {
        val v = values(
            "<setting id=\"gate\" type=\"boolean\"><default>false</default></setting>" +
                "<setting id=\"shy\" type=\"string\"><dependencies><dependency type=\"visible\" setting=\"gate\">true</dependency></dependencies></setting>"
        )
        assertFalse(v.isVisible(v.schema["shy"]!!))
        assertTrue(v.isEnabled(v.schema["shy"]!!))
    }

    @Test
    fun aLoopOfParentsDoesNotRunForever() {
        val v = values(
            "<setting id=\"a\" type=\"string\" parent=\"b\"/><setting id=\"b\" type=\"string\" parent=\"a\"/><setting id=\"c\" type=\"string\" parent=\"c\"/>"
        )
        assertTrue(v.isEnabled(v.schema["a"]!!))
        assertTrue(v.isEnabled(v.schema["c"]!!))
    }

    // ---- what is on the screen -------------------------------------------------------------------------------------------

    @Test
    fun onlySettingsWithAControlAndALevelBelowFourAreShown() {
        val xml = """
            <settings version="1"><section id="s">
              <category id="one" label="1">
                <group id="g1">
                  <setting id="shown" type="boolean"><control type="toggle"/></setting>
                  <setting id="no.control" type="string"/>
                  <setting id="internal" type="string"><level>4</level><control type="edit" format="string"/></setting>
                  <setting id="expert" type="string"><level>3</level><control type="edit" format="string"/></setting>
                  <setting id="locked" type="boolean"><visible>false</visible><control type="toggle"/></setting>
                  <setting id="needs" type="boolean"><control type="toggle"/><dependencies><dependency type="visible" setting="shown">true</dependency></dependencies></setting>
                </group>
                <group id="g2"><setting id="only.hidden" type="string"/></group>
              </category>
              <category id="two" label="2"><group id="g3"><setting id="h" type="string"/></group></category>
            </section></settings>
        """.trimIndent()
        val v = KodiSettingValues((KodiSettingsParser.parse(xml.toByteArray()) as KodiSettingsResult.Ok).schema)
        var shown = v.shown()
        assertEquals(listOf("one"), shown.map { it.category.id })
        assertEquals(listOf("g1"), shown[0].groups.map { it.group.id })
        assertEquals(listOf("shown", "expert"), shown[0].groups[0].settings.map { it.id })
        v.set("shown", "true")
        shown = v.shown()
        assertEquals(listOf("shown", "expert", "needs"), shown[0].groups[0].settings.map { it.id })
        assertTrue(v.isShown(v.schema["needs"]!!))
        assertFalse(v.isShown(v.schema["no.control"]!!))
    }

    // ---- the file of values --------------------------------------------------------------------------------------------------

    private fun store(name: String = "data/plugin.video.test/settings.xml") = KodiSettingsStore(File(temp.root, name))

    @Test
    fun aMissingFileIsEmptyAndNotDamaged() {
        val loaded = store().load()
        assertTrue(loaded.values.isEmpty())
        assertFalse(loaded.damaged)
    }

    @Test
    fun valuesSurviveASaveAndALoadWhateverTheyHold() {
        val s = store()
        val values = linkedMapOf(
            "plain" to "value",
            "special" to "a & b < c > d \"quoted\" 'single' &amp; &#65;",
            "multi" to "line1\nline2\n\ttabbed\n",
            "carriage" to "one\r\ntwo\rthree",
            "unicode" to "caf\u00E9 \uD83D\uDE00 日本語",
            "spaces" to "  leading and trailing  ",
            "empty" to "",
            "xml.like" to "<setting id=\"x\">y</setting>",
            "cdata.end" to "]]>"
        )
        assertTrue(s.save(values))
        val loaded = s.load()
        assertFalse(loaded.damaged)
        assertEquals(values, loaded.values)
    }

    @Test
    fun theFileIsInTheFormatOfKodi() {
        val s = store()
        s.save(mapOf("a" to "1", "b.c" to "x"))
        val text = File(temp.root, "data/plugin.video.test/settings.xml").readText()
        assertTrue(text.startsWith("<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\"?>\n<settings version=\"2\">\n"))
        assertTrue(text.contains("<setting id=\"a\">1</setting>"))
        assertTrue(text.contains("<setting id=\"b.c\">x</setting>"))
        assertTrue(text.endsWith("</settings>\n"))
    }

    @Test
    fun theOldFormOfAValueAndTheDefaultFlagAreRead() {
        val file = File(temp.root, "data/x/settings.xml")
        file.parentFile.mkdirs()
        file.writeText(
            "<settings version=\"2\"><setting id=\"old\" value=\"from attribute\"/><setting id=\"flag\" default=\"true\">9</setting>" +
                "<setting id=\"new\">from text</setting><setting id=\"\">no id</setting><other id=\"x\">1</other></settings>"
        )
        val loaded = KodiSettingsStore(file).load()
        assertEquals(mapOf("old" to "from attribute", "new" to "from text"), loaded.values)
    }

    @Test
    fun aDamagedFileIsKeptNextToTheNewOneWhenTheValuesAreSavedAgain() {
        val file = File(temp.root, "data/x/settings.xml")
        file.parentFile.mkdirs()
        file.writeText("<settings version=\"2\"><setting id=\"a\">1</setting")
        val s = KodiSettingsStore(file)
        val loaded = s.load()
        assertTrue(loaded.damaged)
        assertTrue(loaded.values.isEmpty())
        assertTrue(s.save(mapOf("b" to "2")))
        assertEquals("<settings version=\"2\"><setting id=\"a\">1</setting", File(file.parentFile, "settings.xml.bad").readText())
        assertEquals(mapOf("b" to "2"), s.load().values)
        // the next save does not copy again: it would put the good file over the damaged one that is kept
        File(file.parentFile, "settings.xml.bad").delete()
        assertTrue(s.save(mapOf("b" to "3")))
        assertFalse(File(file.parentFile, "settings.xml.bad").exists())
    }

    @Test
    fun aDamagedFileIsKeptOnlyOnceEvenWithoutLoadingAgain() {
        val file = File(temp.root, "data/x/settings.xml")
        file.parentFile.mkdirs()
        file.writeText("garbage that is not xml")
        val s = KodiSettingsStore(file)
        assertTrue(s.load().damaged)
        assertTrue(s.save(mapOf("a" to "1")))
        assertEquals("garbage that is not xml", File(file.parentFile, "settings.xml.bad").readText())
        assertTrue(s.save(mapOf("a" to "2")))
        assertEquals("garbage that is not xml", File(file.parentFile, "settings.xml.bad").readText())
    }

    @Test
    fun anIdWithQuotesAndBracketsSurvivesTheFile() {
        val s = store()
        val values = mapOf("odd\"id<&>'x" to "value", "tab\tid" to "v")
        assertTrue(s.save(values))
        assertEquals(values, s.load().values)
    }

    @Test
    fun aFileThatWasDamagedAndThenReplacedIsNotKeptAsDamaged() {
        val file = File(temp.root, "data/x/settings.xml")
        file.parentFile.mkdirs()
        file.writeText("not xml")
        val s = KodiSettingsStore(file)
        assertTrue(s.load().damaged)
        file.writeText("<settings version=\"2\"><setting id=\"a\">1</setting></settings>")
        assertFalse(s.load().damaged)
        assertTrue(s.save(mapOf("a" to "2")))
        assertFalse(File(file.parentFile, "settings.xml.bad").exists())
    }

    @Test
    fun aFileExactlyAsBigAsTheLimitIsRead() {
        val file = File(temp.root, "data/x/settings.xml")
        file.parentFile.mkdirs()
        val head = "<settings version=\"2\"><setting id=\"a\">"
        val tail = "</setting></settings>"
        val fill = KodiSettingsStore.MAX_FILE_BYTES - head.length - tail.length
        file.writeText(head + "x".repeat(fill) + tail)
        assertEquals(KodiSettingsStore.MAX_FILE_BYTES.toLong(), file.length())
        val loaded = KodiSettingsStore(file).load()
        assertFalse(loaded.damaged)
        assertEquals(fill, loaded.values["a"]?.length)
    }

    @Test
    fun aFileThatIsTooBigOrNotSettingsIsDamaged() {
        val file = File(temp.root, "data/x/settings.xml")
        file.parentFile.mkdirs()
        RandomAccessFile(file, "rw").use { it.setLength(KodiSettingsStore.MAX_FILE_BYTES + 1L) }
        assertTrue(KodiSettingsStore(file).load().damaged)
        file.writeText("<other/>")
        assertTrue(KodiSettingsStore(file).load().damaged)
        file.writeText("<!DOCTYPE settings [<!ENTITY x \"y\">]><settings version=\"2\"><setting id=\"a\">&x;</setting></settings>")
        assertTrue(KodiSettingsStore(file).load().damaged)
    }

    @Test
    fun savingLeavesNoTemporaryFileAndReplacesTheOldOne() {
        val s = store()
        assertTrue(s.save(mapOf("a" to "1")))
        assertTrue(s.save(mapOf("a" to "2")))
        val folder = File(temp.root, "data/plugin.video.test")
        assertEquals(listOf("settings.xml"), folder.list()!!.toList())
        assertEquals(mapOf("a" to "2"), s.load().values)
    }

    @Test
    fun aValueThatXmlCannotHoldIsLeftOutOfTheFile() {
        val s = store()
        assertTrue(s.save(mapOf("ok" to "fine", "bad" to "a\u0000b", "bad\u0001id" to "x")))
        assertEquals(mapOf("ok" to "fine"), s.load().values)
    }

    @Test
    fun theNumberOfValuesReadIsLimited() {
        val file = File(temp.root, "data/x/settings.xml")
        file.parentFile.mkdirs()
        val many = (0 until KodiSettingValues.MAX_STORED + 20).joinToString("") { "<setting id=\"k$it\">v</setting>" }
        file.writeText("<settings version=\"2\">$many</settings>")
        assertEquals(KodiSettingValues.MAX_STORED, KodiSettingsStore(file).load().values.size)
    }

    @Test
    fun theWholeRoundTripWithASchema() {
        val schema = schemaOf(
            "<setting id=\"perpage\" type=\"integer\"><default>20</default><constraints><minimum>1</minimum><maximum>50</maximum></constraints></setting>" +
                "<setting id=\"user\" type=\"string\"><default/><constraints><allowempty>true</allowempty></constraints></setting>"
        )
        val s = store()
        val first = KodiSettingValues(schema, s.load().values)
        assertEquals(KodiSetResult.Ok, first.set("perpage", "35"))
        assertEquals(KodiSetResult.Ok, first.set("user", "me & you"))
        assertTrue(s.save(first.stored()))
        val second = KodiSettingValues(schema, s.load().values)
        assertEquals("35", second.get("perpage"))
        assertEquals("me & you", second.get("user"))
        second.reset("perpage")
        assertTrue(s.save(second.stored()))
        assertEquals("20", KodiSettingValues(schema, s.load().values).get("perpage"))
        assertNull(s.load().values["perpage"])
    }
}
