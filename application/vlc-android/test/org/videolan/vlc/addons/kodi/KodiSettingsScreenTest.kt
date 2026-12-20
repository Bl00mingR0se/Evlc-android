package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KodiSettingsScreenTest {

    private fun schemaOf(categories: String): KodiSettingsSchema {
        val result = KodiSettingsParser.parse("<settings version=\"1\"><section id=\"s\">$categories</section></settings>".toByteArray())
        assertTrue("should be read, was $result", result is KodiSettingsResult.Ok)
        return (result as KodiSettingsResult.Ok).schema
    }

    private fun screenOf(
        inner: String,
        stored: Map<String, String> = emptyMap(),
        strings: Map<Int, String> = emptyMap(),
        groupLabel: String = ""
    ): KodiSettingsScreen {
        val label = if (groupLabel.isEmpty()) "" else " label=\"$groupLabel\""
        val schema = schemaOf("<category id=\"c\" label=\"30000\"><group id=\"g\"$label>$inner</group></category>")
        return KodiSettingsScreen(KodiSettingValues(schema, stored), KodiStringTable("en_gb", strings, emptyMap()))
    }

    private fun rows(screen: KodiSettingsScreen, category: Int = 0): List<KodiRow> =
        screen.items(category).filterIsInstance<KodiScreenItem.Entry>().map { it.row }

    private fun row(inner: String, stored: Map<String, String> = emptyMap(), strings: Map<Int, String> = emptyMap()): KodiRow =
        rows(screenOf(inner, stored, strings)).single()

    private val options = "<constraints><options><option label=\"30002\">a</option><option>b</option></options></constraints>"

    // ---- what kind of row ---------------------------------------------------------------------------------------------------

    @Test
    fun aToggleIsASwitch() {
        assertEquals(KodiRowKind.SWITCH, row("<setting id=\"a\" type=\"boolean\"><control type=\"toggle\"/></setting>").kind)
    }

    @Test
    fun aSwitchValueIsNotShownAsText() {
        val r = row("<setting id=\"a\" type=\"boolean\"><default>true</default><control type=\"toggle\"/></setting>")
        assertEquals("true", r.value)
        assertEquals("", r.shownValue)
    }

    @Test
    fun aBooleanWithAnotherControlIsStillASwitch() {
        assertEquals(KodiRowKind.SWITCH, row("<setting id=\"a\" type=\"boolean\"><control type=\"edit\" format=\"boolean\"/></setting>").kind)
    }

    @Test
    fun aSpinnerWithChoicesIsAChoice() {
        val r = row("<setting id=\"a\" type=\"string\">$options<control type=\"spinner\" format=\"string\"/></setting>")
        assertEquals(KodiRowKind.CHOICE, r.kind)
        assertEquals(listOf("a", "b"), r.choices.map { it.value })
    }

    @Test
    fun aSpinnerWhoseChoicesComeFromTheAddonCodeIsATextBox() {
        val r = row("<setting id=\"a\" type=\"string\"><constraints><options>listThem</options></constraints><control type=\"spinner\" format=\"string\"/></setting>")
        assertEquals(KodiRowKind.TEXT, r.kind)
        assertTrue(r.choices.isEmpty())
    }

    @Test
    fun aTextAndANumberAreTyped() {
        assertEquals(KodiRowKind.TEXT, row("<setting id=\"a\" type=\"string\"><control type=\"edit\" format=\"string\"/></setting>").kind)
        assertEquals(KodiRowKind.TEXT, row("<setting id=\"a\" type=\"path\"><control type=\"button\" format=\"path\"/></setting>").kind)
        assertEquals(KodiRowKind.NUMBER, row("<setting id=\"a\" type=\"integer\"><control type=\"edit\" format=\"integer\"/></setting>").kind)
        assertEquals(KodiRowKind.NUMBER, row("<setting id=\"a\" type=\"number\"><control type=\"edit\" format=\"number\"/></setting>").kind)
    }

    @Test
    fun aSliderWithARangeIsASliderAndWithoutOneANumber() {
        val ranged = "<constraints><minimum>1</minimum><step>1</step><maximum>50</maximum></constraints>"
        assertEquals(KodiRowKind.SLIDER, row("<setting id=\"a\" type=\"integer\">$ranged<control type=\"slider\" format=\"integer\"/></setting>").kind)
        assertEquals(KodiRowKind.NUMBER, row("<setting id=\"a\" type=\"integer\"><control type=\"slider\" format=\"integer\"/></setting>").kind)
        val huge = "<constraints><minimum>0</minimum><step>1</step><maximum>1000000</maximum></constraints>"
        assertEquals(KodiRowKind.NUMBER, row("<setting id=\"a\" type=\"integer\">$huge<control type=\"slider\" format=\"integer\"/></setting>").kind)
    }

    @Test
    fun aListThatAllowsManyIsMultiAndOtherwiseAChoice() {
        val many = row("<setting id=\"a\" type=\"list[string]\">$options<control type=\"list\" format=\"string\"><multiselect>true</multiselect></control></setting>")
        assertEquals(KodiRowKind.MULTI, many.kind)
        val one = row("<setting id=\"a\" type=\"string\">$options<control type=\"list\" format=\"string\"><multiselect>false</multiselect></control></setting>")
        assertEquals(KodiRowKind.CHOICE, one.kind)
        val none = row("<setting id=\"a\" type=\"string\"><control type=\"list\" format=\"string\"/></setting>")
        assertEquals(KodiRowKind.TEXT, none.kind)
    }

    @Test
    fun anActionIsShownButCannotBeUsed() {
        val r = row("<setting id=\"a\" type=\"action\"><control type=\"button\" format=\"action\"/><data>RunScript(x.py)</data></setting>")
        assertEquals(KodiRowKind.ACTION, r.kind)
        assertFalse(r.enabled)
        assertEquals("", r.shownValue)
    }

    @Test
    fun aSettingWithNoControlIsNotOnTheScreen() {
        val screen = screenOf("<setting id=\"a\" type=\"string\"/><setting id=\"b\" type=\"string\"><control type=\"edit\" format=\"string\"/></setting>")
        assertEquals(listOf("b"), rows(screen).map { it.id })
    }

    @Test
    fun aSettingOfLevelFourIsNotOnTheScreen() {
        val screen = screenOf("<setting id=\"a\" type=\"string\"><level>4</level><control type=\"edit\" format=\"string\"/></setting><setting id=\"b\" type=\"string\"><level>3</level><control type=\"edit\" format=\"string\"/></setting>")
        assertEquals(listOf("b"), rows(screen).map { it.id })
    }

    // ---- texts --------------------------------------------------------------------------------------------------------------

    @Test
    fun titlesAndHelpComeFromTheStringsOfTheAddon() {
        val r = row(
            "<setting id=\"a\" type=\"string\" label=\"30010\" help=\"30011\"><control type=\"edit\" format=\"string\"/></setting>",
            strings = mapOf(30010 to "Server address", 30011 to "Where to connect")
        )
        assertEquals("Server address", r.title)
        assertEquals("Where to connect", r.help)
    }

    @Test
    fun aTextThatIsNotANumberIsShownAsItIsAndAMissingLabelFallsBackToTheId() {
        val plain = row("<setting id=\"a\" type=\"string\" label=\"Plain words\"><control type=\"edit\" format=\"string\"/></setting>")
        assertEquals("Plain words", plain.title)
        val missing = row("<setting id=\"a\" type=\"string\" label=\"39999\"><control type=\"edit\" format=\"string\"/></setting>")
        assertEquals("a", missing.title)
        val none = row("<setting id=\"a\" type=\"string\"><control type=\"edit\" format=\"string\"/></setting>")
        assertEquals("a", none.title)
        assertEquals("", none.help)
    }

    @Test
    fun theTitleOfAGroupIsAHeaderOnlyWhenItHasOne() {
        val inner = "<setting id=\"a\" type=\"string\"><control type=\"edit\" format=\"string\"/></setting>"
        val with = screenOf(inner, strings = mapOf(30001 to "Network"), groupLabel = "30001").items(0)
        assertEquals("Network", (with[0] as KodiScreenItem.Header).text)
        assertTrue(with[1] is KodiScreenItem.Entry)
        val without = screenOf(inner).items(0)
        assertEquals(1, without.size)
        assertTrue(without[0] is KodiScreenItem.Entry)
    }

    @Test
    fun theTitleOfACategoryFallsBackToItsIdThenItsNumber() {
        val schema = schemaOf(
            "<category id=\"general\" label=\"30000\"><group id=\"g\"><setting id=\"a\" type=\"string\"><control type=\"edit\" format=\"string\"/></setting></group></category>" +
                "<category id=\"second\"><group id=\"g2\"><setting id=\"b\" type=\"string\"><control type=\"edit\" format=\"string\"/></setting></group></category>" +
                "<category><group id=\"g3\"><setting id=\"c\" type=\"string\"><control type=\"edit\" format=\"string\"/></setting></group></category>"
        )
        val screen = KodiSettingsScreen(KodiSettingValues(schema), KodiStringTable("en_gb", mapOf(30000 to "General"), emptyMap()))
        assertEquals(listOf("General", "second", "3"), screen.categories().map { it.title })
        assertEquals(listOf(0, 1, 2), screen.categories().map { it.index })
    }

    // ---- the shown value ----------------------------------------------------------------------------------------------------

    @Test
    fun aChoiceShowsTheTextOfTheChosenOptionAndAValueThatIsNotAnOptionAsItIs() {
        val inner = "<setting id=\"a\" type=\"string\">$options<control type=\"spinner\" format=\"string\"/></setting>"
        assertEquals("Option A", row(inner, mapOf("a" to "a"), mapOf(30002 to "Option A")).shownValue)
        assertEquals("b", row(inner, mapOf("a" to "b"), mapOf(30002 to "Option A")).shownValue)
        assertEquals("zzz", row(inner, mapOf("a" to "zzz")).shownValue)
    }

    @Test
    fun aNumberedChoiceMatchesTheNumberAndNotTheText() {
        val inner = "<setting id=\"a\" type=\"integer\"><constraints><options><option label=\"Low\">1</option><option label=\"High\">2</option></options></constraints><control type=\"spinner\" format=\"integer\"/></setting>"
        assertEquals("High", row(inner, mapOf("a" to " 2 ")).shownValue)
    }

    @Test
    fun aPasswordIsShownAsDotsAndAnEmptyOneAsNothing() {
        val inner = "<setting id=\"a\" type=\"string\"><control type=\"edit\" format=\"string\"><hidden>true</hidden></control></setting>"
        val set = row(inner, mapOf("a" to "secret"))
        assertEquals(KodiSettingsScreen.MASK, set.shownValue)
        assertTrue(set.masked)
        assertEquals("secret", set.value)
        assertEquals("", row(inner).shownValue)
    }

    @Test
    fun aValueThatTheAddonHidesIsNotShown() {
        val inner = "<setting id=\"a\" type=\"string\">$options<control type=\"list\" format=\"string\"><hidevalue>true</hidevalue></control></setting>"
        assertEquals("", row(inner, mapOf("a" to "a")).shownValue)
    }

    @Test
    fun aLongValueIsCutOnTheScreenButNotInTheRow() {
        val inner = "<setting id=\"a\" type=\"string\"><control type=\"edit\" format=\"string\"/></setting>"
        val long = "x".repeat(200)
        val r = row(inner, mapOf("a" to long))
        assertEquals(KodiSettingsScreen.MAX_SHOWN, r.shownValue.length)
        assertTrue(r.shownValue.endsWith("\u2026"))
        assertEquals(long, r.value)
    }

    @Test
    fun aListShowsTheTextsOfTheTickedChoices() {
        val inner = "<setting id=\"a\" type=\"list[string]\">$options<control type=\"list\" format=\"string\"><multiselect>true</multiselect></control></setting>"
        val r = row(inner, mapOf("a" to "b|a"), mapOf(30002 to "Option A"))
        assertEquals("b, Option A", r.shownValue)
    }

    // ---- sorting the choices ------------------------------------------------------------------------------------------------

    @Test
    fun choicesKeepTheOrderOfTheAddonUnlessItAsksForASort() {
        fun order(sort: String): List<String> {
            val attribute = if (sort.isEmpty()) "" else " sort=\"$sort\""
            val inner = "<setting id=\"a\" type=\"string\"><constraints><options$attribute><option>pear</option><option>Apple</option><option>fig</option></options></constraints><control type=\"spinner\" format=\"string\"/></setting>"
            return row(inner).choices.map { it.text }
        }
        assertEquals(listOf("pear", "Apple", "fig"), order(""))
        assertEquals(listOf("Apple", "fig", "pear"), order("ascending"))
        assertEquals(listOf("pear", "fig", "Apple"), order("descending"))
    }

    // ---- rules --------------------------------------------------------------------------------------------------------------

    @Test
    fun aSettingAppearsWhenItsRuleHoldsAndGoesWhenItStopsHolding() {
        val screen = screenOf(
            "<setting id=\"mode\" type=\"boolean\"><control type=\"toggle\"/></setting>" +
                "<setting id=\"detail\" type=\"string\"><control type=\"edit\" format=\"string\"/><dependencies><dependency type=\"visible\" setting=\"mode\">true</dependency></dependencies></setting>"
        )
        assertEquals(listOf("mode"), rows(screen).map { it.id })
        assertEquals(KodiSetResult.Ok, screen.change("mode", "true"))
        assertEquals(listOf("mode", "detail"), rows(screen).map { it.id })
        assertEquals(KodiSetResult.Ok, screen.change("mode", "false"))
        assertEquals(listOf("mode"), rows(screen).map { it.id })
    }

    @Test
    fun aSettingTurnsOffWhenItsRuleDoesNotHold() {
        val screen = screenOf(
            "<setting id=\"mode\" type=\"boolean\"><control type=\"toggle\"/></setting>" +
                "<setting id=\"detail\" type=\"string\"><control type=\"edit\" format=\"string\"/><dependencies><dependency type=\"enable\" setting=\"mode\">true</dependency></dependencies></setting>" +
                "<setting id=\"child\" type=\"string\" parent=\"detail\"><control type=\"edit\" format=\"string\"/></setting>"
        )
        assertEquals(listOf(true, false, false), rows(screen).map { it.enabled })
        screen.change("mode", "true")
        assertEquals(listOf(true, true, true), rows(screen).map { it.enabled })
    }

    @Test
    fun aCategoryWithNothingLeftToShowIsLeftOutAndTheOthersKeepTheirNumbers() {
        val schema = schemaOf(
            "<category id=\"one\"><group id=\"g1\"><setting id=\"mode\" type=\"boolean\"><control type=\"toggle\"/></setting></group></category>" +
                "<category id=\"two\"><group id=\"g2\"><setting id=\"b\" type=\"string\"><control type=\"edit\" format=\"string\"/><dependencies><dependency type=\"visible\" setting=\"mode\">true</dependency></dependencies></setting></group></category>" +
                "<category id=\"three\"><group id=\"g3\"><setting id=\"c\" type=\"string\"><control type=\"edit\" format=\"string\"/></setting></group></category>"
        )
        val screen = KodiSettingsScreen(KodiSettingValues(schema), KodiStringTable.EMPTY)
        assertEquals(listOf(0, 2), screen.categories().map { it.index })
        assertTrue(screen.items(1).isEmpty())
        assertEquals(listOf("c"), rows(screen, 2).map { it.id })
        screen.change("mode", "true")
        assertEquals(listOf(0, 1, 2), screen.categories().map { it.index })
        assertEquals(listOf("b"), rows(screen, 1).map { it.id })
        assertTrue(screen.items(7).isEmpty())
        assertTrue(screen.items(-1).isEmpty())
    }

    // ---- changing -----------------------------------------------------------------------------------------------------------

    @Test
    fun aChangeIsTakenOrRefusedByTheSetting() {
        val screen = screenOf("<setting id=\"n\" type=\"integer\"><default>5</default><constraints><maximum>10</maximum></constraints><control type=\"edit\" format=\"integer\"/></setting>")
        assertTrue(rows(screen).single().isDefault)
        assertFalse(screen.hasChanges())
        assertEquals(KodiSetProblem.TOO_BIG, (screen.change("n", "11") as KodiSetResult.Refused).problem)
        assertEquals("5", rows(screen).single().value)
        assertEquals(KodiSetResult.Ok, screen.change("n", "7"))
        val changed = rows(screen).single()
        assertEquals("7", changed.value)
        assertFalse(changed.isDefault)
        assertTrue(screen.hasChanges())
        screen.reset("n")
        assertTrue(rows(screen).single().isDefault)
        screen.change("n", "8")
        screen.resetAll()
        assertFalse(screen.hasChanges())
        assertEquals("5", rows(screen).single().value)
    }

    @Test
    fun theTickedItemsOfAListFollowTheOrderOfTheChoices() {
        val inner = "<setting id=\"a\" type=\"list[string]\"><constraints><delimiter>,</delimiter><options><option>x</option><option>y</option><option>z</option></options></constraints><control type=\"list\" format=\"string\"><multiselect>true</multiselect></control></setting>"
        val screen = screenOf(inner, mapOf("a" to "z,x"))
        assertEquals(setOf("z", "x"), screen.selectedOf("a"))
        assertEquals("x,y,z", screen.joinSelected("a", setOf("z", "y", "x")))
        assertEquals("y", screen.joinSelected("a", setOf("y")))
        assertEquals("", screen.joinSelected("a", emptySet()))
        assertEquals(setOf<String>(), screenOf(inner).selectedOf("a"))
        assertEquals(setOf<String>(), screen.selectedOf("unknown"))
        assertEquals("", screen.joinSelected("unknown", setOf("x")))
    }

    @Test
    fun anEmptyListIsRefusedWhenTheAddonDoesNotAllowIt() {
        val inner = "<setting id=\"a\" type=\"list[string]\"><constraints><options><option>x</option></options></constraints><control type=\"list\" format=\"string\"><multiselect>true</multiselect></control></setting>"
        val screen = screenOf(inner)
        assertEquals(KodiSetProblem.EMPTY, (screen.change("a", screen.joinSelected("a", emptySet())) as KodiSetResult.Refused).problem)
    }

    // ---- the range of a number ----------------------------------------------------------------------------------------------

    @Test
    fun aWholeNumberSliderHasOneStepForEachNumber() {
        val range = KodiRange(1.0, 50.0, 1.0, true)
        assertTrue(range.isSlider)
        assertEquals(49, range.steps)
        assertEquals("1", range.valueAt(0))
        assertEquals("50", range.valueAt(49))
        assertEquals("50", range.valueAt(1000))
        assertEquals("1", range.valueAt(-5))
        assertEquals(0, range.positionOf("1"))
        assertEquals(24, range.positionOf("25"))
        assertEquals(49, range.positionOf("500"))
        assertEquals(0, range.positionOf("-3"))
        assertEquals(0, range.positionOf("many"))
    }

    @Test
    fun aDecimalSliderKeepsTheDecimalsOfItsStep() {
        val range = KodiRange(0.0, 1.0, 0.1, false)
        assertEquals(10, range.steps)
        assertEquals("0.0", range.valueAt(0))
        assertEquals("0.3", range.valueAt(3))
        assertEquals("1.0", range.valueAt(10))
        assertEquals(3, range.positionOf("0.25"))
        assertEquals(10, range.positionOf("1"))
        val coarse = KodiRange(0.0, 100.0, 12.5, false)
        assertEquals(8, coarse.steps)
        assertEquals("37.5", coarse.valueAt(3))
    }

    @Test
    fun aWholeNumberSettingOnlyUsesWholeSteps() {
        val range = KodiRange(0.0, 10.0, 0.5, true)
        assertEquals(10, range.steps)
        assertEquals("3", range.valueAt(3))
    }

    @Test
    fun aRangeThatCannotBeASliderSaysSo() {
        assertFalse(KodiRange(null, 10.0, 1.0, true).isSlider)
        assertFalse(KodiRange(0.0, null, 1.0, true).isSlider)
        assertFalse(KodiRange(0.0, 10.0, null, true).isSlider)
        assertFalse(KodiRange(0.0, 10.0, 0.0, true).isSlider)
        assertFalse(KodiRange(10.0, 0.0, 1.0, true).isSlider)
        assertFalse(KodiRange(5.0, 5.0, 1.0, true).isSlider)
        assertFalse(KodiRange(0.0, 1.0e12, 1.0, true).isSlider)
        assertFalse(KodiRange(0.0, Double.NaN, 1.0, true).isSlider)
        assertTrue(KodiRange(0.0, 10000.0, 1.0, true).isSlider)
        assertFalse(KodiRange(0.0, 10001.0, 1.0, true).isSlider)
        assertNull(KodiRange(null, null, null, true).maximum)
    }

    @Test
    fun aNumberRowKeepsTheRangeOfItsSetting() {
        val r = row("<setting id=\"a\" type=\"integer\"><constraints><minimum>2</minimum><maximum>9</maximum></constraints><control type=\"edit\" format=\"integer\"/></setting>")
        assertEquals(KodiRowKind.NUMBER, r.kind)
        assertEquals("2", r.range!!.minimum!!.toPlainString().substringBefore('.'))
        assertEquals("9", r.range!!.maximum!!.toPlainString().substringBefore('.'))
        assertNull(row("<setting id=\"a\" type=\"string\"><control type=\"edit\" format=\"string\"/></setting>").range)
    }
}
