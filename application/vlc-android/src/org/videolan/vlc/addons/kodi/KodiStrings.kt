package org.videolan.vlc.addons.kodi

import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * What a language file (.po) of a Kodi add-on holds. Nothing in it is run: it is text that the screens show.
 */
class KodiPoFile(
    /**
     * The text of each string by Kodi's string id (msgctxt "#30000"): the translation, or the English text where there is none. A string
     * that has no text at all is kept as an empty text (add-ons use it for a label that shows nothing).
     */
    val strings: Map<Int, String>,
    /** The add-on's own texts (msgctxt "Addon Summary", "Addon Description", "Addon Disclaimer") */
    val meta: Map<String, String>,
    /** The header lines (Language, Content-Type ...) by name */
    val header: Map<String, String>,
    /** Entries that were not used: another msgctxt, an id that is not a number, a string that is too long */
    val skipped: Int
)

/**
 * Reads the .po files of Kodi add-ons (resources/language/resource.language.<code>/strings.po): a plain text format of entries
 * with msgctxt "#<id>", msgid (the English text) and msgstr (the translation, empty when there is none). The reader is tolerant:
 * a line it does not understand is skipped, a missing quote ends a string, and one broken entry never costs the others. It is
 * bounded: no entry has more than [MAX_STRING] characters and no file more than [MAX_ENTRIES] entries.
 */
object KodiPo {
    const val MAX_ENTRIES = 100_000
    const val MAX_STRING = 20_000
    private val META = setOf("Addon Summary", "Addon Description", "Addon Disclaimer")
    private val ID = Regex("^#([0-9]{1,9})$")

    /** A field of the entry that is being read; [tooLong] is set when the text did not fit */
    private class Field {
        val text = StringBuilder()
        var tooLong = false

        fun add(more: String) {
            if (tooLong) return
            if (text.length + more.length > MAX_STRING) {
                tooLong = true
                return
            }
            text.append(more)
        }
    }

    fun parse(text: String): KodiPoFile {
        val strings = HashMap<Int, String>()
        val meta = HashMap<String, String>()
        var header: Map<String, String> = emptyMap()
        var skipped = 0
        var entries = 0

        var context: Field? = null
        var id: Field? = null
        var str: Field? = null
        // the field that the next line of text in quotes continues
        var target: Field? = null
        // text of msgid_plural and of the later forms of msgstr[n]: read and thrown away
        val unused = Field()

        fun flush() {
            val idField = id
            if (idField != null) {
                entries++
                val ctx = context
                val idText = idField.text.toString()
                val strText = str?.text?.toString() ?: ""
                val value = strText.ifEmpty { idText }
                val tooLong = idField.tooLong || str?.tooLong == true
                when {
                    tooLong -> skipped++
                    ctx == null && idText.isEmpty() -> header = parseHeader(strText)
                    ctx == null -> skipped++
                    else -> {
                        val ctxText = ctx.text.toString()
                        val number = ID.matchEntire(ctxText)
                        when {
                            ctx.tooLong -> skipped++
                            number != null -> strings[number.groupValues[1].toInt()] = value
                            ctxText in META -> if (value.isNotEmpty()) meta[ctxText] = value else skipped++
                            else -> skipped++
                        }
                    }
                }
            } else if (context != null || str != null) {
                skipped++
            }
            context = null
            id = null
            str = null
            target = null
        }

        for (raw in text.lineSequence()) {
            if (entries >= MAX_ENTRIES) break
            val line = raw.trim()
            if (line.isEmpty()) {
                flush()
                continue
            }
            // comments, and entries that the translator marked as obsolete (#~)
            if (line[0] == '#') continue
            if (line[0] == '"') {
                target?.add(unquote(line))
                continue
            }
            val space = line.indexOf(' ')
            val keyword = if (space < 0) line else line.substring(0, space)
            val rest = if (space < 0) "" else line.substring(space + 1).trim()
            when {
                keyword == "msgctxt" -> {
                    if (context != null || id != null || str != null) flush()
                    val field = Field()
                    field.add(unquote(rest))
                    context = field
                    target = field
                }
                keyword == "msgid" -> {
                    if (id != null || str != null) flush()
                    val field = Field()
                    field.add(unquote(rest))
                    id = field
                    target = field
                }
                keyword == "msgid_plural" -> {
                    unused.text.setLength(0)
                    unused.tooLong = false
                    target = unused
                    target?.add(unquote(rest))
                }
                keyword == "msgstr" || keyword == "msgstr[0]" -> {
                    val field = Field()
                    field.add(unquote(rest))
                    str = field
                    target = field
                }
                keyword.startsWith("msgstr[") -> {
                    unused.text.setLength(0)
                    unused.tooLong = false
                    target = unused
                }
                else -> target = null
            }
        }
        flush()
        return KodiPoFile(strings, meta, header, skipped)
    }

    /** The text between the first and the last quote of a line, with the escapes of a .po file resolved */
    private fun unquote(line: String): String {
        val start = line.indexOf('"')
        if (start < 0) return ""
        var end = line.lastIndexOf('"')
        if (end <= start) end = line.length
        val inside = line.substring(start + 1, end)
        if (inside.indexOf('\\') < 0) return inside
        val out = StringBuilder(inside.length)
        var i = 0
        while (i < inside.length) {
            val c = inside[i]
            if (c == '\\' && i + 1 < inside.length) {
                i++
                when (val e = inside[i]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    else -> out.append(e)
                }
            } else {
                out.append(c)
            }
            i++
        }
        return out.toString()
    }

    private fun parseHeader(text: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (line in text.split('\n')) {
            val colon = line.indexOf(':')
            if (colon > 0) result[line.substring(0, colon).trim()] = line.substring(colon + 1).trim()
        }
        return result
    }
}

/** The text of an add-on in one language, by Kodi's string id; what is missing in that language is the English text */
class KodiStringTable internal constructor(
    /** The language that was chosen ("it_it"), null when the add-on has no language file */
    val language: String?,
    private val strings: Map<Int, String>,
    private val meta: Map<String, String>
) {
    val size: Int get() = strings.size

    /** The text as the add-on wrote it (it may hold Kodi's markup: see [KodiMarkup]) */
    fun get(id: Int): String? = strings[id]

    /** The text without Kodi's markup, ready for a screen of E-VLC */
    fun plain(id: Int): String? = strings[id]?.let { KodiMarkup.plain(it) }

    /** EVLC: add-on engine. Every string by its id, as the add-on wrote it: the engine answers getLocalizedString from this table */
    fun all(): Map<Int, String> = strings

    /** The add-on's own text of that kind: "Addon Summary", "Addon Description" or "Addon Disclaimer" */
    fun meta(name: String): String? = meta[name]

    companion object {
        val EMPTY = KodiStringTable(null, emptyMap(), emptyMap())
    }
}

/** Finds and reads the language files of an add-on, and picks the one that fits the phone */
object KodiStrings {
    const val LANGUAGE_DIR = "resources/language"
    const val MAX_FILE_BYTES = 4L * 1024 * 1024
    private const val PREFIX = "resource.language."
    private const val FILE = "strings.po"
    private val CODE = Regex("^[a-z]{2,3}(_[a-z0-9]{2,8})?(@[a-z0-9]{2,12})?$")

    /** The language codes that the add-on has a strings.po for ("en_gb", "it_it"), in order */
    fun codes(addonDir: File): List<String> {
        val dir = File(addonDir, LANGUAGE_DIR)
        val names = dir.list() ?: return emptyList()
        return names.filter { it.startsWith(PREFIX) }
            .map { it.substring(PREFIX.length) }
            .filter { CODE.matches(it) }
            .filter { File(File(dir, PREFIX + it), FILE).isFile }
            .sorted()
    }

    /** The code of Kodi's folder names for a language of the phone: it-IT and it_IT become "it_it", "pt" stays "pt" */
    fun codeOf(locale: Locale): String {
        val language = locale.language.lowercase(Locale.ROOT)
        val country = locale.country.lowercase(Locale.ROOT)
        return if (country.isEmpty()) language else language + "_" + country
    }

    private fun normalize(code: String?): String? {
        if (code == null) return null
        val text = code.trim().lowercase(Locale.ROOT).replace('-', '_').substringBefore('.')
        return text.ifEmpty { null }
    }

    /**
     * The language to read: the one asked for (it_it), else another region of the same language (it), else British English,
     * another English, or the first there is. Null when there are none.
     */
    fun pick(available: List<String>, wanted: String?): String? {
        if (available.isEmpty()) return null
        val want = normalize(wanted)
        if (want != null) {
            available.firstOrNull { it == want }?.let { return it }
            val language = want.substringBefore('_').substringBefore('@')
            val same = available.filter { it.substringBefore('_').substringBefore('@') == language }
            if (same.isNotEmpty()) return same.firstOrNull { it.startsWith(language + "_" + language) } ?: same.first()
        }
        return available.firstOrNull { it == "en_gb" }
            ?: available.firstOrNull { it == "en" || it.startsWith("en_") }
            ?: available.first()
    }

    /** One language file, or null when it is not there, too big, or cannot be read */
    fun read(addonDir: File, code: String): KodiPoFile? {
        if (!CODE.matches(code)) return null
        val file = File(File(File(addonDir, LANGUAGE_DIR), PREFIX + code), FILE)
        return try {
            if (!file.isFile || file.length() > MAX_FILE_BYTES) null
            else KodiPo.parse(String(file.readBytes(), Charsets.UTF_8).removePrefix("\uFEFF"))
        } catch (e: IOException) {
            null
        }
    }

    /**
     * The strings of the add-on for the language [wanted] ("it_it", or null for English). What the chosen language does not have is
     * taken from British English, so a label is never missing because a translation is.
     */
    fun load(addonDir: File, wanted: String?): KodiStringTable {
        val codes = codes(addonDir)
        val chosen = pick(codes, wanted) ?: return KodiStringTable.EMPTY
        val english = pick(codes, "en_gb")
        val strings = HashMap<Int, String>()
        val meta = HashMap<String, String>()
        if (english != null && english != chosen) {
            read(addonDir, english)?.let {
                strings.putAll(it.strings)
                meta.putAll(it.meta)
            }
        }
        read(addonDir, chosen)?.let {
            strings.putAll(it.strings)
            meta.putAll(it.meta)
        }
        return KodiStringTable(chosen, strings, meta)
    }
}

/** Kodi's text markup ([B], [COLOR red], [CR] ...) taken out of a text, so E-VLC's screens show it plainly */
object KodiMarkup {
    private val TAG = Regex("\\[/?(?:B|I|LIGHT|UPPERCASE|LOWERCASE|CAPITALIZE|TABS|COLOR(?: [^\\]\\[]{0,40})?)\\]")

    fun plain(text: String): String = text.replace("[CR]", "\n").replace(TAG, "")
}
