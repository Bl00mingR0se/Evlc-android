package org.videolan.vlc.addons.kodi

import org.w3c.dom.Element
import java.io.File
import java.io.IOException
import java.util.Locale

/** What kind of value a setting of an add-on holds */
enum class KodiSettingType { BOOLEAN, INTEGER, NUMBER, STRING, PATH, ACTION, LIST, OTHER }

/** How Kodi shows a setting: a switch, a choice, a text box, a button, a list to tick, a slider */
enum class KodiControlType { TOGGLE, SPINNER, EDIT, BUTTON, LIST, SLIDER, OTHER }

enum class KodiSort { NONE, ASCENDING, DESCENDING }

/**
 * The text of a label in settings.xml: the number of a string of the add-on ("30098", see [KodiStringTable]) or the text itself.
 */
class KodiLabel(val raw: String) {
    /** The id of the string when the label is one (digits only, as Kodi does it) */
    val stringId: Int? = if (raw.length in 1..9 && raw.all { it in '0'..'9' }) raw.toInt() else null

    /** The text for a screen. [fallback] is used when the add-on has no string with that id. */
    fun text(strings: KodiStringTable, fallback: String = ""): String {
        val id = stringId
        return if (id != null) strings.plain(id) ?: fallback else KodiMarkup.plain(raw)
    }
}

/** One of the choices of a setting: its value, and the label that is shown for it (the value itself when there is no label) */
class KodiOption(val value: String, val label: KodiLabel?) {
    fun text(strings: KodiStringTable): String = label?.text(strings, value) ?: value
}

class KodiConstraints(
    val minimum: Double?,
    val step: Double?,
    val maximum: Double?,
    val options: List<KodiOption>,
    /** The choices come from a program of the add-on (they are not in the file), so they cannot be listed without running it */
    val dynamicOptions: Boolean,
    val sort: KodiSort,
    val allowEmpty: Boolean,
    /** What separates the items of a list in its stored value */
    val delimiter: String,
    val writable: Boolean
) {
    companion object {
        const val DEFAULT_DELIMITER = "|"
        val NONE = KodiConstraints(null, null, null, emptyList(), false, KodiSort.NONE, false, DEFAULT_DELIMITER, true)
    }
}

class KodiSettingControl(
    val type: KodiControlType,
    /** The type as the file wrote it ("spinner"), in lower case */
    val typeName: String,
    val format: String,
    val heading: KodiLabel?,
    /** The text of an entry field is shown as dots (a password) */
    val masked: Boolean,
    /** The current value of a list is not shown next to its name */
    val hideValue: Boolean,
    val multiSelect: Boolean,
    val popup: Boolean,
    val close: Boolean
)

/** What a rule looks at: a comparison between a setting and a value */
enum class KodiOperator { IS, LESS_THAN, GREATER_THAN, CONTAINS }

/** The condition of a rule */
sealed class KodiExpr {
    /** "[setting] [operator] [value]", or the opposite when [negated] (the operator was written "!is") */
    class Test(val setting: String, val operator: KodiOperator, val negated: Boolean, val value: String) : KodiExpr()

    /** All of them must hold */
    class All(val items: List<KodiExpr>) : KodiExpr()

    /** At least one of them must hold */
    class Any(val items: List<KodiExpr>) : KodiExpr()

    /** A condition that cannot be judged without Kodi itself (a property of the player, say). It counts as met: nothing is hidden by mistake. */
    object Unknown : KodiExpr()
}

enum class KodiRuleType { VISIBLE, ENABLE }

/** "This setting is shown (or can be changed) only when [expr] holds". All the rules of one type of a setting must hold. */
class KodiRule(val type: KodiRuleType, val expr: KodiExpr)

class KodiSetting(
    val id: String,
    val type: KodiSettingType,
    /** The type as the file wrote it ("list[string]"), in lower case */
    val typeName: String,
    val label: KodiLabel?,
    val help: KodiLabel?,
    /** The setting that this one belongs to: it can be changed only while that one can be */
    val parent: String?,
    /** 0 (beginner) to 4 (internal, never shown) */
    val level: Int,
    /** The value when nothing was chosen, as text; null when the file gives none */
    val default: String?,
    val constraints: KodiConstraints,
    /** null: the add-on keeps this value for itself and the screen does not show it */
    val control: KodiSettingControl?,
    val rules: List<KodiRule>,
    /** What an action runs (a Kodi command): it is shown, never run */
    val action: String?,
    val enabled: Boolean,
    val visible: Boolean
) {
    /** The value of a setting that was never changed: the default of the file, else the empty value of its type */
    val defaultValue: String
        get() = default ?: when (type) {
            KodiSettingType.BOOLEAN -> "false"
            KodiSettingType.INTEGER, KodiSettingType.NUMBER -> "0"
            else -> ""
        }
}

class KodiGroup(val id: String, val label: KodiLabel?, val settings: List<KodiSetting>)

class KodiCategory(val id: String, val label: KodiLabel?, val help: KodiLabel?, val groups: List<KodiGroup>)

/**
 * What the settings.xml of an add-on says: its categories, groups and settings with their rules. Nothing in it is run. [skipped] counts
 * what was left out because it was not usable (no id, a copy of another id, over the limits).
 */
class KodiSettingsSchema(val categories: List<KodiCategory>, val settings: Map<String, KodiSetting>, val skipped: Int) {
    operator fun get(id: String): KodiSetting? = settings[id]
}

sealed class KodiSettingsResult {
    class Ok(val schema: KodiSettingsSchema) : KodiSettingsResult()

    /** The add-on has no settings.xml */
    object None : KodiSettingsResult()

    /** The file is in the old format of Kodi 17 and before, which E-VLC does not read yet */
    object Legacy : KodiSettingsResult()

    class Invalid(val reason: String) : KodiSettingsResult()
}

/**
 * Reads resources/settings.xml of an add-on, in the format that Kodi has used since version 18 (<settings version="1"> with sections,
 * categories, groups and settings). The reader is tolerant: an element it does not know is ignored, a setting it cannot use is left
 * out and counted, and a rule that it cannot judge counts as met. It is bounded: see the limits below.
 */
object KodiSettingsParser {
    const val SETTINGS_PATH = "resources/settings.xml"
    const val MAX_BYTES = 2 * 1024 * 1024
    const val MAX_SETTINGS = 5000
    const val MAX_CATEGORIES = 100
    const val MAX_GROUPS = 1000
    const val MAX_OPTIONS = 2000
    const val MAX_RULES = 32
    const val MAX_ID = 128
    const val MAX_TEXT = 4096
    private const val MAX_EXPR_DEPTH = 16
    const val MAX_EXPR_ITEMS = 64

    fun load(addonDir: File): KodiSettingsResult {
        val file = File(addonDir, SETTINGS_PATH)
        return try {
            if (!file.isFile) KodiSettingsResult.None
            else if (file.length() > MAX_BYTES) KodiSettingsResult.Invalid("settings.xml is bigger than ${MAX_BYTES / 1024} KB")
            else parse(file.readBytes())
        } catch (e: IOException) {
            KodiSettingsResult.Invalid("settings.xml could not be read")
        }
    }

    private class State {
        val settings = LinkedHashMap<String, KodiSetting>()
        var groups = 0
        var skipped = 0
    }

    fun parse(bytes: ByteArray): KodiSettingsResult {
        val root = when (val read = KodiXml.parse(bytes, MAX_BYTES)) {
            is KodiXmlResult.Ok -> read.root
            is KodiXmlResult.Bad -> return KodiSettingsResult.Invalid(
                when (read.problem) {
                    KodiXmlProblem.EMPTY -> "settings.xml is empty"
                    KodiXmlProblem.TOO_BIG -> "settings.xml is bigger than ${MAX_BYTES / 1024} KB"
                    KodiXmlProblem.NOT_UTF8 -> "settings.xml is not in UTF-8"
                    KodiXmlProblem.DOCTYPE -> "settings.xml has a DOCTYPE or ENTITY declaration, which is not allowed"
                    KodiXmlProblem.TOO_DEEP -> "settings.xml has elements nested too deeply"
                    KodiXmlProblem.NOT_WELL_FORMED -> "settings.xml is not well-formed XML"
                    KodiXmlProblem.UNREADABLE -> "settings.xml could not be read"
                    KodiXmlProblem.NO_PARSER -> "the XML parser of the phone could not be set up"
                }
            )
        }
        if (root.tagName != "settings") return KodiSettingsResult.Invalid("the top element of settings.xml is not <settings>")
        val version = root.getAttribute("version").trim()
        if (version.isEmpty() || version == "0") return KodiSettingsResult.Legacy

        val state = State()
        val categories = ArrayList<KodiCategory>()
        for (section in KodiXml.children(root, "section")) {
            for (element in KodiXml.children(section, "category")) {
                if (categories.size >= MAX_CATEGORIES) {
                    state.skipped++
                    continue
                }
                categories.add(readCategory(element, state))
            }
        }
        return KodiSettingsResult.Ok(KodiSettingsSchema(categories, state.settings, state.skipped))
    }

    private fun readCategory(element: Element, state: State): KodiCategory {
        val groups = ArrayList<KodiGroup>()
        // a setting that is not inside a group goes to a group of its own at the start
        val loose = ArrayList<KodiSetting>()
        for (child in KodiXml.elements(element)) {
            when (child.tagName) {
                "group" -> {
                    if (state.groups >= MAX_GROUPS) {
                        state.skipped++
                        continue
                    }
                    state.groups++
                    val settings = ArrayList<KodiSetting>()
                    for (setting in KodiXml.children(child, "setting")) readSetting(setting, state)?.let { settings.add(it) }
                    groups.add(KodiGroup(id(child), label(child.getAttribute("label")), settings))
                }
                "setting" -> readSetting(child, state)?.let { loose.add(it) }
            }
        }
        if (loose.isNotEmpty()) groups.add(0, KodiGroup("", null, loose))
        return KodiCategory(id(element), label(element.getAttribute("label")), label(element.getAttribute("help")), groups)
    }

    private fun id(element: Element): String = element.getAttribute("id").trim().take(MAX_ID)

    private fun label(text: String?): KodiLabel? {
        val trimmed = text?.trim()
        return if (trimmed.isNullOrEmpty()) null else KodiLabel(trimmed.take(MAX_TEXT))
    }

    private fun typeOf(name: String): KodiSettingType = when {
        name == "boolean" || name == "bool" -> KodiSettingType.BOOLEAN
        name == "integer" -> KodiSettingType.INTEGER
        name == "number" -> KodiSettingType.NUMBER
        name == "string" -> KodiSettingType.STRING
        name == "path" -> KodiSettingType.PATH
        name == "action" -> KodiSettingType.ACTION
        name.startsWith("list[") -> KodiSettingType.LIST
        else -> KodiSettingType.OTHER
    }

    private fun isUsableId(id: String): Boolean =
        id.isNotEmpty() && id.length <= MAX_ID && id.all { it.code >= 32 && it.code != 127 && !it.isWhitespace() }

    private fun text(element: Element?): String = element?.textContent ?: ""

    private fun flag(element: Element?, whenMissing: Boolean): Boolean {
        if (element == null) return whenMissing
        return when (element.textContent.trim().lowercase(Locale.ROOT)) {
            "true" -> true
            "false" -> false
            else -> whenMissing
        }
    }

    private fun number(element: Element?): Double? {
        val value = element?.textContent?.trim()?.toDoubleOrNull() ?: return null
        return if (value.isNaN() || value.isInfinite()) null else value
    }

    private fun readSetting(element: Element, state: State): KodiSetting? {
        val id = element.getAttribute("id").trim()
        val typeName = element.getAttribute("type").trim().lowercase(Locale.ROOT)
        if (!isUsableId(id) || typeName.isEmpty() || typeName.length > 40 || state.settings.containsKey(id) || state.settings.size >= MAX_SETTINGS) {
            state.skipped++
            return null
        }
        val type = typeOf(typeName)
        val levelText = text(KodiXml.child(element, "level")).trim().toIntOrNull()
        val level = if (levelText == null || levelText < 0) 0 else minOf(levelText, 4)
        val defaultElement = KodiXml.child(element, "default")
        // for a text the default is kept as it is (an empty <default /> means "empty"); for a number or a switch an empty one means "none"
        val keepsText = type == KodiSettingType.STRING || type == KodiSettingType.LIST || type == KodiSettingType.PATH || type == KodiSettingType.OTHER
        val default = if (defaultElement == null) null
        else if (keepsText) text(defaultElement).take(MAX_TEXT)
        else text(defaultElement).trim().take(MAX_TEXT).ifEmpty { null }
        val control = KodiXml.child(element, "control")?.let { readControl(it) }
        val rules = readRules(KodiXml.child(element, "dependencies"))
        val action = text(KodiXml.child(element, "data")).trim().take(MAX_TEXT).ifEmpty { null }
        val parent = element.getAttribute("parent").trim().takeIf { isUsableId(it) }
        val setting = KodiSetting(
            id = id,
            type = type,
            typeName = typeName,
            label = label(element.getAttribute("label")),
            help = label(element.getAttribute("help")),
            parent = parent,
            level = level,
            default = default,
            constraints = readConstraints(KodiXml.child(element, "constraints")),
            control = control,
            rules = rules,
            action = action,
            enabled = flag(KodiXml.child(element, "enable"), true),
            visible = flag(KodiXml.child(element, "visible"), true)
        )
        state.settings[id] = setting
        return setting
    }

    private fun readConstraints(element: Element?): KodiConstraints {
        if (element == null) return KodiConstraints.NONE
        val options = ArrayList<KodiOption>()
        var dynamic = false
        var sort = KodiSort.NONE
        val optionsElement = KodiXml.child(element, "options")
        if (optionsElement != null) {
            for (option in KodiXml.children(optionsElement, "option")) {
                if (options.size >= MAX_OPTIONS) break
                options.add(KodiOption(option.textContent.trim().take(MAX_TEXT), label(option.getAttribute("label"))))
            }
            // choices that are not listed in the file come from a program of the add-on
            if (options.isEmpty() && (optionsElement.textContent.isNotBlank() || optionsElement.hasAttribute("filter"))) dynamic = true
            sort = when (optionsElement.getAttribute("sort").trim().lowercase(Locale.ROOT)) {
                "ascending" -> KodiSort.ASCENDING
                "descending" -> KodiSort.DESCENDING
                else -> KodiSort.NONE
            }
        }
        val delimiter = text(KodiXml.child(element, "delimiter")).take(4).ifEmpty { KodiConstraints.DEFAULT_DELIMITER }
        return KodiConstraints(
            minimum = number(KodiXml.child(element, "minimum")),
            step = number(KodiXml.child(element, "step")),
            maximum = number(KodiXml.child(element, "maximum")),
            options = options,
            dynamicOptions = dynamic,
            sort = sort,
            allowEmpty = flag(KodiXml.child(element, "allowempty"), false),
            delimiter = delimiter,
            writable = flag(KodiXml.child(element, "writable"), true)
        )
    }

    private fun readControl(element: Element): KodiSettingControl {
        val typeName = element.getAttribute("type").trim().lowercase(Locale.ROOT)
        val type = when (typeName) {
            "toggle" -> KodiControlType.TOGGLE
            "spinner" -> KodiControlType.SPINNER
            "edit" -> KodiControlType.EDIT
            "button" -> KodiControlType.BUTTON
            "list" -> KodiControlType.LIST
            "slider" -> KodiControlType.SLIDER
            else -> KodiControlType.OTHER
        }
        return KodiSettingControl(
            type = type,
            typeName = typeName.take(40),
            format = element.getAttribute("format").trim().lowercase(Locale.ROOT).take(40),
            heading = label(text(KodiXml.child(element, "heading"))),
            masked = flag(KodiXml.child(element, "hidden"), false),
            hideValue = flag(KodiXml.child(element, "hidevalue"), false),
            multiSelect = flag(KodiXml.child(element, "multiselect"), false),
            popup = flag(KodiXml.child(element, "popup"), false),
            close = flag(KodiXml.child(element, "close"), false)
        )
    }

    private fun readRules(element: Element?): List<KodiRule> {
        if (element == null) return emptyList()
        val rules = ArrayList<KodiRule>()
        for (dependency in KodiXml.children(element, "dependency")) {
            if (rules.size >= MAX_RULES) break
            val type = when (dependency.getAttribute("type").trim().lowercase(Locale.ROOT)) {
                "visible" -> KodiRuleType.VISIBLE
                "enable" -> KodiRuleType.ENABLE
                else -> continue
            }
            val children = KodiXml.elements(dependency)
            val expr: KodiExpr = if (dependency.hasAttribute("setting") && children.isEmpty()) {
                // the short form: <dependency type="visible" setting="x">true</dependency>
                test(dependency.getAttribute("setting"), dependency.getAttribute("operator"), dependency.textContent)
            } else {
                val items = children.take(MAX_EXPR_ITEMS).mapNotNull { expression(it, 1) }
                when (items.size) {
                    0 -> KodiExpr.Unknown
                    1 -> items[0]
                    else -> KodiExpr.All(items)
                }
            }
            rules.add(KodiRule(type, expr))
        }
        return rules
    }

    private fun expression(element: Element, depth: Int): KodiExpr? {
        if (depth > MAX_EXPR_DEPTH) return KodiExpr.Unknown
        return when (element.tagName) {
            "condition" -> {
                val on = element.getAttribute("on").trim().lowercase(Locale.ROOT)
                if (on.isNotEmpty() && on != "setting") KodiExpr.Unknown
                else test(element.getAttribute("setting"), element.getAttribute("operator"), element.textContent)
            }
            "and" -> KodiExpr.All(KodiXml.elements(element).take(MAX_EXPR_ITEMS).mapNotNull { expression(it, depth + 1) })
            "or" -> KodiExpr.Any(KodiXml.elements(element).take(MAX_EXPR_ITEMS).mapNotNull { expression(it, depth + 1) })
            else -> null
        }
    }

    private fun test(setting: String, operator: String, value: String): KodiExpr {
        val id = setting.trim()
        if (!isUsableId(id)) return KodiExpr.Unknown
        val raw = operator.trim().lowercase(Locale.ROOT).ifEmpty { "is" }
        val negated = raw.startsWith("!")
        val op = when (raw.removePrefix("!")) {
            "is" -> KodiOperator.IS
            "lessthan" -> KodiOperator.LESS_THAN
            "greaterthan" -> KodiOperator.GREATER_THAN
            "contains" -> KodiOperator.CONTAINS
            else -> return KodiExpr.Unknown
        }
        return KodiExpr.Test(id, op, negated, value.trim().take(MAX_TEXT))
    }
}
