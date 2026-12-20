package org.videolan.vlc.addons.kodi

import java.io.File
import java.io.IOException
import java.util.Locale

/** Why a value was not taken for a setting */
enum class KodiSetProblem {
    NOT_A_SETTING, ACTION, NOT_TRUE_OR_FALSE, NOT_A_NUMBER, TOO_SMALL, TOO_BIG, NOT_A_CHOICE, EMPTY, TOO_LONG, BAD_CHARACTERS
}

sealed class KodiSetResult {
    object Ok : KodiSetResult()
    class Refused(val problem: KodiSetProblem) : KodiSetResult()
}

/** A category with only the settings that are on the screen right now */
class KodiShownCategory(val category: KodiCategory, val groups: List<KodiShownGroup>)

class KodiShownGroup(val group: KodiGroup, val settings: List<KodiSetting>)

/**
 * The values of the settings of one add-on, and the rules that say which settings are shown and which can be changed.
 *
 * Only what differs from the default is kept ([stored]), so an add-on that is updated with a new default shows the new default to
 * everybody who never chose a value. The values are texts, as they are for Kodi's own add-ons. A value that was put into the file by
 * something else is kept as it is, even if [set] would not take it now: the screens must show it as it is.
 */
class KodiSettingValues(val schema: KodiSettingsSchema, stored: Map<String, String> = emptyMap()) {
    companion object {
        /** Settings of the level 4 are for the add-on itself; Kodi shows the levels 0 to 3 for an add-on */
        const val MAX_SHOWN_LEVEL = 3
        const val MAX_VALUE = 64 * 1024
        const val MAX_STORED = 5000
        private const val MAX_PARENTS = 8
        private val DECIMAL = Regex("^-?[0-9]{1,15}(\\.[0-9]{1,15})?$")

        /** False for a character that no XML 1.0 file can hold (most control characters, a lone half of a pair of surrogates) */
        fun isXmlText(text: String): Boolean {
            var i = 0
            while (i < text.length) {
                val c = text[i]
                when {
                    c == '\t' || c == '\n' || c == '\r' -> {}
                    c.code < 0x20 -> return false
                    Character.isHighSurrogate(c) -> {
                        if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return false
                        i++
                    }
                    Character.isLowSurrogate(c) -> return false
                    c.code == 0xFFFE || c.code == 0xFFFF -> return false
                }
                i++
            }
            return true
        }
    }

    private val values = LinkedHashMap<String, String>()

    init {
        for ((id, value) in stored) {
            if (values.size >= MAX_STORED) break
            if (id.isEmpty() || id.length > KodiSettingsParser.MAX_ID) continue
            val setting = schema[id]
            // a value that is the default is no choice of the user
            if (setting != null && setting.defaultValue == value) continue
            values[id] = value
        }
    }

    /** What is set: only the settings that differ from their default (and the ones the schema does not know) */
    fun stored(): Map<String, String> = LinkedHashMap(values)

    fun isDefault(id: String): Boolean = !values.containsKey(id)

    /** The value of a setting: what was chosen, else the default of the file, else the empty value of its type */
    fun get(id: String): String = values[id] ?: schema[id]?.defaultValue ?: ""

    fun reset(id: String) {
        values.remove(id)
    }

    fun resetAll() {
        values.clear()
    }

    /**
     * Takes a value for a setting if it fits: a switch is "true" or "false", a number is a number in the range of the setting, a choice
     * is one of the choices, a text is not empty unless the setting allows that, a list holds only choices. The value is stored in a
     * normal form (a number without leading zeros).
     */
    fun set(id: String, value: String): KodiSetResult {
        val setting = schema[id] ?: return refused(KodiSetProblem.NOT_A_SETTING)
        if (setting.type == KodiSettingType.ACTION) return refused(KodiSetProblem.ACTION)
        if (value.length > MAX_VALUE) return refused(KodiSetProblem.TOO_LONG)
        if (!isXmlText(value)) return refused(KodiSetProblem.BAD_CHARACTERS)
        val c = setting.constraints
        val clean: String = when (setting.type) {
            KodiSettingType.BOOLEAN -> when (value.trim().lowercase(Locale.ROOT)) {
                "true" -> "true"
                "false" -> "false"
                else -> return refused(KodiSetProblem.NOT_TRUE_OR_FALSE)
            }
            KodiSettingType.INTEGER -> {
                val number = value.trim().toLongOrNull() ?: return refused(KodiSetProblem.NOT_A_NUMBER)
                checkRange(c, number.toDouble())?.let { return refused(it) }
                if (c.options.isNotEmpty() && c.options.none { it.value.trim().toLongOrNull() == number }) return refused(KodiSetProblem.NOT_A_CHOICE)
                number.toString()
            }
            KodiSettingType.NUMBER -> {
                val text = value.trim()
                if (!DECIMAL.matches(text)) return refused(KodiSetProblem.NOT_A_NUMBER)
                checkRange(c, text.toDouble())?.let { return refused(it) }
                text
            }
            KodiSettingType.LIST -> {
                val items = if (value.isEmpty()) emptyList() else value.split(c.delimiter)
                if (items.isEmpty() && !c.allowEmpty) return refused(KodiSetProblem.EMPTY)
                if (c.options.isNotEmpty() && items.any { item -> c.options.none { it.value == item } }) return refused(KodiSetProblem.NOT_A_CHOICE)
                value
            }
            else -> {
                if (value.isEmpty() && !c.allowEmpty && setting.type != KodiSettingType.OTHER) return refused(KodiSetProblem.EMPTY)
                if (c.options.isNotEmpty() && setting.type == KodiSettingType.STRING && c.options.none { it.value == value }) {
                    return refused(KodiSetProblem.NOT_A_CHOICE)
                }
                value
            }
        }
        if (clean == setting.defaultValue) values.remove(id) else values[id] = clean
        return KodiSetResult.Ok
    }

    private fun refused(problem: KodiSetProblem): KodiSetResult = KodiSetResult.Refused(problem)

    private fun checkRange(c: KodiConstraints, number: Double): KodiSetProblem? {
        val min = c.minimum
        val max = c.maximum
        if (min != null && number < min) return KodiSetProblem.TOO_SMALL
        if (max != null && number > max) return KodiSetProblem.TOO_BIG
        return null
    }

    // ---- which settings are shown, which can be changed ---------------------------------------------------------------------

    /** On the screen now: it has a control, it is not for the add-on only (level 4), and its rules to be visible hold */
    fun isShown(setting: KodiSetting): Boolean = setting.control != null && setting.level <= MAX_SHOWN_LEVEL && isVisible(setting)

    fun isVisible(setting: KodiSetting): Boolean = setting.visible && setting.rules.all { it.type != KodiRuleType.VISIBLE || holds(it.expr) }

    /** It can be changed: it is not turned off by the file, its rules to be enabled hold, and the setting that it belongs to can be changed too */
    fun isEnabled(setting: KodiSetting): Boolean = isEnabled(setting, 0)

    private fun isEnabled(setting: KodiSetting, depth: Int): Boolean {
        if (!setting.enabled) return false
        if (!setting.rules.all { it.type != KodiRuleType.ENABLE || holds(it.expr) }) return false
        val parent = setting.parent?.let { schema[it] }
        return parent == null || depth >= MAX_PARENTS || isEnabled(parent, depth + 1)
    }

    /** The categories and groups with the settings that are shown; one that has no setting left is left out */
    fun shown(): List<KodiShownCategory> = schema.categories.mapNotNull { category ->
        val groups = category.groups.mapNotNull { group ->
            val settings = group.settings.filter { isShown(it) }
            if (settings.isEmpty()) null else KodiShownGroup(group, settings)
        }
        if (groups.isEmpty()) null else KodiShownCategory(category, groups)
    }

    fun holds(expr: KodiExpr): Boolean = when (expr) {
        is KodiExpr.Test -> test(expr)
        is KodiExpr.All -> expr.items.all { holds(it) }
        is KodiExpr.Any -> expr.items.isEmpty() || expr.items.any { holds(it) }
        KodiExpr.Unknown -> true
    }

    private fun test(t: KodiExpr.Test): Boolean {
        val setting = schema[t.setting]
        val type = setting?.type ?: KodiSettingType.STRING
        val current = get(t.setting)
        val result = when (t.operator) {
            KodiOperator.IS -> isEqual(type, current, t.value)
            KodiOperator.LESS_THAN -> compare(type, current, t.value)?.let { it < 0 } ?: false
            KodiOperator.GREATER_THAN -> compare(type, current, t.value)?.let { it > 0 } ?: false
            KodiOperator.CONTAINS -> contains(setting, current, t.value)
        }
        return if (t.negated) !result else result
    }

    private fun isEqual(type: KodiSettingType, current: String, wanted: String): Boolean {
        if (type == KodiSettingType.BOOLEAN) {
            val a = bool(current)
            val b = bool(wanted)
            if (a != null && b != null) return a == b
        }
        if (type == KodiSettingType.INTEGER || type == KodiSettingType.NUMBER) {
            val a = current.trim().toDoubleOrNull()
            val b = wanted.trim().toDoubleOrNull()
            if (a != null && b != null) return a == b
        }
        return current == wanted
    }

    private fun compare(type: KodiSettingType, current: String, wanted: String): Int? {
        if (type == KodiSettingType.INTEGER || type == KodiSettingType.NUMBER) {
            val a = current.trim().toDoubleOrNull() ?: return null
            val b = wanted.trim().toDoubleOrNull() ?: return null
            return a.compareTo(b)
        }
        if (type == KodiSettingType.BOOLEAN || type == KodiSettingType.ACTION) return null
        return current.compareTo(wanted)
    }

    private fun contains(setting: KodiSetting?, current: String, wanted: String): Boolean {
        if (setting != null && setting.type == KodiSettingType.LIST) {
            return current.isNotEmpty() && current.split(setting.constraints.delimiter).contains(wanted)
        }
        return current.contains(wanted)
    }

    private fun bool(text: String): Boolean? = when (text.trim().lowercase(Locale.ROOT)) {
        "true" -> true
        "false" -> false
        else -> null
    }
}

/**
 * The file that keeps the values of one add-on (data/<id>/settings.xml), in the format of Kodi 18 and later:
 * <settings version="2"><setting id="x">value</setting></settings>. A value marked default="true" is no choice and is read as not set; the
 * old form <setting id="x" value="value"/> is read too. Writing replaces the file in one step, so a failure leaves the old file as it was.
 */
class KodiSettingsStore(private val file: File) {
    class Loaded(val values: Map<String, String>, val damaged: Boolean)

    companion object {
        const val MAX_FILE_BYTES = 2 * 1024 * 1024

        /** The name of the file in the data folder of an add-on; a damaged one is kept as this name with ".bad" behind it */
        const val FILE_NAME = "settings.xml"
        const val DAMAGED_SUFFIX = ".bad"
    }

    @Volatile
    private var damagedWhenLoaded = false

    @Synchronized
    fun load(): Loaded {
        damagedWhenLoaded = false
        if (!file.isFile) return Loaded(emptyMap(), false)
        val bytes = try {
            if (file.length() > MAX_FILE_BYTES) return damaged()
            file.readBytes()
        } catch (e: IOException) {
            return damaged()
        }
        val root = when (val read = KodiXml.parse(bytes, MAX_FILE_BYTES)) {
            is KodiXmlResult.Ok -> read.root
            is KodiXmlResult.Bad -> return damaged()
        }
        if (root.tagName != "settings") return damaged()
        val values = LinkedHashMap<String, String>()
        for (element in KodiXml.children(root, "setting")) {
            if (values.size >= KodiSettingValues.MAX_STORED) break
            val id = element.getAttribute("id").trim()
            if (id.isEmpty() || id.length > KodiSettingsParser.MAX_ID) continue
            if (element.getAttribute("default").trim().equals("true", ignoreCase = true)) continue
            values[id] = if (element.hasAttribute("value")) element.getAttribute("value") else element.textContent
        }
        return Loaded(values, false)
    }

    private fun damaged(): Loaded {
        damagedWhenLoaded = true
        return Loaded(emptyMap(), true)
    }

    /** Writes the values; false when the file could not be written. A file that was damaged is kept next to it as settings.xml.bad. */
    @Synchronized
    fun save(values: Map<String, String>): Boolean {
        val text = render(values)
        return try {
            val folder = file.parentFile
            if (folder != null && !folder.isDirectory && !folder.mkdirs()) return false
            if (damagedWhenLoaded && file.isFile) file.copyTo(File(folder, file.name + DAMAGED_SUFFIX), overwrite = true)
            val tmp = File(folder, file.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            // renaming over the old file is one step on the phone; where it is not allowed, the old file is removed first
            if (!tmp.renameTo(file)) {
                if (file.exists() && !file.delete()) {
                    tmp.delete()
                    return false
                }
                if (!tmp.renameTo(file)) {
                    tmp.delete()
                    return false
                }
            }
            damagedWhenLoaded = false
            true
        } catch (e: IOException) {
            false
        }
    }

    internal fun render(values: Map<String, String>): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\"?>\n")
        sb.append("<settings version=\"2\">\n")
        for ((id, value) in values) {
            if (!KodiSettingValues.isXmlText(id) || !KodiSettingValues.isXmlText(value)) continue
            sb.append("    <setting id=\"").append(escape(id, true)).append("\">").append(escape(value, false)).append("</setting>\n")
        }
        sb.append("</settings>\n")
        return sb.toString()
    }

    private fun escape(text: String, attribute: Boolean): String {
        val sb = StringBuilder(text.length + 8)
        for (c in text) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> if (attribute) sb.append("&quot;") else sb.append(c)
                '\r' -> sb.append("&#13;")
                '\t' -> if (attribute) sb.append("&#9;") else sb.append(c)
                '\n' -> if (attribute) sb.append("&#10;") else sb.append(c)
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }
}
