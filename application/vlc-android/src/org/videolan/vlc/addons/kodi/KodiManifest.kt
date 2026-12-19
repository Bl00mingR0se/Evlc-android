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

/**
 * What a Kodi add-on needs: another add-on (a module, or Kodi's Python itself). [version] is the oldest version that works
 * (the "version" of an import in addon.xml), null when any will do.
 */
data class KodiDependency(val id: String, val version: String?, val optional: Boolean)

/**
 * The part of a Kodi addon.xml that E-VLC reads: who the add-on is, what it needs, and which extension points it has.
 * Nothing is run because of it. An extension point of the kind "xbmc.service" (a program that Kodi starts by itself in the
 * background) is only noted: E-VLC never starts one.
 */
class KodiManifest(
    val id: String,
    val name: String,
    val version: String,
    val provider: String,
    val summary: String,
    val requires: List<KodiDependency>,
    val extensionPoints: List<String>,
    /** The Python file of the extension point xbmc.python.pluginsource (the one that shows lists of videos), null when there is none */
    val pluginLibrary: String?,
    /** What the plugin gives: video, audio, image ... */
    val provides: List<String>,
    val hasService: Boolean,
    val icon: String?,
    val fanart: String?
) {
    val isPlugin: Boolean get() = pluginLibrary != null
}

sealed class KodiManifestResult {
    class Ok(val manifest: KodiManifest) : KodiManifestResult()
    class Invalid(val reason: String) : KodiManifestResult()
}

/**
 * Reads addon.xml strictly: the file is limited in size, it has no DOCTYPE and no ENTITY (so nothing can be expanded or
 * fetched), it must be well formed, and the id and the version must follow the rules of [KodiRules]. The other XML files of an
 * add-on are not read by this class: a broken window file must not stop an install.
 */
object KodiManifestParser {
    private const val MAX_DEPENDENCIES = 64
    private const val MAX_EXTENSIONS = 32
    private const val MAX_TEXT = 200

    private val STRICT = object : ErrorHandler {
        override fun warning(e: SAXParseException) {}
        override fun error(e: SAXParseException) {
            throw e
        }

        override fun fatalError(e: SAXParseException) {
            throw e
        }
    }

    fun parse(bytes: ByteArray): KodiManifestResult {
        if (bytes.isEmpty()) return KodiManifestResult.Invalid("addon.xml is empty")
        if (bytes.size > KodiRules.MAX_ADDON_XML_BYTES) {
            return KodiManifestResult.Invalid("addon.xml is bigger than ${KodiRules.MAX_ADDON_XML_BYTES / 1024} KB")
        }
        // The text of the file is looked at before any parser sees it: a declaration of a document type or of an entity is the
        // start of every attack on an XML parser, and addon.xml never needs one. A file in UTF-16 has zero bytes in it.
        if (bytes.any { it == 0.toByte() }) return KodiManifestResult.Invalid("addon.xml is not in UTF-8")
        val lower = String(bytes, Charsets.ISO_8859_1).lowercase(Locale.ROOT)
        if (lower.contains("<!doctype") || lower.contains("<!entity")) {
            return KodiManifestResult.Invalid("addon.xml has a DOCTYPE or ENTITY declaration, which is not allowed")
        }
        val root = try {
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
            builder.parse(ByteArrayInputStream(bytes)).documentElement
        } catch (e: SAXException) {
            return KodiManifestResult.Invalid("addon.xml is not well-formed XML")
        } catch (e: IOException) {
            return KodiManifestResult.Invalid("addon.xml could not be read")
        } catch (e: ParserConfigurationException) {
            return KodiManifestResult.Invalid("the XML parser of the phone could not be set up")
        }
        if (root == null || root.tagName != "addon") return KodiManifestResult.Invalid("the top element of addon.xml is not <addon>")

        val id = root.getAttribute("id").trim()
        if (!KodiRules.isValidId(id)) return KodiManifestResult.Invalid("the id \"${KodiRules.printable(id, 40)}\" is not valid")
        val version = root.getAttribute("version").trim()
        if (!KodiRules.isValidVersion(version)) {
            return KodiManifestResult.Invalid("the version \"${KodiRules.printable(version, 40)}\" of $id is not valid")
        }
        val name = clean(root.getAttribute("name")).ifEmpty { id }
        val provider = clean(root.getAttribute("provider-name"))

        val requires = ArrayList<KodiDependency>()
        for (requiresElement in children(root, "requires")) {
            for (entry in children(requiresElement, "import")) {
                val dependency = entry.getAttribute("addon").trim()
                // An import that is not an id is left out (Kodi itself would complain); the number is limited
                if (!KodiRules.isValidId(dependency) || requires.size >= MAX_DEPENDENCIES) continue
                val dependencyVersion = entry.getAttribute("version").trim().takeIf { KodiRules.isValidVersion(it) }
                requires.add(KodiDependency(dependency, dependencyVersion, entry.getAttribute("optional").trim().equals("true", ignoreCase = true)))
            }
        }

        val points = ArrayList<String>()
        var pluginLibrary: String? = null
        var provides: List<String> = emptyList()
        var hasService = false
        var summary = ""
        var icon: String? = null
        var fanart: String? = null
        for (extension in children(root, "extension")) {
            val point = extension.getAttribute("point").trim()
            if (point.isEmpty() || point.length > 100) continue
            if (points.size < MAX_EXTENSIONS) points.add(point)
            when (point) {
                "xbmc.python.pluginsource" -> {
                    val library = extension.getAttribute("library").trim()
                    if (library.isEmpty() || KodiRules.checkEntryName(library) != null || library.endsWith("/")) {
                        return KodiManifestResult.Invalid("the main file \"${KodiRules.printable(library, 40)}\" of $id has a name that is not allowed")
                    }
                    pluginLibrary = library
                    provides = children(extension, "provides").flatMap { it.textContent.trim().split(Regex("\\s+")) }
                        .filter { it.matches(Regex("[a-z]{1,20}")) }.distinct().take(8)
                }
                "xbmc.service" -> hasService = true
                "xbmc.addon.metadata", "kodi.addon.metadata" -> {
                    summary = pickSummary(extension)
                    for (assets in children(extension, "assets")) {
                        icon = safeAsset(children(assets, "icon").firstOrNull()?.textContent) ?: icon
                        fanart = safeAsset(children(assets, "fanart").firstOrNull()?.textContent) ?: fanart
                    }
                }
            }
        }
        return KodiManifestResult.Ok(
            KodiManifest(id, name, version, provider, summary, requires, points, pluginLibrary, provides, hasService, icon, fanart)
        )
    }

    private fun setFeature(factory: DocumentBuilderFactory, feature: String, value: Boolean) {
        try {
            factory.setFeature(feature, value)
        } catch (e: Exception) {
            // this parser does not have the setting
        }
    }

    private fun children(parent: Element, tag: String): List<Element> {
        val result = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element && node.tagName == tag) result.add(node)
        }
        return result
    }

    /** The English summary when there is one (en_GB, en_US, en), else the first */
    private fun pickSummary(metadata: Element): String {
        val summaries = children(metadata, "summary")
        for (language in listOf("en_GB", "en_US", "en")) {
            summaries.firstOrNull { it.getAttribute("lang") == language }?.let { return clean(it.textContent) }
        }
        return summaries.firstOrNull()?.let { clean(it.textContent) } ?: ""
    }

    private fun safeAsset(path: String?): String? {
        val trimmed = path?.trim()
        if (trimmed.isNullOrEmpty() || trimmed.endsWith("/") || KodiRules.checkEntryName(trimmed) != null) return null
        return trimmed
    }

    /** Text for the screen: control characters out, white space made single, cut short */
    private fun clean(text: String?): String {
        if (text == null) return ""
        val sb = StringBuilder()
        var space = false
        for (ch in text.trim()) {
            if (ch.isWhitespace() || ch < ' ' || Character.getType(ch) == Character.FORMAT.toInt()) {
                space = sb.isNotEmpty()
                continue
            }
            if (space) sb.append(' ')
            space = false
            sb.append(ch)
            if (sb.length >= MAX_TEXT) break
        }
        return sb.toString()
    }
}
