package org.videolan.vlc.addons

import org.json.JSONException
import org.json.JSONObject
import java.util.Locale

/**
 * What an add-on is: a SCRIPT (JavaScript that runs in the sandbox, [QuickJsSandbox], and draws a screen of its own) or a
 * THEME pack (colours for the add-on screens, see [AddonThemeResolver]).
 */
enum class AddonType {
    SCRIPT, THEME;

    companion object {
        fun parse(value: String): AddonType? = when (value.trim().lowercase(Locale.ENGLISH)) {
            "script" -> SCRIPT
            "theme" -> THEME
            else -> null
        }
    }
}

/**
 * The things an add-on can ask for, and the only ones that exist. An add-on gets nothing it did not list in its manifest and
 * that the user did not accept when installing it; a word that is not in [ALL] makes the manifest invalid.
 */
object AddonPermission {
    /** evlc.http.get, and only to the hosts that the manifest lists */
    const val NETWORK = "network"

    /** evlc.player.play: start playing an address */
    const val PLAYER = "player"

    val ALL: Set<String> = setOf(NETWORK, PLAYER)
}

/** The manifest.json of an add-on, already checked by [AddonRules.parseManifest] */
class AddonManifest(
        val id: String,
        val name: String,
        val version: String,
        val description: String,
        val author: String,
        val type: AddonType,
        /** The file that holds the script (SCRIPT) or the colours (THEME) */
        val main: String,
        val permissions: Set<String>,
        /** The hosts that evlc.http.get may talk to, lower case; "*.example.com" stands for every sub domain */
        val hosts: List<String>,
)

sealed class ManifestResult {
    class Ok(val manifest: AddonManifest) : ManifestResult()
    class Invalid(val reason: String) : ManifestResult()
}

/**
 * The rules about what an add-on may be called, which files it may hold and which hosts it may talk to. Everything here is
 * pure (no Android classes), so the rules can be tested away from a phone.
 */
object AddonRules {
    /** The version of the add-on interface (evlc.apiLevel) that this app offers */
    const val API_LEVEL = 1

    const val MAX_HOSTS = 10
    private const val MAX_NAME = 48
    private const val MAX_DESCRIPTION = 400
    private const val MAX_AUTHOR = 64

    private val ID = Regex("^[a-z0-9][a-z0-9._-]{2,63}$")
    private val VERSION = Regex("^[0-9A-Za-z][0-9A-Za-z._+-]{0,23}$")
    private val FILE_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    private val HOST = Regex("^(\\*\\.)?([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,24}$")
    private val CONTROL = Regex("\\p{Cntrl}")

    /** The id of an add-on is also the name of its folder: letters, digits, dot, dash and underscore only */
    fun isValidId(id: String) = ID.matches(id) && !id.contains("..")

    /** A file of an add-on sits at the top of its package and has a plain name (no folders, no ".." and no hidden files) */
    fun isSafeFileName(name: String) = FILE_NAME.matches(name) && !name.contains("..")

    /** Only these kinds of files are accepted in a package: nothing that can be run by the system */
    fun isAllowedExtension(name: String): Boolean {
        val lower = name.lowercase(Locale.ENGLISH)
        return lower.endsWith(".js") || lower.endsWith(".json") || lower.endsWith(".txt") || lower.endsWith(".md")
    }

    /** A host as written in a manifest, in its normal form (lower case, no dot at the end), or null when it is not a host name */
    fun normalizeHost(raw: String): String? {
        val host = raw.trim().lowercase(Locale.ENGLISH).trimEnd('.')
        return if (HOST.matches(host)) host else null
    }

    /** True when [host] is one of the [allowed] hosts ("*.example.com" allows "api.example.com" but not "example.com") */
    fun hostAllowed(host: String, allowed: List<String>): Boolean {
        val h = host.lowercase(Locale.ENGLISH).trimEnd('.')
        if (h.isEmpty()) return false
        for (pattern in allowed) {
            if (pattern.startsWith("*.")) {
                val suffix = pattern.substring(1)
                if (h.length > suffix.length && h.endsWith(suffix)) return true
            } else if (h == pattern) {
                return true
            }
        }
        return false
    }

    /** Text from the manifest without control characters, cut to [max] characters */
    private fun clean(text: String, max: Int) = text.replace(CONTROL, " ").trim().take(max)

    /** The text of [key], or null when it is missing, null, or not text (a number, for example) */
    private fun JSONObject.text(key: String): String? =
            if (!has(key) || isNull(key)) null else get(key) as? String

    fun parseManifest(json: String): ManifestResult {
        val obj = try {
            JSONObject(json)
        } catch (e: JSONException) {
            return ManifestResult.Invalid("manifest.json is not valid JSON")
        }
        val id = obj.text("id")?.trim() ?: return ManifestResult.Invalid("the manifest has no id")
        if (!isValidId(id)) return ManifestResult.Invalid("the id must be 3 to 64 characters: lower case letters, digits, dot, dash or underscore")
        val name = clean(obj.text("name") ?: return ManifestResult.Invalid("the manifest has no name"), MAX_NAME)
        if (name.isEmpty()) return ManifestResult.Invalid("the name is empty")
        val version = obj.text("version")?.trim() ?: return ManifestResult.Invalid("the manifest has no version")
        if (!VERSION.matches(version)) return ManifestResult.Invalid("the version may only hold letters, digits, dot, dash, plus and underscore (24 characters at most)")
        val description = clean(obj.text("description") ?: "", MAX_DESCRIPTION)
        val author = clean(obj.text("author") ?: "", MAX_AUTHOR)

        val typeText = obj.text("type")
        val type = if (typeText == null) AddonType.SCRIPT else (AddonType.parse(typeText) ?: return ManifestResult.Invalid("the type must be script or theme"))

        if (obj.has("api") && !obj.isNull("api")) {
            val api = obj.optInt("api", -1)
            if (api < 1) return ManifestResult.Invalid("the api must be a whole number from 1")
            if (api > API_LEVEL) return ManifestResult.Invalid("this add-on needs a newer version of E-VLC (add-on interface $api)")
        }

        val main = obj.text("main")?.trim() ?: if (type == AddonType.SCRIPT) "main.js" else "theme.json"
        if (!isSafeFileName(main)) return ManifestResult.Invalid("the main file name is not allowed")
        if (type == AddonType.SCRIPT && !main.lowercase(Locale.ENGLISH).endsWith(".js")) return ManifestResult.Invalid("the main file of a script must end with .js")
        if (type == AddonType.THEME && !main.lowercase(Locale.ENGLISH).endsWith(".json")) return ManifestResult.Invalid("the main file of a theme must end with .json")

        val permissions = LinkedHashSet<String>()
        val permissionArray = if (obj.has("permissions") && !obj.isNull("permissions")) obj.optJSONArray("permissions") ?: return ManifestResult.Invalid("permissions must be a list") else null
        if (permissionArray != null) {
            if (permissionArray.length() > AddonPermission.ALL.size) return ManifestResult.Invalid("too many permissions")
            for (i in 0 until permissionArray.length()) {
                val word = (permissionArray.opt(i) as? String)?.trim()?.lowercase(Locale.ENGLISH) ?: return ManifestResult.Invalid("a permission is not text")
                if (word !in AddonPermission.ALL) return ManifestResult.Invalid("unknown permission: ${clean(word, 24)}")
                permissions.add(word)
            }
        }
        if (type == AddonType.THEME && permissions.isNotEmpty()) return ManifestResult.Invalid("a theme pack cannot ask for permissions")

        val hosts = ArrayList<String>()
        val hostArray = if (obj.has("hosts") && !obj.isNull("hosts")) obj.optJSONArray("hosts") ?: return ManifestResult.Invalid("hosts must be a list") else null
        if (hostArray != null) {
            if (hostArray.length() > MAX_HOSTS) return ManifestResult.Invalid("at most $MAX_HOSTS hosts")
            for (i in 0 until hostArray.length()) {
                val raw = hostArray.opt(i) as? String ?: return ManifestResult.Invalid("a host is not text")
                val host = normalizeHost(raw) ?: return ManifestResult.Invalid("not a host name: ${clean(raw, 40)}")
                if (host !in hosts) hosts.add(host)
            }
        }
        if (AddonPermission.NETWORK in permissions && hosts.isEmpty()) return ManifestResult.Invalid("the network permission needs the list of hosts")
        if (AddonPermission.NETWORK !in permissions && hosts.isNotEmpty()) return ManifestResult.Invalid("hosts are listed but the network permission is not")

        return ManifestResult.Ok(AddonManifest(id, name, version, description, author, type, main, permissions, hosts))
    }
}
