package io.github.bl00mingr0se.evlc.engine

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream

data class AddonImport(
    val id: String,
    val minVersion: String,
    val optional: Boolean
)

data class AddonExtension(
    val point: String,
    val library: String?
)

data class ParsedAddonManifest(
    val id: String,
    val name: String,
    val version: String,
    val imports: List<AddonImport>,
    val extensions: List<AddonExtension>
)

sealed class SandboxBootResult {
    data class Granted(
        val addonId: String,
        val orderedReadOnlyLibDirs: List<File>,
        val readWriteDataDir: File,
        val extensions: List<AddonExtension>,
        val grantedVirtualApis: Map<String, String>,
        val missingOptionalDeps: List<String>
    ) : SandboxBootResult()

    data class Denied(
        val addonId: String,
        val reason: String,
        val missingRequiredDeps: List<String> = emptyList()
    ) : SandboxBootResult()
}
class KodiAddonBroker(private val kodiRoot: File) {
    private val addonsDir = File(kodiRoot, "addons").canonicalFile
    private val userdataDir = File(kodiRoot, "userdata").canonicalFile

    private val virtualApis = mapOf(
        "xbmc.python" to "3.0.1",
        "xbmc.gui" to "5.15.0",
        "xbmc.addon" to "1.0.0",
        "xbmc.json" to "13.0.0",
        "xbmc.metadata" to "2.1.0",
        "kodi.inputstream" to "3.2.0"
    )

    private fun isVirtualApi(id: String): Boolean =
        id in virtualApis || id.startsWith("xbmc.")

    private fun resolveJailed(parent: File, relativePath: String): File? {
        if (relativePath.isBlank()) return null
        val parentCanon = parent.canonicalFile
        val candidate = File(parentCanon, relativePath).canonicalFile
        val prefix = parentCanon.path.trimEnd(File.separatorChar) + File.separatorChar
        return if (candidate.path == parentCanon.path || candidate.path.startsWith(prefix)) {
            candidate
        } else null
    }
    fun parseAddonXml(addonDir: File): ParsedAddonManifest {
        val xmlFile = resolveJailed(addonDir, "addon.xml")
            ?: throw SecurityException("addon.xml escaped sandbox: ${addonDir.name}")
        require(xmlFile.isFile) { "Missing addon.xml in ${addonDir.name}" }
        var id = addonDir.name
        var name = addonDir.name
        var version = "0.0.0"
        val imports = mutableListOf<AddonImport>()
        val extensions = mutableListOf<AddonExtension>()
        FileInputStream(xmlFile).use { input ->
            val parser = Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                setInput(input, "UTF-8")
            }
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) when (parser.name) {
                    "addon" -> {
                        id = parser.getAttributeValue(null, "id") ?: id
                        name = parser.getAttributeValue(null, "name") ?: name
                        version = parser.getAttributeValue(null, "version") ?: version
                    }
                    "import" -> parser.getAttributeValue(null, "addon")?.takeIf { it.isNotBlank() }?.let {
                        imports.add(AddonImport(it, parser.getAttributeValue(null, "version") ?: "0.0.0",
                            parser.getAttributeValue(null, "optional").equals("true", true)))
                    }
                    "extension" -> parser.getAttributeValue(null, "point")?.takeIf { it.isNotBlank() }?.let {
                        extensions.add(AddonExtension(it, parser.getAttributeValue(null, "library")))
                    }
                }
                event = parser.next()
            }
        }
        return ParsedAddonManifest(id, name, version, imports, extensions)
    }
    fun prepareSandbox(targetAddonId: String): SandboxBootResult {
        val orderedLibDirs = LinkedHashSet<File>()
        val missingRequired = mutableListOf<String>()
        val missingOptional = mutableListOf<String>()
        val grantedVirtual = mutableMapOf<String, String>()
        val visited = mutableSetOf<String>()
        val visiting = mutableSetOf<String>()
        var rootManifest: ParsedAddonManifest? = null

        fun visit(addonId: String, isRoot: Boolean): Boolean {
            if (addonId in visited) return true
            if (addonId in visiting) return false
            val addonDir = resolveJailed(addonsDir, addonId) ?: return false
            if (!addonDir.isDirectory || !File(addonDir, "addon.xml").isFile) return false
            visiting.add(addonId)
            val manifest = parseAddonXml(addonDir)
            if (isRoot) rootManifest = manifest
            for (imp in manifest.imports) {
                if (isVirtualApi(imp.id)) {
                    virtualApis[imp.id]?.let { grantedVirtual[imp.id] = it }
                    continue
                }
                val depDir = resolveJailed(addonsDir, imp.id)
                if (depDir == null || !File(depDir, "addon.xml").isFile) {
                    if (imp.optional) missingOptional.add(imp.id) else missingRequired.add(imp.id)
                    continue
                }
                if (!visit(imp.id, false)) { visiting.remove(addonId); return false }
            }
            for (ext in manifest.extensions) {
                if (ext.point == "xbmc.python.module" || ext.point == "xbmc.python.library") {
                    val jailed = ext.library?.let { resolveJailed(addonDir, it) }
                    if (jailed != null && jailed.isDirectory) orderedLibDirs.add(jailed)
                }
            }
            visiting.remove(addonId)
            visited.add(addonId)
            return true
        }

        val ok = try { visit(targetAddonId, true) } catch (e: Exception) {
            return SandboxBootResult.Denied(targetAddonId, "Parse/jail error: ${e.message}")
        }
        if (!ok || rootManifest == null) {
            return SandboxBootResult.Denied(targetAddonId, "Missing add-on, traversal, or cycle")
        }
        if (missingRequired.isNotEmpty()) {
            return SandboxBootResult.Denied(targetAddonId, "Missing required deps", missingRequired.distinct())
        }
        val rwDir = resolveJailed(userdataDir, targetAddonId)
            ?: return SandboxBootResult.Denied(targetAddonId, "Invalid userdata path")
        rwDir.mkdirs()
        return SandboxBootResult.Granted(
            rootManifest!!.id, orderedLibDirs.toList(), rwDir,
            rootManifest!!.extensions, grantedVirtual, missingOptional.distinct()
        )
    }
}
