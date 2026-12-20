package org.videolan.vlc.addons.kodi

import java.io.File
import java.io.IOException

/**
 * EVLC: add-on engine (branch py-spike). What the engine needs to run one call of a plugin add-on, made from the files that EVLC keeps:
 * the add-on, the add-ons it needs (modules), their settings and their texts. The engine gets plain facts and no path: it keeps its own
 * copy of the files and knows where it put them. Nothing here runs an add-on, and nothing here knows Android.
 */
object KodiEngineRequest {
    /** The most add-ons one call takes along (the add-on and what it needs); more than that is a sign of something wrong */
    const val MAX_ADDONS = 32

    /** The request goes to the engine as one message and a Binder message carries about 1 MB (2 bytes a character): stay well below that */
    const val MAX_REQUEST_CHARS = 400_000

    const val MAX_SETTINGS = 5_000
    const val MAX_STRINGS = 20_000
    private const val MAX_KEY_CHARS = 200

    /**
     * Which add-ons go to the engine for [mainId]: itself first, then what it needs, and what that needs, each once; only those that are
     * imported and turned on. [missing] and [turnedOff] hold what the add-on needs (not the optional ones) and is not there: it must not
     * be run then. [tooMany] is true when the chain is longer than [MAX_ADDONS].
     */
    class Plan(val ids: List<String>, val missing: List<String>, val turnedOff: List<String>, val tooMany: Boolean) {
        val ready: Boolean get() = ids.isNotEmpty() && missing.isEmpty() && turnedOff.isEmpty() && !tooMany

        /** What is wrong, in plain words ("not imported: script.module.b; turned off: script.module.c"); empty when the add-on is ready */
        fun problems(): String {
            val parts = ArrayList<String>()
            if (missing.isNotEmpty()) parts.add("not imported: " + missing.joinToString())
            if (turnedOff.isNotEmpty()) parts.add("turned off: " + turnedOff.joinToString())
            if (tooMany) parts.add("needs more than $MAX_ADDONS add-ons")
            return parts.joinToString("; ")
        }
    }

    fun plan(records: List<KodiRecord>, mainId: String): Plan {
        val byId = HashMap<String, KodiRecord>()
        for (record in records) byId[record.id] = record
        val ids = LinkedHashSet<String>()
        val queue = ArrayList<String>()
        queue.add(mainId)
        var next = 0
        while (next < queue.size && ids.size < MAX_ADDONS) {
            val record = byId[queue[next++]] ?: continue
            if (!record.enabled || !ids.add(record.id)) continue
            for (need in record.requires) {
                if (!KodiHost.provides(need.id)) queue.add(need.id)
            }
        }
        val tooMany = queue.drop(next).any { it !in ids && byId[it]?.enabled == true }
        val missing = LinkedHashSet<String>()
        val turnedOff = LinkedHashSet<String>()
        fun check(id: String) {
            val record = byId[id]
            if (record == null) missing.add(id) else if (!record.enabled) turnedOff.add(id)
        }
        check(mainId)
        for (id in ids) {
            for (need in byId.getValue(id).requires) {
                if (!need.optional && !KodiHost.provides(need.id)) check(need.id)
            }
        }
        return Plan(ids.toList(), missing.toList(), turnedOff.toList(), tooMany)
    }

    /**
     * What identifies the files of an add-on as EVLC has them: it changes with every install of the add-on. The engine keeps it next to
     * its copy, and EVLC sends the files again only when the engine holds another one.
     */
    fun stampOf(record: KodiRecord): String = record.version + "|" + record.installedAt + "|" + record.sizeBytes + "|" + (record.sha256 ?: "")

    /** One add-on as the engine sees it. [entry] is the file to start (a plugin), [library] the folder of a module ("" = the add-on itself). */
    class Part(
        val id: String,
        val name: String,
        val version: String,
        val entry: String?,
        val library: String?,
        val settings: Map<String, String>,
        val strings: Map<Int, String>,
        val info: Map<String, String>
    )

    /** Reads the files of one add-on: its addon.xml, the settings (the defaults of the file and what the person chose) and the texts in [language]. */
    fun part(addonDir: File, dataDir: File, record: KodiRecord, language: String?): Part {
        val manifest = readManifest(addonDir)
        val stored = KodiSettingsStore(File(dataDir, KodiSettingsStore.FILE_NAME)).load().values
        val settings = LinkedHashMap<String, String>()
        val schema = (KodiSettingsParser.load(addonDir) as? KodiSettingsResult.Ok)?.schema
        if (schema != null) {
            val values = KodiSettingValues(schema, stored)
            for (key in schema.settings.keys) {
                if (settings.size >= MAX_SETTINGS) break
                settings[key] = values.get(key)
            }
            for ((key, value) in values.stored()) {
                if (settings.size < MAX_SETTINGS || settings.containsKey(key)) settings[key] = value
            }
        } else {
            for ((key, value) in stored) {
                if (settings.size >= MAX_SETTINGS) break
                settings[key] = value
            }
        }
        val strings = LinkedHashMap<Int, String>()
        for ((id, text) in KodiStrings.load(addonDir, language).all()) {
            if (strings.size >= MAX_STRINGS) break
            strings[id] = text
        }
        val info = LinkedHashMap<String, String>()
        info["author"] = manifest?.provider ?: record.provider
        info["summary"] = manifest?.summary ?: record.summary
        return Part(record.id, manifest?.name ?: record.name, manifest?.version ?: record.version, manifest?.pluginLibrary, manifest?.moduleLibrary, settings, strings, info)
    }

    private fun readManifest(addonDir: File): KodiManifest? {
        val file = File(addonDir, "addon.xml")
        return try {
            if (!file.isFile || file.length() > KodiRules.MAX_ADDON_XML_BYTES) null
            else (KodiManifestParser.parse(file.readBytes()) as? KodiManifestResult.Ok)?.manifest
        } catch (e: IOException) {
            null
        }
    }

    /**
     * The request as the engine reads it (JSON text); [parts] starts with the add-on to run. Null when it would be too big for one message.
     * An add-on that is no plugin has no "entry"; one that is no module has no "library" (an empty "library" is the add-on's own folder).
     */
    fun json(url: String, handle: Int, resume: Boolean, mainId: String, parts: List<Part>): String? {
        val addons = LinkedHashMap<String, Any?>()
        for (part in parts) {
            val strings = LinkedHashMap<String, Any?>()
            for ((id, text) in part.strings) strings[id.toString()] = text
            val addon = LinkedHashMap<String, Any?>()
            addon["name"] = part.name
            addon["version"] = part.version
            if (part.entry != null) addon["entry"] = part.entry
            if (part.library != null) addon["library"] = part.library
            addon["settings"] = part.settings
            addon["strings"] = strings
            addon["info"] = part.info
            addons[part.id] = addon
        }
        val request = LinkedHashMap<String, Any?>()
        request["url"] = url
        request["handle"] = handle
        request["resume"] = resume
        request["addon"] = mainId
        request["addons"] = addons
        val text = KodiJson.render(request)
        return if (text.length > MAX_REQUEST_CHARS) null else text
    }

    /**
     * The add-on keeps a setting (setSetting): it goes into the settings file of the add-on, where the settings screen and the next run
     * find it. False when the key or the value is not something the file can hold, or the file could not be written.
     */
    fun saveSetting(dataDir: File, key: String, value: String): Boolean {
        if (key.isEmpty() || key.length > MAX_KEY_CHARS || !KodiSettingValues.isXmlText(key)) return false
        if (value.length > KodiSettingValues.MAX_VALUE || !KodiSettingValues.isXmlText(value)) return false
        val store = KodiSettingsStore(File(dataDir, KodiSettingsStore.FILE_NAME))
        val values = LinkedHashMap(store.load().values)
        if (values.size >= KodiSettingValues.MAX_STORED && !values.containsKey(key)) return false
        values[key] = value
        return store.save(values)
    }
}
