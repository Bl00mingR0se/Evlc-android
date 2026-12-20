package org.videolan.vlc.addons.kodi

import org.w3c.dom.Element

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
    val fanart: String?,
    /**
     * EVLC: add-on engine. A module add-on (extension point xbmc.python.module) names the folder whose Python files other add-ons import:
     * "" is the add-on's own folder, "lib" a folder in it; null when the add-on is no module (or names a folder that is not allowed).
     */
    val moduleLibrary: String? = null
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

    fun parse(bytes: ByteArray): KodiManifestResult {
        val root = when (val read = KodiXml.parse(bytes, KodiRules.MAX_ADDON_XML_BYTES)) {
            is KodiXmlResult.Ok -> read.root
            is KodiXmlResult.Bad -> return KodiManifestResult.Invalid(
                when (read.problem) {
                    KodiXmlProblem.EMPTY -> "addon.xml is empty"
                    KodiXmlProblem.TOO_BIG -> "addon.xml is bigger than ${KodiRules.MAX_ADDON_XML_BYTES / 1024} KB"
                    KodiXmlProblem.NOT_UTF8 -> "addon.xml is not in UTF-8"
                    KodiXmlProblem.DOCTYPE -> "addon.xml has a DOCTYPE or ENTITY declaration, which is not allowed"
                    KodiXmlProblem.TOO_DEEP -> "addon.xml has elements nested too deeply"
                    KodiXmlProblem.NOT_WELL_FORMED -> "addon.xml is not well-formed XML"
                    KodiXmlProblem.UNREADABLE -> "addon.xml could not be read"
                    KodiXmlProblem.NO_PARSER -> "the XML parser of the phone could not be set up"
                }
            )
        }
        if (root.tagName != "addon") return KodiManifestResult.Invalid("the top element of addon.xml is not <addon>")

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
        var moduleLibrary: String? = null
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
                // EVLC: add-on engine: the folder of a module add-on that Python gets on its path ("lib", "lib/", "." or nothing = its own folder)
                "xbmc.python.module", "kodi.python.module" -> {
                    val folder = extension.getAttribute("library").trim().trimEnd('/')
                    moduleLibrary = when {
                        folder.isEmpty() || folder == "." -> ""
                        KodiRules.checkEntryName(folder) == null -> folder
                        else -> null
                    }
                }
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
            KodiManifest(id, name, version, provider, summary, requires, points, pluginLibrary, provides, hasService, icon, fanart, moduleLibrary)
        )
    }

    private fun children(parent: Element, tag: String): List<Element> = KodiXml.children(parent, tag)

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
