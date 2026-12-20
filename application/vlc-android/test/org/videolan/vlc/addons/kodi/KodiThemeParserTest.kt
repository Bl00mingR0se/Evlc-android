package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class KodiThemeParserTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun argb(value: Long) = value.toInt()

    private fun uses(tag: String, value: String, times: Int) = (1..times).joinToString("\n") { "<$tag>$value</$tag>" }

    /** The way skins paint a panel: a plain white picture that is tinted */
    private fun tint(value: String, times: Int) = (1..times).joinToString("\n") { "<texture colordiffuse=\"$value\">white.png</texture>" }

    private fun xml(body: String) = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<window>\n$body\n</window>\n"

    /** The mix of colours of a dark skin with a sky blue highlight; the numbers of uses follow the order of those of a real add-on */
    private fun darkSkin() = listOf(
        uses("textcolor", "66FFFFFF", 7), uses("textcolor", "FFFFFFFF", 3), uses("textcolor", "white", 2),
        uses("textcolor", "AAFFFFFF", 2), uses("textcolor", "FFAAAAAA", 1),
        uses("focusedcolor", "deepskyblue", 6), uses("focusedcolor", "eeffffff", 2),
        tint("AA212121", 5), tint("99362e33", 3), uses("colordiffuse", "CC000000", 2),
        uses("colordiffuse", "33FFFFFF", 4), tint("FFFFFFFF", 4), uses("colordiffuse", "22000000", 1), tint("aa4da6ff", 1)
    ).joinToString("\n")

    private fun assertDarkSkin(theme: KodiTheme) {
        assertEquals(true, theme.dark)
        // 0xAA over black at alpha 0xAA: 0x21 * 170 / 255 = 22
        assertEquals(argb(0xFF161616), theme.colors[KodiTheme.BACKGROUND])
        // 0x99362E33 over that: 41, 36, 39
        assertEquals(argb(0xFF292427), theme.colors[KodiTheme.SURFACE])
        assertEquals(argb(0xFF00BFFF), theme.colors[KodiTheme.PRIMARY])
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
        // white at alpha 0x66 over the background: 115
        assertEquals(argb(0xFF737373), theme.colors[KodiTheme.TEXT_SECONDARY])
        // white at alpha 0x33 over the background: 69
        assertEquals(argb(0xFF454545), theme.colors[KodiTheme.DIVIDER])
        assertEquals(listOf("background", "surface", "primary", "text", "textSecondary", "divider"), theme.colors.keys.toList())
    }

    private fun addon(vararg files: Pair<String, String>): File {
        val dir = temp.newFolder("plugin.video.test")
        for ((path, text) in files) {
            val file = File(dir, path)
            file.parentFile.mkdirs()
            file.writeText(text)
        }
        return dir
    }

    private fun skinFile(name: String, body: String) = "resources/skins/Default/1080i/$name" to xml(body)

    // ---- what is read from a file --------------------------------------------------------------------------------------------

    @Test
    fun aDarkSkinGivesADarkTheme() {
        val theme = KodiThemeParser.fromTexts(listOf(xml(darkSkin())))
        assertDarkSkin(theme)
        assertEquals(1, theme.files)
        assertEquals(0, theme.skipped)
        assertFalse(theme.isEmpty)
    }

    @Test
    fun aLightSkinGivesALightTheme() {
        val theme = KodiThemeParser.fromTexts(listOf(xml(listOf(
            uses("textcolor", "FF222222", 5), tint("FFFFFFFF", 4), tint("FFF0F0F0", 3), uses("colordiffuse", "22000000", 2),
            uses("focusedcolor", "FFD81B60", 2)
        ).joinToString("\n"))))
        assertEquals(false, theme.dark)
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.BACKGROUND])
        assertEquals(argb(0xFFF0F0F0), theme.colors[KodiTheme.SURFACE])
        assertEquals(argb(0xFFD81B60), theme.colors[KodiTheme.PRIMARY])
        assertEquals(argb(0xFF222222), theme.colors[KodiTheme.TEXT])
        // black at alpha 0x22 over white: (255 * 221 + 127) / 255 = 221
        assertEquals(argb(0xFFDDDDDD), theme.colors[KodiTheme.DIVIDER])
    }

    @Test
    fun elementsAndAttributesAreBothCounted() {
        // attributes 3 against elements 2, then elements 3 against attributes 2: the one with more uses wins both times
        val attributesWin = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FFFFFFFF", 2) + "\n" + (1..3).joinToString("\n") { "<label textcolor=\"FFEEEEEE\"/>" }
        ))
        assertEquals(argb(0xFFEEEEEE), attributesWin.colors[KodiTheme.TEXT])
        val elementsWin = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FFEEEEEE", 3) + "\n" + (1..2).joinToString("\n") { "<label textcolor=\"FFFFFFFF\"/>" }
        ))
        assertEquals(argb(0xFFEEEEEE), elementsWin.colors[KodiTheme.TEXT])
        // and the same for the tint of an image, as element and as attribute
        val fills = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FFFFFFFF", 2) + "\n" + uses("colordiffuse", "FF101010", 2) + "\n" + tint("FF202020", 3)
        ))
        assertEquals(argb(0xFF202020), fills.colors[KodiTheme.BACKGROUND])
        val fills2 = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FFFFFFFF", 2) + "\n" + uses("colordiffuse", "FF101010", 3) + "\n" + tint("FF202020", 2)
        ))
        assertEquals(argb(0xFF101010), fills2.colors[KodiTheme.BACKGROUND])
    }

    @Test
    fun theHighlightIsTakenFromFocusedcolorAndFocuscolorAlike() {
        val a = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 2) + "\n" + uses("focusedcolor", "FF00BFFF", 2) + "\n" + uses("focuscolor", "FFFF8800", 1)))
        assertEquals(argb(0xFF00BFFF), a.colors[KodiTheme.PRIMARY])
        val b = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 2) + "\n" + uses("focusedcolor", "FF00BFFF", 1) + "\n" + uses("focuscolor", "FFFF8800", 3)))
        assertEquals(argb(0xFFFF8800), b.colors[KodiTheme.PRIMARY])
    }

    @Test
    fun tagsAndAttributeNamesMayBeInAnyCaseAndValuesInSingleQuotes() {
        // three uses written in three unusual ways, against two plain ones of a colour that would win a tie (the smaller number wins it):
        // when any one of the three is not read, the two plain ones win
        val theme = KodiThemeParser.fromTexts(listOf(
            "<TextColor>FFEEEEEE</TextColor>\n<label TEXTCOLOR='FFEEEEEE'/>\n<label  textcolor  =  \"FFEEEEEE\" />\n" +
                "<label textcolor=\"FFDDDDDD\"/>\n<label textcolor=\"FFDDDDDD\"/>"
        ))
        assertEquals(argb(0xFFEEEEEE), theme.colors[KodiTheme.TEXT])
    }

    @Test
    fun whenTwoTextColoursAreUsedAsOftenTheSmallerValueDecidesIfTheSkinIsDark() {
        // black has the smaller number, so the skin is light, in whichever order the colours come
        for (texts in listOf(uses("textcolor", "FFFFFFFF", 2) + "\n" + uses("textcolor", "FF000000", 2),
            uses("textcolor", "FF000000", 2) + "\n" + uses("textcolor", "FFFFFFFF", 2))) {
            val theme = KodiThemeParser.fromTexts(listOf(texts))
            assertEquals(false, theme.dark)
            assertEquals(argb(0xFF000000), theme.colors[KodiTheme.TEXT])
        }
    }

    @Test
    fun theSizeOfTwoSoftTextColoursIsComparedWithoutSign() {
        // only soft text: white at 40% (0x66FFFFFF) against black at 67% (0xAA000000), used as often; as an unsigned number the first
        // is smaller, as a signed one it is the larger
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "AA000000", 2) + "\n" + uses("textcolor", "66FFFFFF", 2)))
        assertEquals(true, theme.dark)
    }

    @Test
    fun softTextThatCanBeReadIsUsedWhenNoSolidTextCan() {
        // a solid grey that is too faint on white (contrast 2.6) is the most used; black at 60% (grey 666666 on white) can be read, and
        // black at 20% (CCCCCC) cannot
        val theme = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FFA0A0A0", 5) + "\n" + uses("textcolor", "99000000", 2) + "\n" + uses("textcolor", "33000000", 3)
        ))
        assertEquals(false, theme.dark)
        assertEquals(argb(0xFF666666), theme.colors[KodiTheme.TEXT])
        assertNull(theme.colors[KodiTheme.TEXT_SECONDARY])
    }

    @Test
    fun sixDigitValuesAreSolid() {
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "EEEEEE", 2) + "\n" + uses("focusedcolor", "00bfff", 1)))
        assertEquals(argb(0xFFEEEEEE), theme.colors[KodiTheme.TEXT])
        assertEquals(argb(0xFF00BFFF), theme.colors[KodiTheme.PRIMARY])
    }

    @Test
    fun cssNamesAreUnderstoodInAnyCase() {
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "White", 2) + "\n" + uses("focusedcolor", "DeepSkyBlue", 2)))
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
        assertEquals(argb(0xFF00BFFF), theme.colors[KodiTheme.PRIMARY])
    }

    @Test
    fun theNamesOfTheSkinCountWhicheverFileTheyAreIn() {
        val names = "<colors><color name=\"Ink\">FFEEEEEE</color><color name=\"Glow\" extra=\"1\">FF44CC88</color></colors>"
        val uses = uses("textcolor", "ink", 2) + "\n" + uses("focusedcolor", "GLOW", 2)
        for (order in listOf(listOf(names, uses), listOf(uses, names))) {
            val theme = KodiThemeParser.fromTexts(order)
            assertEquals(argb(0xFFEEEEEE), theme.colors[KodiTheme.TEXT])
            assertEquals(argb(0xFF44CC88), theme.colors[KodiTheme.PRIMARY])
        }
    }

    @Test
    fun aNameOfTheSkinWinsOverACssName() {
        val theme = KodiThemeParser.fromTexts(listOf("<color name=\"white\">FFEEEEEE</color>\n" + uses("textcolor", "white", 2)))
        assertEquals(argb(0xFFEEEEEE), theme.colors[KodiTheme.TEXT])
    }

    @Test
    fun aNameWithSomethingThatIsNotAColourIsNotDefined() {
        // the value is not hex digits, so the name stays what the CSS list says it is
        val theme = KodiThemeParser.fromTexts(listOf("<color name=\"white\">not-a-colour</color>\n<color name=\"black\">12345</color>\n" + uses("textcolor", "white", 2)))
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
    }

    @Test
    fun variablesAndNamesThatAreNotKnownAreIgnored() {
        val theme = KodiThemeParser.fromTexts(listOf(xml(listOf(
            uses("textcolor", "\$VAR[ColorHighlight]", 3), uses("textcolor", "\$INFO[Window().Property(settings.color)]", 3),
            uses("textcolor", "panel_fg_90", 3), uses("textcolor", "PanelWhite30", 3), uses("textcolor", "", 3), uses("textcolor", "  ", 2),
            tint("\$VAR[x]", 2), tint("nope", 2), uses("focusedcolor", "PanelWhite100", 2)
        ).joinToString("\n"))))
        assertTrue(theme.isEmpty)
        assertNull(theme.dark)
    }

    @Test
    fun colourSettingsInsideCommentsDoNotCount() {
        val theme = KodiThemeParser.fromTexts(listOf(
            "<!-- " + uses("textcolor", "FF000000", 5) + " -->\n" + uses("textcolor", "FFFFFFFF", 1) +
                "\n<!-- one --><textcolor><!-- two -->FFFFFFFF</textcolor><!--\n" + uses("textcolor", "FF000000", 5) + "\n-->"
        ))
        assertEquals(true, theme.dark)
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
    }

    @Test
    fun aCommentThatIsNeverClosedTakesTheRestOfTheFileWithIt() {
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 1) + "\n<!-- never closed\n" + uses("textcolor", "FF000000", 9)))
        assertEquals(true, theme.dark)
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
    }

    @Test
    fun aFileThatIsNotWellFormedStillCounts() {
        val broken = "<window><control type=\"label\"><textcolor>FFFFFFFF</textcolor><unclosed></control>\n" +
            "<control type=\"image\" colordiffuse=\"FF101010\" <broken attr=\"x></control></window"
        val theme = KodiThemeParser.fromTexts(listOf(broken))
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
        assertEquals(argb(0xFF101010), theme.colors[KodiTheme.BACKGROUND])
    }

    @Test
    fun aValueLongerThanSixtyFourCharactersIsNoColour() {
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "F".repeat(65), 9) + "\n" + uses("textcolor", "FFFFFFFF", 1)))
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
        assertEquals(true, theme.dark)
    }

    // ---- what the theme is made of -------------------------------------------------------------------------------------------

    @Test
    fun nothingToFindMeansAnEmptyTheme() {
        val theme = KodiThemeParser.fromTexts(listOf(xml("<control type=\"label\"><label>Hello</label></control>"), "", "plain text"))
        assertTrue(theme.isEmpty)
        assertNull(theme.dark)
        assertEquals(3, theme.files)
        assertTrue(KodiTheme.EMPTY.isEmpty)
        assertEquals(0, KodiThemeParser.fromTexts(emptyList()).files)
    }

    @Test
    fun withoutTextColoursOnlyAHighlightCanBeSaid() {
        val theme = KodiThemeParser.fromTexts(listOf(uses("focusedcolor", "deepskyblue", 3) + "\n" + tint("FF101010", 5) + "\n" + uses("focusedcolor", "20FFFFFF", 9)))
        assertNull(theme.dark)
        assertEquals(mapOf(KodiTheme.PRIMARY to argb(0xFF00BFFF)), theme.colors)
    }

    @Test
    fun textThatDoesNotStandOutFromTheBackgroundIsPassedOver() {
        // mid grey on white has a contrast of 2.85, below the 3 that the app asks for; the dark grey that is used less takes its place
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FF999999", 10) + "\n" + uses("textcolor", "FF222222", 4) + "\n" + tint("FFFFFFFF", 5)))
        assertEquals(false, theme.dark)
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.BACKGROUND])
        assertEquals(argb(0xFF222222), theme.colors[KodiTheme.TEXT])
        assertNull(theme.colors[KodiTheme.TEXT_SECONDARY])
    }

    @Test
    fun whenOnlySeeThroughTextIsUsedItIsTheTextColour() {
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "66FFFFFF", 3) + "\n" + tint("FF000000", 2)))
        assertEquals(true, theme.dark)
        assertEquals(argb(0xFF000000), theme.colors[KodiTheme.BACKGROUND])
        // white at alpha 0x66 over black: 102
        assertEquals(argb(0xFF666666), theme.colors[KodiTheme.TEXT])
        assertNull(theme.colors[KodiTheme.TEXT_SECONDARY])
    }

    @Test
    fun theSofterTextIsDimmerThanTheTextAndStillReadable() {
        // white text; a see-through white at alpha 0x20 over black is #202020 (contrast 1.3: too weak); 0x40 gives #404040 (2.1: still too weak);
        // 0x50 gives #505050 (2.7); 0x60 gives #606060 (3.3): readable, so it is the one that is taken although it is used less than the weak ones
        val theme = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FFFFFFFF", 2) + "\n" + uses("textcolor", "20FFFFFF", 9) + "\n" + uses("textcolor", "50FFFFFF", 6) + "\n" + uses("textcolor", "60FFFFFF", 3) +
                "\n" + tint("FF000000", 2)
        ))
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
        assertEquals(argb(0xFF606060), theme.colors[KodiTheme.TEXT_SECONDARY])
    }

    @Test
    fun aHighlightThatMergesWithTheBackgroundIsNotTheAccent() {
        val theme = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FFFFFFFF", 3) + "\n" + tint("FF000000", 3) + "\n" + uses("focusedcolor", "FF111111", 9) + "\n" + uses("focusedcolor", "FF00BFFF", 2)
        ))
        assertEquals(argb(0xFF00BFFF), theme.colors[KodiTheme.PRIMARY])
    }

    @Test
    fun theSofterTextIsNeverTheTextItself() {
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 9) + "\n" + uses("textcolor", "66FFFFFF", 2) + "\n" + tint("FF000000", 2)))
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
        assertEquals(argb(0xFF666666), theme.colors[KodiTheme.TEXT_SECONDARY])
        // with nothing softer to show it is not there at all
        val alone = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 9) + "\n" + tint("FF000000", 2)))
        assertNull(alone.colors[KodiTheme.TEXT_SECONDARY])
    }

    @Test
    fun veryFaintTextTellsNothingAboutTheSkin() {
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "20FFFFFF", 5) + "\n" + tint("FF000000", 3)))
        assertNull(theme.dark)
        assertTrue(theme.isEmpty)
    }

    @Test
    fun aHighlightWithoutTextIsMadeSolidAsItIs() {
        val theme = KodiThemeParser.fromTexts(listOf(uses("focusedcolor", "A0FF8800", 2)))
        assertEquals(mapOf(KodiTheme.PRIMARY to argb(0xFFFF8800)), theme.colors)
    }

    @Test
    fun aHighlightThatIsSeeThroughIsNotTheAccent() {
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 3) + "\n" + uses("focusedcolor", "50FFFFFF", 9) + "\n" + uses("focusedcolor", "FF00BFFF", 1)))
        assertEquals(argb(0xFF00BFFF), theme.colors[KodiTheme.PRIMARY])
    }

    @Test
    fun aFillThatIsSeeThroughIsNoBackground() {
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 3) + "\n" + tint("40000000", 5)))
        assertEquals(true, theme.dark)
        assertEquals(mapOf(KodiTheme.TEXT to argb(0xFFFFFFFF)), theme.colors)
    }

    @Test
    fun theBackgroundIsOfTheSameKindAsTheSkin() {
        // white text: the light fill that is used most is the tint of ordinary pictures, not a background
        val dark = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 3) + "\n" + tint("FFFFFFFF", 9) + "\n" + tint("FF101010", 1)))
        assertEquals(argb(0xFF101010), dark.colors[KodiTheme.BACKGROUND])
        // dark text: the dark fill that is used most is a shadow, not a background
        val light = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FF111111", 3) + "\n" + tint("FF000000", 9) + "\n" + tint("FFEEEEEE", 1)))
        assertEquals(argb(0xFFEEEEEE), light.colors[KodiTheme.BACKGROUND])
        // a fill that is neither (mid grey) is neither, for a dark skin and for a light one
        val none = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 3) + "\n" + tint("FF808080", 5)))
        assertNull(none.colors[KodiTheme.BACKGROUND])
        val none2 = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FF111111", 3) + "\n" + tint("FF808080", 5)))
        assertNull(none2.colors[KodiTheme.BACKGROUND])
    }

    @Test
    fun aLightSkinWithoutFillsStillHasItsText() {
        // the text is read against white then, not against black
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FF222222", 3)))
        assertEquals(false, theme.dark)
        assertEquals(mapOf(KodiTheme.TEXT to argb(0xFF222222)), theme.colors)
    }

    @Test
    fun aTieIsDecidedByTheColourValueWithoutSign() {
        // two softer texts used twice each: 0x66FFFFFF is the smaller colour, though as a signed number it is the larger
        val theme = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FFFFFFFF", 3) + "\n" + uses("textcolor", "FFAAAAAA", 2) + "\n" + uses("textcolor", "66FFFFFF", 2)
        ))
        assertEquals(argb(0xFF666666), theme.colors[KodiTheme.TEXT_SECONDARY])
    }

    @Test
    fun aNameThatLooksLikeHexDigitsIsStillAName() {
        val theme = KodiThemeParser.fromTexts(listOf("<color name=\"FFFFFF\">FF000000</color>\n" + uses("textcolor", "FFFFFF", 3)))
        assertEquals(false, theme.dark)
        assertEquals(argb(0xFF000000), theme.colors[KodiTheme.TEXT])
    }

    @Test
    fun aSurfaceMustDifferFromTheBackground() {
        val theme = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FFFFFFFF", 3) + "\n" + tint("FF101010", 5) + "\n" + tint("FF111111", 4) + "\n" + tint("FF202020", 1)
        ))
        assertEquals(argb(0xFF101010), theme.colors[KodiTheme.BACKGROUND])
        assertEquals(argb(0xFF202020), theme.colors[KodiTheme.SURFACE])
    }

    @Test
    fun thereIsNoSurfaceWithoutABackgroundOrWithNothingElse() {
        val only = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 3) + "\n" + tint("FF101010", 5)))
        assertNull(only.colors[KodiTheme.SURFACE])
        assertNull(only.colors[KodiTheme.DIVIDER])
        val none = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 3)))
        assertNull(none.colors[KodiTheme.BACKGROUND])
        assertNull(none.colors[KodiTheme.SURFACE])
        assertNull(none.colors[KodiTheme.DIVIDER])
    }

    @Test
    fun aFillThatIsSeeThroughIsNoSurface() {
        val theme = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 3) + "\n" + tint("FF202020", 5) + "\n" + tint("70000000", 4)))
        assertEquals(argb(0xFF202020), theme.colors[KodiTheme.BACKGROUND])
        assertNull(theme.colors[KodiTheme.SURFACE])
    }

    @Test
    fun theSideOfTheTextDecidesWhichFaintFillIsADivider() {
        // dark skin: the faint white is one, the faint dark grey (brightness 0.05) is not, though it is used more
        val dark = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FFFFFFFF", 3) + "\n" + tint("FF000000", 3) + "\n" + uses("colordiffuse", "22FFFFFF", 2) + "\n" + uses("colordiffuse", "22404040", 9)
        ))
        assertEquals(argb(0xFF222222), dark.colors[KodiTheme.DIVIDER])
        // light skin: the other way round
        val light = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FF222222", 3) + "\n" + tint("FFFFFFFF", 3) + "\n" + uses("colordiffuse", "22000000", 2) + "\n" + uses("colordiffuse", "22FFFFFF", 9) +
                "\n" + uses("colordiffuse", "22E0E0E0", 9)
        ))
        assertEquals(argb(0xFFDDDDDD), light.colors[KodiTheme.DIVIDER])
    }

    @Test
    fun aDividerIsAFaintFillOnTheSideOfTheText() {
        val theme = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FFFFFFFF", 3) + "\n" + tint("FF000000", 3) + "\n" + uses("colordiffuse", "22FFFFFF", 2) + "\n" + uses("colordiffuse", "22000000", 9)
        ))
        // white at alpha 0x22 over black: (255 * 34 + 127) / 255 = 34
        assertEquals(argb(0xFF222222), theme.colors[KodiTheme.DIVIDER])
        // too faint (alpha 0x08), too solid (alpha 0x70) or too close to the background: none
        val faint = KodiThemeParser.fromTexts(listOf(uses("textcolor", "FFFFFFFF", 3) + "\n" + tint("FF000000", 3) + "\n" + uses("colordiffuse", "08FFFFFF", 2) + "\n" + uses("colordiffuse", "70FFFFFF", 2)))
        assertNull(faint.colors[KodiTheme.DIVIDER])
    }

    @Test
    fun tiesGoToTheSmallerColourWhateverTheOrder() {
        val a = uses("textcolor", "FFFFFFFF", 2)
        val b = uses("textcolor", "FFEEEEEE", 2)
        val one = KodiThemeParser.fromTexts(listOf(a, b))
        val other = KodiThemeParser.fromTexts(listOf(b, a))
        assertEquals(argb(0xFFEEEEEE), one.colors[KodiTheme.TEXT])
        assertEquals(one.colors, other.colors)
        assertEquals(one.dark, other.dark)
    }

    @Test
    fun theSameColourWrittenInDifferentWaysIsCountedTogether() {
        // white as FFFFFFFF, ffffffff, FFFFFF and the name: 4 uses between them, against 3 for a grey
        val theme = KodiThemeParser.fromTexts(listOf(
            uses("textcolor", "FFFFFFFF", 1) + "\n" + uses("textcolor", "ffffffff", 1) + "\n" + uses("textcolor", "FFFFFF", 1) + "\n" + uses("textcolor", "white", 1) +
                "\n" + uses("textcolor", "FFEEEEEE", 3)
        ))
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
    }

    // ---- limits of what is kept ---------------------------------------------------------------------------------------------------

    @Test
    fun onlyTheFirstFourThousandDifferentValuesAreKept() {
        val many = (1..KodiThemeParser.MAX_VALUES).joinToString("\n") { "<textcolor>FF%06X</textcolor>".format(it) }
        // a value that is new after that is not counted, however often it is used; one that was kept still counts
        val after = uses("textcolor", "FFFFFFFF", 50) + "\n" + uses("textcolor", "FF000001", 3)
        val theme = KodiThemeParser.fromTexts(listOf(many, after))
        assertEquals(false, theme.dark)
        assertEquals(argb(0xFF000001), theme.colors[KodiTheme.TEXT])
    }

    @Test
    fun hostileFilesAreReadInGoodTime() {
        val started = System.nanoTime()
        val texts = listOf(
            "<!--".repeat(500_000),
            "textcolor" + " ".repeat(2_000_000),
            "<textcolor>" + "a".repeat(2_000_000),
            "<color name=\"" + "a".repeat(2_000_000),
            "<res " + "x".repeat(1_000_000),
            ("<textcolor> </textcolor" + " ").repeat(80_000)
        )
        val theme = KodiThemeParser.fromTexts(texts)
        assertTrue(theme.isEmpty)
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 20_000_000_000L)
    }

    // ---- reading the files of an add-on ------------------------------------------------------------------------------------------

    @Test
    fun theSkinFilesOfAPluginAreRead() {
        val dir = addon(
            skinFile("Home.xml", darkSkin()),
            "resources/skins/Default/1080i/Dialog.XML" to xml(""),
            "resources/skins/Default/media/notes.txt" to uses("textcolor", "FF000000", 50),
            "resources/settings.xml" to xml(uses("textcolor", "FF000000", 50)),
            "default.py" to uses("textcolor", "FF000000", 50)
        )
        val theme = KodiThemeParser.read(dir)
        assertDarkSkin(theme)
        assertEquals(2, theme.files)
        assertEquals(0, theme.skipped)
    }

    @Test
    fun readingTheFilesGivesTheSameAsReadingTheirText() {
        val body = darkSkin()
        val fromFiles = KodiThemeParser.read(addon(skinFile("Home.xml", body)))
        val fromText = KodiThemeParser.fromTexts(listOf(xml(body)))
        assertEquals(fromText.colors, fromFiles.colors)
        assertEquals(fromText.dark, fromFiles.dark)
    }

    @Test
    fun aFileWithAByteOrderMarkIsRead() {
        val dir = addon("resources/skins/Default/1080i/Home.xml" to "\uFEFF" + xml(uses("textcolor", "FFEEEEEE", 2)))
        assertEquals(argb(0xFFEEEEEE), KodiThemeParser.read(dir).colors[KodiTheme.TEXT])
    }

    @Test
    fun anAddOnWithoutSkinFilesOrWithoutAFolderIsEmpty() {
        assertTrue(KodiThemeParser.read(addon("default.py" to "print(1)")).isEmpty)
        assertTrue(KodiThemeParser.read(File(temp.root, "not-there")).isEmpty)
        val file = File(temp.root, "a-file.txt")
        file.writeText("x")
        assertTrue(KodiThemeParser.read(file).isEmpty)
        assertEquals(0, KodiThemeParser.read(File(temp.root, "not-there")).files)
    }

    @Test
    fun aPlainAddOnIsNotReadOutsideItsSkinFolder() {
        val dir = addon(
            skinFile("Home.xml", uses("textcolor", "FFEEEEEE", 2)),
            "colors/defaults.xml" to "<colors><color name=\"Ink\">FF000000</color></colors>",
            "1080i/Home.xml" to xml(uses("textcolor", "FF000000", 9)),
            "addon.xml" to "<addon id=\"plugin.video.test\" version=\"1.0.0\"><extension point=\"xbmc.python.pluginsource\" library=\"default.py\"/></addon>"
        )
        val theme = KodiThemeParser.read(dir)
        assertEquals(1, theme.files)
        assertEquals(argb(0xFFEEEEEE), theme.colors[KodiTheme.TEXT])
    }

    @Test
    fun aSkinAddOnIsReadThroughItsColorsFolderAndItsResolutions() {
        val manifest = """<?xml version="1.0" encoding="UTF-8"?>
            |<addon id="skin.test" name="Test skin" version="1.0.0" provider-name="x">
            |  <extension point="xbmc.gui.skin" debugging="false">
            |    <res width="1920" height="1080" aspect="16x9" default="true" folder="16x9" />
            |    <res width="1280" height="720" aspect="16x9" folder='720p' />
            |    <res width="1920" height="1080" aspect="16x9" folder="16x9" />
            |    <res width="1" height="1" folder=".." />
            |    <res width="1" height="1" folder="a/b" />
            |  </extension>
            |</addon>""".trimMargin()
        val dir = addon(
            "addon.xml" to manifest,
            "colors/defaults.xml" to "<colors><color name=\"Ink\">FFFFFFFF</color><color name=\"Night\">FF101010</color><color name=\"Accent\">FFFF8800</color></colors>",
            "16x9/Home.xml" to xml(uses("textcolor", "Ink", 3) + "\n" + tint("Night", 3) + "\n" + uses("focusedcolor", "Accent", 2)),
            "720p/Home.xml" to xml(uses("textcolor", "Ink", 1)),
            "other/Home.xml" to xml(uses("textcolor", "FF000000", 99)),
            "a/b/Home.xml" to xml(uses("textcolor", "FF000000", 99))
        )
        // a folder above the add-on, which a name like ".." would reach
        File(dir.parentFile, "stray.xml").writeText(uses("textcolor", "FF000000", 99))
        val theme = KodiThemeParser.read(dir)
        assertEquals(3, theme.files)
        assertEquals(true, theme.dark)
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
        assertEquals(argb(0xFF101010), theme.colors[KodiTheme.BACKGROUND])
        assertEquals(argb(0xFFFF8800), theme.colors[KodiTheme.PRIMARY])
    }

    @Test
    fun theColourSetThatIsCalledDefaultsWinsWhateverTheOrderOfTheFiles() {
        val home = skinFile("Home.xml", uses("textcolor", "FFFFFFFF", 3) + "\n" + uses("focusedcolor", "Accent", 2))
        val dir = addon(
            home,
            "resources/skins/Default/colors/blue.xml" to "<colors><color name=\"Accent\">FF0000FF</color></colors>",
            "resources/skins/Default/colors/zzz.xml" to "<colors><color name=\"Accent\">FFFF0000</color></colors>",
            "resources/skins/Default/colors/defaults.XML" to "<colors><color name=\"Accent\">FF00FF00</color></colors>"
        )
        assertEquals(argb(0xFF00FF00), KodiThemeParser.read(dir).colors[KodiTheme.PRIMARY])
        // without it, the first definition counts
        val dir2 = temp.newFolder("plugin.video.second")
        File(dir2, "resources/skins/Default/1080i").mkdirs()
        File(dir2, "resources/skins/Default/1080i/Home.xml").writeText(home.second)
        File(dir2, "resources/skins/Default/colors").mkdirs()
        File(dir2, "resources/skins/Default/colors/blue.xml").writeText("<colors><color name=\"Accent\">FF0000FF</color></colors>")
        File(dir2, "resources/skins/Default/colors/zzz.xml").writeText("<colors><color name=\"Accent\">FFFF0000</color></colors>")
        assertEquals(argb(0xFF0000FF), KodiThemeParser.read(dir2).colors[KodiTheme.PRIMARY])
    }

    @Test
    fun onlyTheFirstFiveThousandNamesAreKeptExceptThoseOfDefaults() {
        val table = (1..KodiThemeParser.MAX_NAMES).joinToString("") { "<color name=\"n$it\">FF000000</color>" }
        val dir = addon(
            "resources/skins/Default/colors/a.xml" to "<colors>$table</colors>",
            "resources/skins/Default/colors/b.xml" to "<colors><color name=\"late\">FF888888</color></colors>",
            skinFile("c.xml", uses("textcolor", "late", 5) + "\n" + uses("textcolor", "n1", 3) + "\n" + uses("textcolor", "FFEEEEEE", 1)),
            "resources/skins/Default/colors/defaults.xml" to "<colors><color name=\"n1\">FFFFFFFF</color></colors>"
        )
        val theme = KodiThemeParser.read(dir)
        // "late" was left out (it would be grey, used 5 times, and would win); n1 was made white by defaults, and its 3 uses win over the one of EEEEEE
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
        assertEquals(true, theme.dark)
    }

    @Test
    fun aFileThatIsTooBigIsLeftOutAndCounted() {
        val dir = addon(
            skinFile("Home.xml", uses("textcolor", "FFEEEEEE", 2)),
            skinFile("Big.xml", " ".repeat(KodiThemeParser.MAX_FILE_BYTES.toInt() + 10) + uses("textcolor", "FF000000", 99))
        )
        val theme = KodiThemeParser.read(dir)
        assertEquals(1, theme.files)
        assertEquals(1, theme.skipped)
        assertEquals(argb(0xFFEEEEEE), theme.colors[KodiTheme.TEXT])
    }

    @Test
    fun aFileOfExactlyTheLimitIsRead() {
        val body = uses("textcolor", "FFEEEEEE", 2)
        val padding = KodiThemeParser.MAX_FILE_BYTES.toInt() - body.length
        val dir = addon(skinFile("Edge.xml", "").let { it.first to body + " ".repeat(padding) })
        assertEquals(KodiThemeParser.MAX_FILE_BYTES, File(dir, "resources/skins/Default/1080i/Edge.xml").length())
        val theme = KodiThemeParser.read(dir)
        assertEquals(1, theme.files)
        assertEquals(0, theme.skipped)
    }

    @Test
    fun onlyTheFirstFourHundredFilesAreRead() {
        val files = (1..KodiThemeParser.MAX_FILES + 5).map { skinFile("f%03d.xml".format(it), uses("textcolor", "FFFFFFFF", 1)) }
        val theme = KodiThemeParser.read(addon(*files.toTypedArray()))
        assertEquals(KodiThemeParser.MAX_FILES, theme.files)
        assertEquals(5, theme.skipped)
    }

    @Test
    fun theSizeOfAllTheFilesTogetherIsLimited() {
        // 8 files of exactly 2 MiB are the 16 MiB that are allowed, the ninth does not fit
        val body = uses("textcolor", "FFFFFFFF", 1)
        val files = (1..9).map { "resources/skins/Default/1080i/big%d.xml".format(it) to body + " ".repeat(KodiThemeParser.MAX_FILE_BYTES.toInt() - body.length) }
        val theme = KodiThemeParser.read(addon(*files.toTypedArray()))
        assertEquals(8, theme.files)
        assertEquals(1, theme.skipped)
        assertEquals(KodiThemeParser.MAX_TOTAL_BYTES, 8 * KodiThemeParser.MAX_FILE_BYTES)
    }

    @Test
    fun whenThereAreTooManyFilesTheLaterNamesAreTheOnesLeftOut() {
        val white = (1..KodiThemeParser.MAX_FILES).map { skinFile("f%03d.xml".format(it), uses("textcolor", "FFFFFFFF", 1)) }
        val black = (KodiThemeParser.MAX_FILES + 1..KodiThemeParser.MAX_FILES + 5).map { skinFile("f%03d.xml".format(it), uses("textcolor", "FF000000", 500)) }
        val theme = KodiThemeParser.read(addon(*(white + black).toTypedArray()))
        assertEquals(5, theme.skipped)
        assertEquals(true, theme.dark)
        assertEquals(argb(0xFFFFFFFF), theme.colors[KodiTheme.TEXT])
    }

    @Test
    fun onlyTheFirstSixteenResolutionFoldersOfASkinAreRead() {
        val res = (1..20).joinToString("\n") { "<res width=\"1\" height=\"1\" folder=\"r%02d\"/>".format(it) }
        val manifest = "<addon id=\"skin.many\" version=\"1.0.0\"><extension point=\"xbmc.gui.skin\">$res</extension></addon>"
        val files = (1..20).map { "r%02d/Home.xml".format(it) to xml(uses("textcolor", "FFFFFFFF", 1)) }
        val theme = KodiThemeParser.read(addon("addon.xml" to manifest, *files.toTypedArray()))
        assertEquals(KodiThemeParser.MAX_RESOLUTIONS, theme.files)
    }

    @Test
    fun folderDepthIsLimited() {
        var path = "resources/skins"
        for (i in 1..KodiThemeParser.MAX_DEPTH) path += "/d$i"
        val dir = addon(
            "$path/ok.xml" to xml(uses("textcolor", "FFEEEEEE", 2)),
            "$path/d${KodiThemeParser.MAX_DEPTH + 1}/too-deep.xml" to xml(uses("textcolor", "FF000000", 99))
        )
        val theme = KodiThemeParser.read(dir)
        assertEquals(1, theme.files)
        assertEquals(argb(0xFFEEEEEE), theme.colors[KodiTheme.TEXT])
    }

    @Test
    fun aLinkToAFolderIsNotEntered() {
        val outside = temp.newFolder("outside")
        File(outside, "Home.xml").writeText(uses("textcolor", "FF000000", 99))
        val dir = addon(skinFile("Home.xml", uses("textcolor", "FFEEEEEE", 2)))
        try {
            java.nio.file.Files.createSymbolicLink(File(dir, "resources/skins/Default/linked").toPath(), outside.toPath())
        } catch (e: Exception) {
            assumeNoException("this system makes no links", e)
        }
        val theme = KodiThemeParser.read(dir)
        assertEquals(1, theme.files)
        assertEquals(argb(0xFFEEEEEE), theme.colors[KodiTheme.TEXT])
    }

    @Test
    fun aFolderThatIsALinkAsTheSkinFolderIsNotEntered() {
        val outside = temp.newFolder("outside")
        File(outside, "Home.xml").writeText(uses("textcolor", "FF000000", 99))
        val dir = temp.newFolder("plugin.video.linked")
        File(dir, "resources").mkdirs()
        try {
            java.nio.file.Files.createSymbolicLink(File(dir, "resources/skins").toPath(), outside.toPath())
        } catch (e: Exception) {
            assumeNoException("this system makes no links", e)
        }
        assertTrue(KodiThemeParser.read(dir).isEmpty)
        assertEquals(0, KodiThemeParser.read(dir).files)
    }

    @Test
    fun stoppingGivesNothing() {
        val dir = addon(skinFile("Home.xml", darkSkin()), skinFile("Other.xml", darkSkin()))
        assertTrue(KodiThemeParser.read(dir, cancelled = { true }).isEmpty)
        // asked again and again: it stops as soon as the answer turns to yes, in the middle of the files
        for (stopAt in 1..8) {
            val asked = AtomicInteger()
            val theme = KodiThemeParser.read(dir, cancelled = { asked.incrementAndGet() >= stopAt })
            if (asked.get() >= stopAt) assertTrue("stop at $stopAt", theme.isEmpty && theme.files == 0)
        }
        assertFalse(KodiThemeParser.read(dir).isEmpty)
    }
}
