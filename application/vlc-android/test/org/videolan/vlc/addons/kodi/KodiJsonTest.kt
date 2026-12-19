package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class KodiJsonTest {
    private fun refused(text: String) {
        try {
            KodiJson.parse(text)
            fail("expected the text to be refused: $text")
        } catch (e: KodiJson.JsonException) {
            // expected
        }
    }

    @Test
    fun valuesGoThereAndBack() {
        val value = linkedMapOf(
            "text" to "a \"quoted\" line\nwith a tab\t and a back\\slash",
            "number" to 42L,
            "negative" to -7L,
            "fraction" to 1.5,
            "yes" to true,
            "no" to false,
            "nothing" to null,
            "list" to listOf("a", 1L, null, listOf<Any?>(), emptyMap<String, Any?>()),
            "nested" to linkedMapOf("deeper" to linkedMapOf("deepest" to "x"))
        )
        assertEquals(value, KodiJson.parse(KodiJson.render(value)))
    }

    @Test
    fun wholeNumbersAreLongsAndOthersAreDoubles() {
        assertEquals(12L, KodiJson.parse("12"))
        assertEquals(-3L, KodiJson.parse("-3"))
        assertEquals(1.25, KodiJson.parse("1.25"))
        assertEquals(1000.0, KodiJson.parse("1e3"))
        assertEquals(0.5, KodiJson.parse("5E-1"))
    }

    @Test
    fun textWithControlCharactersIsEscaped() {
        val text = "a\u0001b\u2028c"
        val written = KodiJson.render(text)
        assertTrue(!written.contains('\u0001'))
        assertTrue(!written.contains('\u2028'))
        assertEquals(text, KodiJson.parse(written))
    }

    @Test
    fun unicodeEscapesAreRead() {
        assertEquals("A\u00e9\u20ac", KodiJson.parse("\"\\u0041\\u00e9\\u20ac\""))
        assertEquals("a/b", KodiJson.parse("\"a\\/b\""))
    }

    @Test
    fun whiteSpaceAroundValuesIsFine() {
        assertEquals(mapOf("a" to listOf(1L, 2L)), KodiJson.parse("  {\n \"a\" : [ 1 ,\t2 ] }\r\n "))
        assertNull(KodiJson.parse(" null "))
    }

    @Test
    fun brokenTextIsRefused() {
        refused("")
        refused("{")
        refused("[1,")
        refused("{\"a\":}")
        refused("{\"a\" 1}")
        refused("{a:1}")
        refused("[1 2]")
        refused("tru")
        refused("nul")
        refused("\"unterminated")
        refused("\"bad \\u12 escape\"")
        refused("1.")
        refused("1e")
        refused("-")
        refused("{} {}")
        refused("[] x")
    }

    @Test
    fun deepNestingIsRefused() {
        refused("[".repeat(100) + "]".repeat(100))
        // 20 levels are fine
        assertTrue(KodiJson.parse("[".repeat(20) + "]".repeat(20)) is List<*>)
    }

    @Test
    fun aHugeTextIsRefusedBeforeItIsRead() {
        refused("[" + "1,".repeat(3 * 1024 * 1024) + "1]")
    }

    @Test
    fun nonFiniteNumbersAreWrittenAsNull() {
        assertEquals("null", KodiJson.render(Double.NaN))
        assertEquals("null", KodiJson.render(Double.POSITIVE_INFINITY))
    }
}
