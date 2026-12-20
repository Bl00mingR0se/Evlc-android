package org.videolan.vlc.addons.kodi

import java.math.BigDecimal
import java.math.RoundingMode

/** How the user changes a setting on its screen */
enum class KodiRowKind {
    /** A switch */
    SWITCH,

    /** One choice out of a list */
    CHOICE,

    /** Several choices out of a list */
    MULTI,

    /** A text */
    TEXT,

    /** A number that is typed */
    NUMBER,

    /** A number on a slider */
    SLIDER,

    /** A button that runs something of the add-on. That needs the code of the add-on, so it is shown but cannot be used yet. */
    ACTION
}

/** One choice of a setting: the value that is stored and the text that is shown for it */
class KodiChoice(val value: String, val text: String)

/**
 * The range of a number setting. A slider needs all three numbers and a number of steps that a finger can use; a number that is typed
 * only uses the range to say what is allowed. Whole-number settings only use whole steps.
 */
class KodiRange(minimum: Double?, maximum: Double?, step: Double?, val integer: Boolean) {
    val minimum: BigDecimal? = minimum?.takeIf { it.isFinite() }?.let { BigDecimal.valueOf(it) }
    val maximum: BigDecimal? = maximum?.takeIf { it.isFinite() }?.let { BigDecimal.valueOf(it) }
    private val increment: BigDecimal? = step?.takeIf { it.isFinite() && it > 0.0 }?.let {
        if (integer) BigDecimal.valueOf(Math.max(1L, Math.round(it))) else BigDecimal.valueOf(it)
    }

    /** How many steps lie between the smallest and the largest value; 0 when this is not a slider */
    val steps: Int

    init {
        val lo = this.minimum
        val hi = this.maximum
        val inc = increment
        var count = 0L
        if (lo != null && hi != null && inc != null && hi > lo) {
            val whole = hi.subtract(lo).divide(inc, 0, RoundingMode.FLOOR)
            if (whole <= BigDecimal.valueOf(MAX_STEPS.toLong())) count = whole.toLong()
        }
        steps = count.toInt()
    }

    /** True when the number can be shown on a slider */
    val isSlider: Boolean get() = steps >= 1

    /** The value at [position] (0 is the smallest), as the text that is stored */
    fun valueAt(position: Int): String {
        val lo = minimum ?: return ""
        val inc = increment ?: return lo.toPlainString()
        val at = position.coerceIn(0, steps)
        val scale = if (integer) 0 else Math.max(lo.scale(), inc.scale())
        return lo.add(inc.multiply(BigDecimal.valueOf(at.toLong()))).setScale(scale, RoundingMode.HALF_UP).toPlainString()
    }

    /** The step that is nearest to [value]; 0 when [value] is not a number */
    fun positionOf(value: String): Int {
        val lo = minimum ?: return 0
        val inc = increment ?: return 0
        val number = value.trim().toBigDecimalOrNull() ?: return 0
        val whole = number.subtract(lo).divide(inc, 0, RoundingMode.HALF_UP)
        if (whole.signum() < 0) return 0
        if (whole > BigDecimal.valueOf(steps.toLong())) return steps
        return whole.toInt()
    }

    companion object {
        /** A slider with more steps than this is a number to type instead */
        const val MAX_STEPS = 10000

        fun of(setting: KodiSetting): KodiRange {
            val c = setting.constraints
            return KodiRange(c.minimum, c.maximum, c.step, setting.type == KodiSettingType.INTEGER)
        }
    }
}

/** What one setting looks like on the screen right now */
class KodiRow(
    val id: String,
    val kind: KodiRowKind,
    val title: String,
    /** The help text of the add-on; empty when it has none */
    val help: String,
    /** The value that is stored ("true", "42", "a|b"), also for a value that the screen does not show */
    val value: String,
    /** What is shown as the current value: the text of the chosen option, dots for a password, nothing for a switch or a button */
    val shownValue: String,
    /** False when a rule of the add-on turns it off (or it is a button that cannot run yet) */
    val enabled: Boolean,
    val isDefault: Boolean,
    /** The choices of a [KodiRowKind.CHOICE] or [KodiRowKind.MULTI] row */
    val choices: List<KodiChoice>,
    /** The range of a number row; null for the others */
    val range: KodiRange?,
    /** The text is a password: it is shown as dots */
    val masked: Boolean
)

/** A line of the screen: the title of a group of settings, or one setting */
sealed class KodiScreenItem {
    class Header(val text: String) : KodiScreenItem()

    class Entry(val row: KodiRow) : KodiScreenItem()
}

/** A category of the screen: [index] is its place among all the categories of the add-on (it stays the same when others come and go) */
class KodiScreenCategory(val index: Int, val title: String)

/**
 * What the settings screen of one Kodi add-on shows and does, without any Android in it. It puts together the schema of the add-on
 * (its categories, groups and settings), its texts in the language of the phone, and the values the user chose, and says which rows
 * the screen has right now: a row can appear or turn off when another setting changes, so the screen asks again after each change.
 * A change goes through [KodiSettingValues.set], which refuses a value that the setting would not take.
 */
class KodiSettingsScreen(val values: KodiSettingValues, private val strings: KodiStringTable) {

    companion object {
        /** What a password is shown as */
        const val MASK = "\u2022\u2022\u2022\u2022\u2022\u2022"

        /** A long value is cut to this many characters on the screen */
        const val MAX_SHOWN = 80
    }

    /** The categories that have a setting on the screen right now, in the order of the add-on */
    fun categories(): List<KodiScreenCategory> = values.shown().map { shown ->
        val index = values.schema.categories.indexOf(shown.category)
        val fallback = shown.category.id.ifEmpty { (index + 1).toString() }
        KodiScreenCategory(index, shown.category.label?.text(strings, fallback)?.trim()?.takeIf { it.isNotEmpty() } ?: fallback)
    }

    /** The lines of the category at [index]: the groups with a title, and the settings. Empty when the category has nothing to show. */
    fun items(index: Int): List<KodiScreenItem> {
        val category = values.schema.categories.getOrNull(index) ?: return emptyList()
        val shown = values.shown().firstOrNull { it.category === category } ?: return emptyList()
        val items = ArrayList<KodiScreenItem>()
        for (group in shown.groups) {
            val title = group.group.label?.text(strings, "")?.trim().orEmpty()
            if (title.isNotEmpty()) items.add(KodiScreenItem.Header(title))
            for (setting in group.settings) items.add(KodiScreenItem.Entry(rowOf(setting)))
        }
        return items
    }

    /** How the user changes [setting] */
    fun kindOf(setting: KodiSetting): KodiRowKind {
        if (setting.type == KodiSettingType.ACTION) return KodiRowKind.ACTION
        val control = setting.control ?: return KodiRowKind.TEXT
        val numeric = setting.type == KodiSettingType.INTEGER || setting.type == KodiSettingType.NUMBER
        val hasOptions = setting.constraints.options.isNotEmpty()
        val typed = if (numeric) KodiRowKind.NUMBER else if (setting.type == KodiSettingType.BOOLEAN) KodiRowKind.SWITCH else KodiRowKind.TEXT
        return when (control.type) {
            KodiControlType.TOGGLE -> if (setting.type == KodiSettingType.BOOLEAN) KodiRowKind.SWITCH else typed
            KodiControlType.SPINNER -> if (hasOptions) KodiRowKind.CHOICE else typed
            KodiControlType.LIST -> when {
                !hasOptions -> typed
                control.multiSelect || setting.type == KodiSettingType.LIST -> KodiRowKind.MULTI
                else -> KodiRowKind.CHOICE
            }
            KodiControlType.SLIDER -> if (numeric && KodiRange.of(setting).isSlider) KodiRowKind.SLIDER else typed
            KodiControlType.EDIT, KodiControlType.BUTTON, KodiControlType.OTHER -> typed
        }
    }

    private fun rowOf(setting: KodiSetting): KodiRow {
        val kind = kindOf(setting)
        val value = values.get(setting.id)
        val choices = choicesOf(setting, kind)
        val control = setting.control
        val masked = control?.masked == true
        val range = if (kind == KodiRowKind.NUMBER || kind == KodiRowKind.SLIDER) KodiRange.of(setting) else null
        return KodiRow(
            id = setting.id,
            kind = kind,
            title = setting.label?.text(strings, setting.id)?.takeIf { it.isNotBlank() } ?: setting.id,
            help = setting.help?.text(strings, "")?.trim().orEmpty(),
            value = value,
            shownValue = shownValue(setting, kind, value, choices, masked, control?.hideValue == true),
            enabled = kind != KodiRowKind.ACTION && values.isEnabled(setting),
            isDefault = values.isDefault(setting.id),
            choices = choices,
            range = range,
            masked = masked
        )
    }

    private fun choicesOf(setting: KodiSetting, kind: KodiRowKind): List<KodiChoice> {
        if (kind != KodiRowKind.CHOICE && kind != KodiRowKind.MULTI) return emptyList()
        val choices = setting.constraints.options.map { KodiChoice(it.value, it.text(strings)) }
        return when (setting.constraints.sort) {
            KodiSort.ASCENDING -> choices.sortedBy { it.text.lowercase() }
            KodiSort.DESCENDING -> choices.sortedByDescending { it.text.lowercase() }
            KodiSort.NONE -> choices
        }
    }

    private fun shownValue(setting: KodiSetting, kind: KodiRowKind, value: String, choices: List<KodiChoice>, masked: Boolean, hidden: Boolean): String {
        if (kind == KodiRowKind.ACTION || kind == KodiRowKind.SWITCH || hidden) return ""
        if (masked) return if (value.isEmpty()) "" else MASK
        val text = when (kind) {
            KodiRowKind.CHOICE -> choices.firstOrNull { sameValue(it.value, value) }?.text ?: value
            KodiRowKind.MULTI -> selectedOf(setting.id).joinToString(", ") { item -> choices.firstOrNull { it.value == item }?.text ?: item }
            else -> value
        }
        return if (text.length > MAX_SHOWN) text.substring(0, MAX_SHOWN - 1) + "\u2026" else text
    }

    /** Two values of a choice are the same when they are the same text, or the same number */
    private fun sameValue(a: String, b: String): Boolean {
        if (a == b) return true
        val x = a.trim().toLongOrNull() ?: return false
        return x == b.trim().toLongOrNull()
    }

    // ---- changing ----------------------------------------------------------------------------------------------------------

    /** The items that are ticked in the value of a list setting */
    fun selectedOf(id: String): Set<String> {
        val setting = values.schema[id] ?: return emptySet()
        val value = values.get(id)
        if (value.isEmpty()) return emptySet()
        return value.split(setting.constraints.delimiter).toSet()
    }

    /** The value of a list setting that holds [selected]: the items in the order of the choices of the add-on */
    fun joinSelected(id: String, selected: Set<String>): String {
        val setting = values.schema[id] ?: return ""
        val c = setting.constraints
        val known = c.options.map { it.value }
        val ordered = known.filter { it in selected } + selected.filter { it !in known }.sorted()
        return ordered.joinToString(c.delimiter)
    }

    /** Takes [value] for the setting [id] if the setting would take it (see [KodiSettingValues.set]) */
    fun change(id: String, value: String): KodiSetResult = values.set(id, value)

    fun reset(id: String) = values.reset(id)

    fun resetAll() = values.resetAll()

    /** True when at least one value differs from its default */
    fun hasChanges(): Boolean = values.stored().isNotEmpty()
}
