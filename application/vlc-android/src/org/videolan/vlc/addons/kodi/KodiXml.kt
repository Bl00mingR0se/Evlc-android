package org.videolan.vlc.addons.kodi

import org.w3c.dom.Element
import org.xml.sax.EntityResolver
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.StringReader
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/** Why a file of an add-on could not be taken as XML */
enum class KodiXmlProblem { EMPTY, TOO_BIG, NOT_UTF8, DOCTYPE, TOO_DEEP, NOT_WELL_FORMED, UNREADABLE, NO_PARSER }

sealed class KodiXmlResult {
    class Ok(val root: Element) : KodiXmlResult()
    class Bad(val problem: KodiXmlProblem) : KodiXmlResult()
}

/**
 * The one place where E-VLC reads XML that came with an add-on (addon.xml, settings.xml). The text of the file is looked at before
 * any parser sees it: a declaration of a document type or of an entity is the start of every attack on an XML parser, and the files
 * of an add-on never need one. A file that is empty, too big, nested too deeply (a parser of the phone could run out of room), or in
 * UTF-16 (it has zero bytes in it) is refused as well. Nothing outside the file is ever loaded.
 */
object KodiXml {
    private val STRICT = object : ErrorHandler {
        override fun warning(e: SAXParseException) {}
        override fun error(e: SAXParseException) {
            throw e
        }

        override fun fatalError(e: SAXParseException) {
            throw e
        }
    }

    /** No file of an add-on has elements inside elements this many levels deep */
    const val MAX_DEPTH = 100

    fun parse(bytes: ByteArray, maxBytes: Int): KodiXmlResult {
        if (bytes.isEmpty()) return KodiXmlResult.Bad(KodiXmlProblem.EMPTY)
        if (bytes.size > maxBytes) return KodiXmlResult.Bad(KodiXmlProblem.TOO_BIG)
        if (bytes.any { it == 0.toByte() }) return KodiXmlResult.Bad(KodiXmlProblem.NOT_UTF8)
        val lower = String(bytes, Charsets.ISO_8859_1).lowercase(Locale.ROOT)
        if (lower.contains("<!doctype") || lower.contains("<!entity")) return KodiXmlResult.Bad(KodiXmlProblem.DOCTYPE)
        if (isTooDeep(bytes)) return KodiXmlResult.Bad(KodiXmlProblem.TOO_DEEP)
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = false
            factory.isValidating = false
            factory.isIgnoringComments = true
            factory.isCoalescing = true
            factory.isExpandEntityReferences = false
            // Not every parser knows every setting (the one of Android knows few): what it does not know is not needed,
            // because of the check of the text above
            setFeature(factory, "http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature(factory, XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature(factory, "http://xml.org/sax/features/external-general-entities", false)
            setFeature(factory, "http://xml.org/sax/features/external-parameter-entities", false)
            try {
                factory.isXIncludeAware = false
            } catch (e: Exception) {
                // not supported: nothing to switch off
            }
            val builder = factory.newDocumentBuilder()
            builder.setEntityResolver(EntityResolver { _, _ -> InputSource(StringReader("")) })
            builder.setErrorHandler(STRICT)
            val root = builder.parse(ByteArrayInputStream(bytes)).documentElement
            if (root == null) KodiXmlResult.Bad(KodiXmlProblem.NOT_WELL_FORMED) else KodiXmlResult.Ok(root)
        } catch (e: SAXException) {
            KodiXmlResult.Bad(KodiXmlProblem.NOT_WELL_FORMED)
        } catch (e: IOException) {
            KodiXmlResult.Bad(KodiXmlProblem.UNREADABLE)
        } catch (e: ParserConfigurationException) {
            KodiXmlResult.Bad(KodiXmlProblem.NO_PARSER)
        } catch (e: StackOverflowError) {
            // the check of the depth above should have caught it: this is the second line of defence
            KodiXmlResult.Bad(KodiXmlProblem.TOO_DEEP)
        }
    }

    /**
     * Counts how deep the elements are nested, following the rules of XML for comments, CDATA, processing instructions and the quotes of
     * attributes, so that a well-formed file is counted exactly. A file that is not well formed is refused by the parser anyway.
     */
    private fun isTooDeep(bytes: ByteArray): Boolean {
        val lt = '<'.code.toByte()
        val gt = '>'.code.toByte()
        val slash = '/'.code.toByte()
        val n = bytes.size
        var depth = 0
        var i = 0
        while (i < n) {
            if (bytes[i] != lt) {
                i++
                continue
            }
            when {
                startsWith(bytes, i, "<!--") -> {
                    val end = indexOf(bytes, "-->", i + 4)
                    if (end < 0) return false
                    i = end + 3
                }
                startsWith(bytes, i, "<![CDATA[") -> {
                    val end = indexOf(bytes, "]]>", i + 9)
                    if (end < 0) return false
                    i = end + 3
                }
                startsWith(bytes, i, "<?") -> {
                    val end = indexOf(bytes, "?>", i + 2)
                    if (end < 0) return false
                    i = end + 2
                }
                startsWith(bytes, i, "<!") -> {
                    val end = indexOf(bytes, ">", i + 2)
                    if (end < 0) return false
                    i = end + 1
                }
                i + 1 < n && bytes[i + 1] == slash -> {
                    depth--
                    i += 2
                }
                else -> {
                    var j = i + 1
                    var quote = 0.toByte()
                    while (j < n) {
                        val c = bytes[j]
                        if (quote != 0.toByte()) {
                            if (c == quote) quote = 0
                        } else if (c == '"'.code.toByte() || c == '\''.code.toByte()) {
                            quote = c
                        } else if (c == gt) {
                            break
                        }
                        j++
                    }
                    if (j >= n) return false
                    if (bytes[j - 1] != slash) depth++
                    if (depth > MAX_DEPTH) return true
                    i = j + 1
                }
            }
        }
        return false
    }

    private fun startsWith(bytes: ByteArray, at: Int, text: String): Boolean {
        if (at + text.length > bytes.size) return false
        for (k in text.indices) if (bytes[at + k] != text[k].code.toByte()) return false
        return true
    }

    private fun indexOf(bytes: ByteArray, text: String, from: Int): Int {
        var i = from
        val last = bytes.size - text.length
        while (i <= last) {
            if (startsWith(bytes, i, text)) return i
            i++
        }
        return -1
    }

    private fun setFeature(factory: DocumentBuilderFactory, feature: String, value: Boolean) {
        try {
            factory.setFeature(feature, value)
        } catch (e: Exception) {
            // this parser does not have the setting
        }
    }

    /** The elements directly under [parent] that have this tag, in order */
    fun children(parent: Element, tag: String): List<Element> {
        val result = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element && node.tagName == tag) result.add(node)
        }
        return result
    }

    /** All the elements directly under [parent], in order */
    fun elements(parent: Element): List<Element> {
        val result = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element) result.add(node)
        }
        return result
    }

    fun child(parent: Element, tag: String): Element? {
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element && node.tagName == tag) return node
        }
        return null
    }
}
