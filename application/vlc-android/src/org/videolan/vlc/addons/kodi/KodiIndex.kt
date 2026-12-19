package org.videolan.vlc.addons.kodi

import java.io.File
import java.io.IOException

/**
 * Where a Kodi add-on came from. It is only a label that is kept with the add-on (and shown as "Kodi · Local" or
 * "Kodi · GitHub"); what an add-on may do does not depend on it.
 */
sealed class KodiOrigin {
    /** A file of the phone; [fileName] is its name as the picker showed it */
    class Local(val fileName: String? = null) : KodiOrigin()

    /** A repository of GitHub, with the branch or tag that was taken and the file name of the release asset when there was one */
    class GitHub(val owner: String, val repo: String, val ref: String? = null, val asset: String? = null) : KodiOrigin()

    /** "local" or "github:<owner>/<repo>", as it is written in the list */
    fun encode(): String = when (this) {
        is Local -> LOCAL
        is GitHub -> "github:$owner/$repo"
    }

    companion object {
        const val LOCAL = "local"
        private val OWNER = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})$")
        private val REPO = Regex("^[A-Za-z0-9._-]{1,100}$")

        fun isValidOwner(owner: String) = OWNER.matches(owner)

        fun isValidRepo(repo: String) = REPO.matches(repo) && repo != "." && repo != ".."

        /** True when [encoded] is "local" or a well formed "github:<owner>/<repo>" */
        fun isValidEncoded(encoded: String): Boolean {
            if (encoded == LOCAL) return true
            if (!encoded.startsWith("github:")) return false
            val parts = encoded.removePrefix("github:").split('/')
            return parts.size == 2 && isValidOwner(parts[0]) && isValidRepo(parts[1])
        }
    }
}

/** One installed Kodi add-on in the list that E-VLC keeps (index.json) */
data class KodiRecord(
    val id: String,
    val name: String,
    val version: String,
    val provider: String,
    val summary: String,
    /** [KodiOrigin.encode] */
    val origin: String,
    /** The branch or tag of a GitHub import */
    val ref: String?,
    /** The file name of the archive or of the release asset */
    val asset: String?,
    /** SHA-256 of the archive that it was installed from, in lower case hex */
    val sha256: String?,
    val installedAt: Long,
    val enabled: Boolean,
    /** What the add-on needs, as its addon.xml says (the ones marked optional are kept too: see [KodiDependencies] for what counts) */
    val requires: List<KodiDependency>,
    val isPlugin: Boolean,
    /** The add-on has a background service of Kodi's kind. E-VLC never starts it. */
    val hasService: Boolean,
    /** What the files of the add-on take on the phone, and how many there are (0 when it was not counted: found without a list) */
    val sizeBytes: Long = 0L,
    val files: Int = 0
) {
    val isGitHub: Boolean get() = origin.startsWith("github:")

    /** The ids that must be there for the add-on to work: not the optional ones, and not those that the app itself provides */
    val neededIds: List<String> get() = requires.filter { !it.optional && !KodiHost.provides(it.id) }.map { it.id }
}

/**
 * The list of installed Kodi add-ons, in one file (index.json in the folder of the Kodi area). The folders of the add-ons are
 * what counts: a record without its folder is ignored, and a folder without a record is still listed (see
 * [KodiAddonHandler.list]), so a lost or damaged list never loses an add-on.
 */
class KodiIndexStore(private val file: File) {
    class Loaded(val records: List<KodiRecord>, val damaged: Boolean)

    fun load(): Loaded {
        if (!file.isFile) return Loaded(emptyList(), false)
        return try {
            if (file.length() > MAX_FILE_BYTES) return Loaded(emptyList(), true)
            val root = KodiJson.parse(file.readText(Charsets.UTF_8)) as? Map<*, *> ?: return Loaded(emptyList(), true)
            val list = root["addons"] as? List<*> ?: return Loaded(emptyList(), true)
            val seen = HashSet<String>()
            val records = ArrayList<KodiRecord>()
            for (item in list) {
                val record = fromMap(item as? Map<*, *> ?: continue) ?: continue
                if (seen.add(record.id)) records.add(record)
            }
            Loaded(records, false)
        } catch (e: KodiJson.JsonException) {
            Loaded(emptyList(), true)
        } catch (e: IOException) {
            Loaded(emptyList(), true)
        }
    }

    /** Writes the list to a temporary file and moves it into place, so a failure leaves the old list as it was */
    fun save(records: List<KodiRecord>): Boolean {
        val items = records.map { toMap(it) }
        val text = KodiJson.render(mapOf("format" to FORMAT, "addons" to items))
        return try {
            val folder = file.parentFile
            if (folder != null && !folder.isDirectory && !folder.mkdirs()) return false
            val tmp = File(folder, file.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (file.exists() && !file.delete()) {
                tmp.delete()
                return false
            }
            if (!tmp.renameTo(file)) {
                tmp.delete()
                false
            } else {
                true
            }
        } catch (e: IOException) {
            false
        }
    }

    private fun toMap(r: KodiRecord): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        map["id"] = r.id
        map["name"] = r.name
        map["version"] = r.version
        map["provider"] = r.provider
        map["summary"] = r.summary
        map["origin"] = r.origin
        map["ref"] = r.ref
        map["asset"] = r.asset
        map["sha256"] = r.sha256
        map["installedAt"] = r.installedAt
        map["enabled"] = r.enabled
        map["requires"] = r.requires.map { d ->
            val item = LinkedHashMap<String, Any?>()
            item["id"] = d.id
            if (d.version != null) item["version"] = d.version
            if (d.optional) item["optional"] = true
            item
        }
        map["plugin"] = r.isPlugin
        map["service"] = r.hasService
        map["size"] = r.sizeBytes
        map["files"] = r.files
        return map
    }

    private fun fromMap(m: Map<*, *>): KodiRecord? {
        val id = m["id"] as? String ?: return null
        val version = m["version"] as? String ?: return null
        if (!KodiRules.isValidId(id) || !KodiRules.isValidVersion(version)) return null
        val origin = (m["origin"] as? String)?.takeIf { KodiOrigin.isValidEncoded(it) } ?: KodiOrigin.LOCAL
        // An entry is an object (id, version, optional), or only an id as the first version of the list wrote it
        val requires = (m["requires"] as? List<*>)?.mapNotNull { entry ->
            when (entry) {
                is String -> KodiDependency(entry, null, false)
                is Map<*, *> -> {
                    val dependencyId = entry["id"] as? String
                    if (dependencyId == null) null
                    else KodiDependency(
                        dependencyId,
                        (entry["version"] as? String)?.takeIf { KodiRules.isValidVersion(it) },
                        entry["optional"] as? Boolean ?: false
                    )
                }
                else -> null
            }
        }?.filter { KodiRules.isValidId(it.id) } ?: emptyList()
        return KodiRecord(
            id = id,
            name = (m["name"] as? String)?.takeIf { it.isNotBlank() } ?: id,
            version = version,
            provider = m["provider"] as? String ?: "",
            summary = m["summary"] as? String ?: "",
            origin = origin,
            ref = m["ref"] as? String,
            asset = m["asset"] as? String,
            sha256 = (m["sha256"] as? String)?.takeIf { it.matches(Regex("[0-9a-f]{64}")) },
            installedAt = (m["installedAt"] as? Number)?.toLong() ?: 0L,
            enabled = m["enabled"] as? Boolean ?: true,
            requires = requires,
            isPlugin = m["plugin"] as? Boolean ?: false,
            hasService = m["service"] as? Boolean ?: false,
            sizeBytes = ((m["size"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L),
            files = ((m["files"] as? Number)?.toInt() ?: 0).coerceAtLeast(0)
        )
    }

    companion object {
        const val FORMAT = 1L
        const val MAX_FILE_BYTES = 2L * 1024 * 1024
    }
}
