
package org.videolan.vlc.addons.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** EVLC: tests for the strict JSON reader of the add-on engine. */
class StrictJsonTest {
    private fun bad(text: String, part: String = "") {
        try {
            StrictJson.parse(text)
            fail("should have been rejected: $text")
        } catch (e: StrictJsonException) {
            assertTrue("'${e.message}' should contain '$part'", e.message!!.contains(part))
        }
    }

    @Test
    fun readsPlainValues() {
        assertEquals(mapOf("a" to 1L, "b" to listOf(true, false, null), "c" to "x\ny"), StrictJson.parse("""{"a":1,"b":[true,false,null],"c":"x\ny"}"""))
        assertEquals(1.5, StrictJson.parse("1.5"))
        assertEquals(-12L, StrictJson.parse(" -12 "))
        assertEquals(0L, StrictJson.parse("-0"))
        assertEquals(1000.0, StrictJson.parse("1e3"))
        assertEquals("", StrictJson.parse("\"\""))
        assertEquals(emptyMap<String, Any?>(), StrictJson.parse(" { } "))
        assertEquals(emptyList<Any?>(), StrictJson.parse("[ ]"))
    }

    @Test
    fun readsEscapesAndSurrogatePairs() {
        assertEquals("a\"b\\c/d\b\u000C\n\r\t", StrictJson.parse("\"a\\\"b\\\\c\\/d\\b\\f\\n\\r\\t\""))
        assertEquals("\uD83D\uDE00", StrictJson.parse("\"\\uD83D\\uDE00\""))
        assertEquals("\u00e9", StrictJson.parse("\"\\u00e9\""))
    }

    @Test
    fun readsUtf8Bytes() {
        val m = StrictJson.parse("{\"a\":\"\u00e9\uD83D\uDE00\"}".toByteArray(Charsets.UTF_8)) as Map<*, *>
        assertEquals("\u00e9\uD83D\uDE00", m["a"])
    }

    @Test
    fun rejectsWhatLenientReadersAccept() {
        bad("{'a':1}")
        bad("{a:1}")
        bad("""{"a":1,}""")
        bad("[1,]")
        bad("[1 2]")
        bad("""{"a":1} x""", "after")
        bad("""{"a":1}{"b":2}""", "after")
        bad("// c\n{}")
        bad("{} /* c */")
        bad("[01]")
        bad("[+1]")
        bad("[.5]")
        bad("[1.]")
        bad("[NaN]")
        bad("[Infinity]")
        bad("[1e999]", "range")
        bad("[99999999999999999999]", "range")
        bad("\uFEFF{}")
        bad("")
        bad("   ")
        bad("tru")
        bad("[truex]")
        bad("\"abc")
        bad("\"a\tb\"", "control")
        bad("\"\\x\"", "escape")
        bad("\"\\ud800\"", "surrogate")
        bad("\"\\udc00\"", "surrogate")
        bad("\"\\ud800\\u0041\"", "surrogate")
        bad("\"\\u12\"")
        bad("""{"a":1,"a":2}""", "duplicate")
    }

    @Test
    fun enforcesLimits() {
        bad("[".repeat(9) + "]".repeat(9), "nested")
        StrictJson.parse("[".repeat(8) + "]".repeat(8))
        bad("[" + "1,".repeat(10_001) + "1]", "entries")
        bad("\"" + "a".repeat(70_000) + "\"", "longer")
        bad("1".repeat(26), "25 characters")
        try {
            StrictJson.parse("[1,2,3,4,5,6]".toByteArray(), JsonLimits(maxBytes = 10))
            fail("too large")
        } catch (e: StrictJsonException) {
            assertTrue(e.message!!.contains("bytes"))
        }
    }

    @Test
    fun rejectsBadUtf8() {
        val bytes = "{\"a\":\"".toByteArray() + byteArrayOf(0xC3.toByte(), 0x28) + "\"}".toByteArray()
        try {
            StrictJson.parse(bytes)
            fail("bad UTF-8")
        } catch (e: StrictJsonException) {
            assertTrue(e.message!!.contains("UTF-8"))
        }
    }
}
