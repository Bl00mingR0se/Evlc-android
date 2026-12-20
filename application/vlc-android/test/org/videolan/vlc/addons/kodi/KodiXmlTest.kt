package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KodiXmlTest {
    private fun ok(text: String): org.w3c.dom.Element {
        val result = KodiXml.parse(text.toByteArray(Charsets.UTF_8), 1_000_000)
        assertTrue("should be read, was $result", result is KodiXmlResult.Ok)
        return (result as KodiXmlResult.Ok).root
    }

    private fun problem(bytes: ByteArray, max: Int = 1_000_000): KodiXmlProblem {
        val result = KodiXml.parse(bytes, max)
        assertTrue("should be refused", result is KodiXmlResult.Bad)
        return (result as KodiXmlResult.Bad).problem
    }

    private fun problem(text: String, max: Int = 1_000_000) = problem(text.toByteArray(Charsets.UTF_8), max)

    private fun nested(levels: Int, open: String = "<a>", close: String = "</a>"): String =
        "<?xml version=\"1.0\"?>\n" + open.repeat(levels) + close.repeat(levels)

    @Test
    fun aSimpleFileIsRead() {
        val root = ok("<?xml version=\"1.0\" encoding=\"UTF-8\"?><top a=\"1\"><x>text</x><x/><y/></top>")
        assertEquals("top", root.tagName)
        assertEquals(2, KodiXml.children(root, "x").size)
        assertEquals("text", KodiXml.child(root, "x")?.textContent)
        assertEquals(3, KodiXml.elements(root).size)
        assertEquals(null, KodiXml.child(root, "nothing"))
    }

    @Test
    fun emptyTooBigAndNotUtf8FilesAreRefused() {
        assertEquals(KodiXmlProblem.EMPTY, problem(ByteArray(0)))
        assertEquals(KodiXmlProblem.TOO_BIG, problem("<a>" + "x".repeat(100) + "</a>", max = 50))
        assertEquals(KodiXmlProblem.NOT_UTF8, problem("<a/>".toByteArray(Charsets.UTF_16LE)))
    }

    @Test
    fun aFileMayBeExactlyAsBigAsTheLimit() {
        val text = "<a>" + "x".repeat(97) + "</a>"
        assertEquals(104, text.length)
        assertTrue(KodiXml.parse(text.toByteArray(), 104) is KodiXmlResult.Ok)
        assertEquals(KodiXmlProblem.TOO_BIG, problem(text, max = 103))
    }

    @Test
    fun aDoctypeOrAnEntityIsRefusedInAnyCase() {
        assertEquals(KodiXmlProblem.DOCTYPE, problem("<!DOCTYPE a [<!ENTITY x \"y\">]><a>&x;</a>"))
        assertEquals(KodiXmlProblem.DOCTYPE, problem("<!doctype a><a/>"))
        assertEquals(KodiXmlProblem.DOCTYPE, problem("<a><!EnTiTy x SYSTEM \"file:///etc/passwd\"></a>"))
    }

    @Test
    fun aFileThatIsNotWellFormedIsRefused() {
        assertEquals(KodiXmlProblem.NOT_WELL_FORMED, problem("<a><b></a>"))
        assertEquals(KodiXmlProblem.NOT_WELL_FORMED, problem("not xml at all"))
        assertEquals(KodiXmlProblem.NOT_WELL_FORMED, problem("<a>&undefined;</a>"))
    }

    @Test
    fun elementsMayBeNestedUpToTheLimitButNoDeeper() {
        ok(nested(KodiXml.MAX_DEPTH))
        assertEquals(KodiXmlProblem.TOO_DEEP, problem(nested(KodiXml.MAX_DEPTH + 1)))
    }

    @Test
    fun aVeryDeepFileIsRefusedWithoutTheParserSeeingIt() {
        assertEquals(KodiXmlProblem.TOO_DEEP, problem(nested(40_000)))
    }

    @Test
    fun selfClosingElementsAndSiblingsDoNotAddDepth() {
        val wide = "<root>" + "<a><b/><c/></a>".repeat(5000) + "</root>"
        ok(wide)
        ok("<root>" + "<a/>".repeat(10_000) + "</root>")
    }

    @Test
    fun commentsCdataAndInstructionsAreNotCounted() {
        ok("<root><!-- " + "<a>".repeat(1000) + " --></root>")
        ok("<root><![CDATA[" + "<a>".repeat(1000) + "]]></root>")
        ok("<?xml version=\"1.0\"?><?pi " + "<a>".repeat(1000) + " ?><root/>")
        ok("<root>" + "<!--x-->".repeat(1000) + "</root>")
    }

    @Test
    fun aClosingBracketInsideAQuotedValueDoesNotEndATag() {
        // if "/>" inside the quotes were taken as the end of a self-closing tag, every level would be missed
        assertEquals(KodiXmlProblem.TOO_DEEP, problem(nested(KodiXml.MAX_DEPTH + 1, "<a t=\"/>\">", "</a>")))
        assertEquals(KodiXmlProblem.TOO_DEEP, problem(nested(KodiXml.MAX_DEPTH + 1, "<a t='/>'>", "</a>")))
        ok(nested(KodiXml.MAX_DEPTH, "<a t=\"/>\">", "</a>"))
        ok("<root a='\"' b=\"'\"><c d=\"x>y\"/></root>")
    }

    @Test
    fun theManifestParserSaysSoWhenTheNestingIsTooDeep() {
        val result = KodiManifestParser.parse(nested(KodiXml.MAX_DEPTH + 1).toByteArray())
        assertTrue(result is KodiManifestResult.Invalid)
        assertTrue((result as KodiManifestResult.Invalid).reason.contains("nested too deeply"))
    }
}
