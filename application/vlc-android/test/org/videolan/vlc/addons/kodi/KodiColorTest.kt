package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KodiColorTest {
    private fun argb(value: Long) = value.toInt()

    // ---- hex values --------------------------------------------------------------------------------------------------------

    @Test
    fun eightDigitsAreAlphaRedGreenBlue() {
        assertEquals(argb(0x66FFFFFF), KodiColor.parseHex("66FFFFFF"))
        assertEquals(argb(0xFF112233), KodiColor.parseHex("FF112233"))
        assertEquals(argb(0x00000000), KodiColor.parseHex("00000000"))
    }

    @Test
    fun sixDigitsAreSolid() {
        assertEquals(argb(0xFF112233), KodiColor.parseHex("112233"))
        assertEquals(argb(0xFF000000), KodiColor.parseHex("000000"))
    }

    @Test
    fun upperAndLowerCaseAndSpacesAround() {
        assertEquals(argb(0xAABBCCDD), KodiColor.parseHex("aabbccdd"))
        assertEquals(argb(0xAABBCCDD), KodiColor.parseHex("AaBbCcDd"))
        assertEquals(argb(0x66FFFFFF), KodiColor.parseHex("  66FFFFFF \n"))
    }

    @Test
    fun whatIsNotSixOrEightHexDigitsIsRefused() {
        for (text in listOf("", "1", "12345", "1234567", "123456789", "GG0000", "#112233", "0x112233", "ff 112233", "11 2233", "+12345", "-12345", "１２３４５６")) {
            assertNull("'$text'", KodiColor.parseHex(text))
        }
    }

    // ---- alpha, brightness, contrast ---------------------------------------------------------------------------------------------

    @Test
    fun alphaAndSolid() {
        assertEquals(0x66, KodiColor.alpha(argb(0x66FFFFFF)))
        assertEquals(0xFF, KodiColor.alpha(argb(0xFF000000)))
        assertEquals(0, KodiColor.alpha(argb(0x00123456)))
        assertEquals(argb(0xFF123456), KodiColor.solid(argb(0x00123456)))
        assertEquals(argb(0xFF123456), KodiColor.solid(argb(0x66123456)))
    }

    @Test
    fun brightnessGoesFromBlackToWhiteAndIgnoresAlpha() {
        assertEquals(0.0, KodiColor.luminance(KodiColor.BLACK), 1e-12)
        assertEquals(1.0, KodiColor.luminance(KodiColor.WHITE), 1e-9)
        assertEquals(KodiColor.luminance(argb(0xFFFFFFFF)), KodiColor.luminance(argb(0x00FFFFFF)), 0.0)
        // the formula of AddonThemeResolver, for a colour in between: sRGB 0x80 is a brightness of about 0.2159
        assertEquals(0.2159, KodiColor.luminance(argb(0xFF808080)), 0.0005)
        // the exact values of the formula (sRGB to linear light, then the weights of red, green and blue), on both sides of the bend at 0.03928
        assertEquals(0.003035, KodiColor.luminance(argb(0xFF0A0A0A)), 1e-6)
        assertEquals(0.003347, KodiColor.luminance(argb(0xFF0B0B0B)), 1e-6)
        assertEquals(0.008023, KodiColor.luminance(argb(0xFF161616)), 1e-6)
        assertEquals(0.051269, KodiColor.luminance(argb(0xFF404040)), 1e-6)
        assertEquals(0.527115, KodiColor.luminance(argb(0xFFC0C0C0)), 1e-6)
        assertEquals(0.032565, KodiColor.luminance(argb(0xFF123456)), 1e-6)
        // green is brighter than red, red than blue
        assertTrue(KodiColor.luminance(argb(0xFF00FF00)) > KodiColor.luminance(argb(0xFFFF0000)))
        assertTrue(KodiColor.luminance(argb(0xFFFF0000)) > KodiColor.luminance(argb(0xFF0000FF)))
    }

    @Test
    fun contrastIsTwentyOneForBlackOnWhiteAndOneForTheSame() {
        assertEquals(21.0, KodiColor.contrast(KodiColor.BLACK, KodiColor.WHITE), 1e-9)
        assertEquals(21.0, KodiColor.contrast(KodiColor.WHITE, KodiColor.BLACK), 1e-9)
        assertEquals(1.0, KodiColor.contrast(argb(0xFF123456), argb(0xFF123456)), 1e-12)
        // alpha does not count
        assertEquals(21.0, KodiColor.contrast(argb(0x11000000), argb(0x22FFFFFF)), 1e-9)
    }

    // ---- laying a colour over another ---------------------------------------------------------------------------------------

    @Test
    fun aSolidColourStaysAndASeeThroughOneLetsTheBottomShow() {
        assertEquals(argb(0xFF123456), KodiColor.over(argb(0xFF123456), argb(0xFF654321)))
        assertEquals(argb(0xFF654321), KodiColor.over(argb(0x00123456), argb(0xFF654321)))
    }

    @Test
    fun mixingFollowsTheAlphaAndRoundsToTheNearestValue() {
        // 0x66 = 102 of 255: white at 40% over 0x16 gives (255 * 102 + 22 * 153 + 127) / 255 = 115 = 0x73
        assertEquals(argb(0xFF737373), KodiColor.over(argb(0x66FFFFFF), argb(0xFF161616)))
        // half see-through black over white: (0 + 255 * 127 + 127) / 255 = 127
        assertEquals(argb(0xFF7F7F7F), KodiColor.over(argb(0x80000000), KodiColor.WHITE))
        // 0x99 at alpha 0x80 over black is 76.8: it rounds to 77 = 0x4D
        assertEquals(argb(0xFF4D4D4D), KodiColor.over(argb(0x80999999), KodiColor.BLACK))
    }

    @Test
    fun theResultIsAlwaysSolid() {
        for (alpha in listOf(0, 1, 0x40, 0x80, 0xFE, 0xFF)) {
            assertEquals(0xFF, KodiColor.alpha(KodiColor.over((alpha shl 24) or 0x123456, argb(0x00ABCDEF))))
        }
    }

    @Test
    fun theThreeChannelsAreMixedSeparately() {
        // top 0x80 / 0x40 / 0xC0 at alpha 0x99 (153) over 0x20 / 0x60 / 0xE0:
        //   (0x80 * 153 + 0x20 * 102 + 127) / 255 = (19584 + 3264 + 127) / 255 = 90
        //   (0x40 * 153 + 0x60 * 102 + 127) / 255 = (9792 + 9792 + 127) / 255 = 77
        //   (0xC0 * 153 + 0xE0 * 102 + 127) / 255 = (29376 + 22848 + 127) / 255 = 205
        assertEquals(argb(0xFF000000) or (90 shl 16) or (77 shl 8) or 205, KodiColor.over(argb(0x998040C0), argb(0xFF2060E0)))
    }

    // ---- writing a colour -----------------------------------------------------------------------------------------------------

    @Test
    fun aSolidColourIsWrittenWithSixDigitsAndAnyOtherWithEight() {
        assertEquals("#00BFFF", KodiColor.format(argb(0xFF00BFFF)))
        assertEquals("#000000", KodiColor.format(KodiColor.BLACK))
        assertEquals("#8A2BE2", KodiColor.format(argb(0xFF8A2BE2)))
        assertEquals("#123456", KodiColor.format(argb(0xFF123456)))
        assertEquals("#66FFFFFF", KodiColor.format(argb(0x66FFFFFF)))
        assertEquals("#00123456", KodiColor.format(argb(0x00123456)))
        assertEquals("#FE123456", KodiColor.format(argb(0xFE123456)))
    }

    // ---- the names -----------------------------------------------------------------------------------------------------------------

    @Test
    fun theCssNamesAreAllThere() {
        assertEquals(148, KodiColorNames.size)
        assertEquals(0xFFFFFF, KodiColorNames.rgb("white"))
        assertEquals(0x000000, KodiColorNames.rgb("black"))
        assertEquals(0x00BFFF, KodiColorNames.rgb("deepskyblue"))
        assertEquals(0x696969, KodiColorNames.rgb("dimgrey"))
        assertEquals(0x696969, KodiColorNames.rgb("dimgray"))
        assertEquals(KodiColorNames.rgb("gray"), KodiColorNames.rgb("grey"))
        assertEquals(0x808080, KodiColorNames.rgb("grey"))
        assertEquals(0x008000, KodiColorNames.rgb("green"))
        assertEquals(0x00FF00, KodiColorNames.rgb("lime"))
        assertEquals(0xFF0000, KodiColorNames.rgb("red"))
        assertEquals(0xFFFF00, KodiColorNames.rgb("yellow"))
        assertEquals(0x663399, KodiColorNames.rgb("rebeccapurple"))
        assertEquals(0xFAFAD2, KodiColorNames.rgb("lightgoldenrodyellow"))
    }

    @Test
    fun everyNameHasItsValue() {
        // the list as it was taken from the CSS colour tables, one "name:RRGGBB" line each, in the order of the names
        val text = KodiColorNames.entries.toSortedMap().entries.joinToString("") { "%s:%06X\n".format(it.key, it.value) }
        val sum = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        assertEquals("a0c9661dc6629343dc21cab243cd250e3b88e3349e6c7a8ecca7d9e3b1cb224c", sum)
        assertTrue(KodiColorNames.entries.values.all { it in 0..0xFFFFFF })
        assertTrue(KodiColorNames.entries.keys.all { it == it.lowercase() && it.isNotEmpty() })
    }

    @Test
    fun aNameIsFoundWhateverTheCaseAndSpaces() {
        assertEquals(0x00BFFF, KodiColorNames.rgb("DeepSkyBlue"))
        assertEquals(0x00BFFF, KodiColorNames.rgb("  DEEPSKYBLUE "))
    }

    @Test
    fun whatIsNotOnTheListIsNotFound() {
        assertNull(KodiColorNames.rgb(""))
        assertNull(KodiColorNames.rgb("transparent"))
        assertNull(KodiColorNames.rgb("panel_fg_90"))
        assertNull(KodiColorNames.rgb("whitex"))
        assertNull(KodiColorNames.rgb("#ffffff"))
    }
}
