package org.videolan.vlc.addons

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** How a text of an add-on screen looks */
enum class UiTextStyle { TITLE, SUBTITLE, BODY, CAPTION }

/** The height of a gap between two elements */
enum class UiSpacerSize { SMALL, MEDIUM, LARGE }

/** One entry of a list: tapping it sends its [id] to the add-on */
class UiListItem(val id: String, val title: String, val subtitle: String)

/**
 * One element of a screen that an add-on draws with evlc.ui.render. An add-on never gets a view of the phone: it only sends a
 * description made of these few elements, and the app draws them with its own widgets (so a script cannot show a web page,
 * cover other screens or run anything in the interface).
 */
sealed class UiNode {
    /** Elements below each other */
    class Column(val children: List<UiNode>) : UiNode()

    /** Elements next to each other, sharing the width equally */
    class Row(val children: List<UiNode>) : UiNode()

    class Text(val text: String, val style: UiTextStyle) : UiNode()

    class Button(val id: String, val text: String) : UiNode()

    class Input(val id: String, val hint: String, val value: String, val multiline: Boolean) : UiNode()

    class Switch(val id: String, val text: String, val checked: Boolean) : UiNode()

    class ItemList(val items: List<UiListItem>) : UiNode()

    object Divider : UiNode()

    class Spacer(val size: UiSpacerSize) : UiNode()

    /** [value] from 0 to 1, or null for a bar that only shows that something is going on */
    class Progress(val value: Float?) : UiNode()
}

sealed class UiResult {
    class Ok(val root: UiNode, val elements: Int) : UiResult()
    class Invalid(val reason: String) : UiResult()
}

private class UiInvalid(message: String) : Exception(message)

/**
 * Checks the screen description that an add-on sends (a JSON text) and turns it into [UiNode]s. Nothing in a description is
 * trusted: the text is limited in size, in how deep it is nested and in the number of elements, every id must be plain and
 * unique, and a description with anything that is not understood is refused as a whole (the old screen stays).
 *
 * The form of a description: {"type": "column", "children": [ ... ]} with these types
 *  - column, row: "children" (a list of elements)
 *  - text: "text", "style" (title, subtitle, body or caption; body when left out)
 *  - button: "id", "text"
 *  - input: "id", "hint", "value" (the text it starts with), "multiline" (true or false)
 *  - switch: "id", "text", "checked"
 *  - list: "items", each {"id", "title", "subtitle"}
 *  - divider
 *  - spacer: "size" (small, medium or large)
 *  - progress: "value" (0 to 1; left out: a bar that only moves)
 */
object AddonUiTree {
    const val MAX_JSON_CHARS = 256 * 1024
    const val MAX_DEPTH = 8
    const val MAX_ELEMENTS = 600
    const val MAX_LIST_ITEMS = 300
    const val MAX_TEXT = 2000
    const val MAX_LABEL = 200

    /** The most levels of brackets that the text may have: the parser of JSON would run out of stack on a very deep one */
    const val MAX_NESTING = 48

    private val ID = Regex("^[A-Za-z0-9_.:-]{1,64}$")

    fun isValidId(id: String) = ID.matches(id)

    /** How deep the brackets of [json] go; the contents of strings are skipped */
    fun nesting(json: String): Int {
        var depth = 0
        var max = 0
        var inString = false
        var escaped = false
        for (c in json) {
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else if (c == '"') {
                inString = true
            } else if (c == '{' || c == '[') {
                depth++
                if (depth > max) max = depth
            } else if ((c == '}' || c == ']') && depth > 0) {
                depth--
            }
        }
        return max
    }

    /** Text for the screen: control characters other than a new line and a tab become spaces, and the text is cut to [max] characters */
    fun clean(text: String, max: Int): String {
        var cut = if (text.length > max) text.substring(0, max) else text
        if (cut.isNotEmpty() && Character.isHighSurrogate(cut[cut.length - 1])) cut = cut.substring(0, cut.length - 1)
        var dirty = false
        for (c in cut) {
            if (isControl(c)) {
                dirty = true
                break
            }
        }
        if (!dirty) return cut
        val out = StringBuilder(cut.length)
        for (c in cut) out.append(if (isControl(c)) ' ' else c)
        return out.toString()
    }

    private fun isControl(c: Char) = (c.code < 32 && c != '\n' && c != '\t') || c.code == 127

    fun parse(json: String): UiResult {
        if (json.length > MAX_JSON_CHARS) return UiResult.Invalid("the screen is bigger than ${MAX_JSON_CHARS / 1024} KB")
        if (nesting(json) > MAX_NESTING) return UiResult.Invalid("the screen is nested too deeply")
        val root = try {
            JSONObject(json)
        } catch (e: JSONException) {
            return UiResult.Invalid("the screen is not valid JSON")
        }
        val reader = Reader()
        return try {
            val node = reader.node(root, 1)
            UiResult.Ok(node, reader.elements)
        } catch (e: UiInvalid) {
            UiResult.Invalid(e.message ?: "the screen is not valid")
        }
    }

    private class Reader {
        var elements = 0
        private val ids = HashSet<String>()

        private fun count() {
            elements++
            if (elements > MAX_ELEMENTS) throw UiInvalid("the screen has more than $MAX_ELEMENTS elements")
        }

        private fun str(obj: JSONObject, key: String): String? {
            if (!obj.has(key) || obj.isNull(key)) return null
            return obj.get(key) as? String ?: throw UiInvalid("\"$key\" must be text")
        }

        private fun bool(obj: JSONObject, key: String, default: Boolean): Boolean {
            if (!obj.has(key) || obj.isNull(key)) return default
            return obj.get(key) as? Boolean ?: throw UiInvalid("\"$key\" must be true or false")
        }

        private fun number(obj: JSONObject, key: String): Double? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val value = obj.get(key)
            if (value is Number) {
                val d = value.toDouble()
                if (d.isNaN() || d.isInfinite()) throw UiInvalid("\"$key\" must be a number")
                return d
            }
            throw UiInvalid("\"$key\" must be a number")
        }

        private fun idOf(obj: JSONObject, what: String): String {
            val id = str(obj, "id") ?: throw UiInvalid("a $what has no id")
            if (!ID.matches(id)) throw UiInvalid("the id \"${clean(id, 20)}\" is not allowed (letters, digits and . _ : - only, 64 characters at most)")
            if (!ids.add(id)) throw UiInvalid("the id \"$id\" is used twice")
            return id
        }

        private fun children(obj: JSONObject, depth: Int): List<UiNode> {
            if (!obj.has("children") || obj.isNull("children")) return emptyList()
            val array = obj.get("children") as? JSONArray ?: throw UiInvalid("\"children\" must be a list")
            val out = ArrayList<UiNode>()
            for (i in 0 until array.length()) {
                val child = array.opt(i) as? JSONObject ?: throw UiInvalid("an entry of \"children\" is not an element")
                out.add(node(child, depth + 1))
            }
            return out
        }

        private fun textStyle(name: String?): UiTextStyle = when (name) {
            null, "body" -> UiTextStyle.BODY
            "title" -> UiTextStyle.TITLE
            "subtitle" -> UiTextStyle.SUBTITLE
            "caption" -> UiTextStyle.CAPTION
            else -> throw UiInvalid("the text style must be title, subtitle, body or caption")
        }

        private fun spacerSize(name: String?): UiSpacerSize = when (name) {
            null, "medium" -> UiSpacerSize.MEDIUM
            "small" -> UiSpacerSize.SMALL
            "large" -> UiSpacerSize.LARGE
            else -> throw UiInvalid("the spacer size must be small, medium or large")
        }

        private fun items(obj: JSONObject): List<UiListItem> {
            if (!obj.has("items") || obj.isNull("items")) return emptyList()
            val array = obj.get("items") as? JSONArray ?: throw UiInvalid("\"items\" must be a list")
            if (array.length() > MAX_LIST_ITEMS) throw UiInvalid("a list has more than $MAX_LIST_ITEMS items")
            val out = ArrayList<UiListItem>()
            for (i in 0 until array.length()) {
                val item = array.opt(i) as? JSONObject ?: throw UiInvalid("an entry of \"items\" is not an object")
                count()
                val id = idOf(item, "list item")
                val title = str(item, "title") ?: throw UiInvalid("the list item $id has no title")
                out.add(UiListItem(id, clean(title, MAX_LABEL), clean(str(item, "subtitle") ?: "", MAX_TEXT)))
            }
            return out
        }

        fun node(obj: JSONObject, depth: Int): UiNode {
            if (depth > MAX_DEPTH) throw UiInvalid("the screen is nested deeper than $MAX_DEPTH levels")
            count()
            val type = str(obj, "type") ?: throw UiInvalid("an element has no type")
            return when (type) {
                "column" -> UiNode.Column(children(obj, depth))
                "row" -> UiNode.Row(children(obj, depth))
                "text" -> UiNode.Text(clean(str(obj, "text") ?: "", MAX_TEXT), textStyle(str(obj, "style")))
                "button" -> {
                    val id = idOf(obj, "button")
                    UiNode.Button(id, clean(str(obj, "text") ?: throw UiInvalid("the button $id has no text"), MAX_LABEL))
                }
                "input" -> {
                    val id = idOf(obj, "input")
                    UiNode.Input(id, clean(str(obj, "hint") ?: "", MAX_LABEL), clean(str(obj, "value") ?: "", MAX_TEXT), bool(obj, "multiline", false))
                }
                "switch" -> {
                    val id = idOf(obj, "switch")
                    UiNode.Switch(id, clean(str(obj, "text") ?: throw UiInvalid("the switch $id has no text"), MAX_LABEL), bool(obj, "checked", false))
                }
                "list" -> UiNode.ItemList(items(obj))
                "divider" -> UiNode.Divider
                "spacer" -> UiNode.Spacer(spacerSize(str(obj, "size")))
                "progress" -> {
                    val value = number(obj, "value")
                    UiNode.Progress(if (value == null) null else value.coerceIn(0.0, 1.0).toFloat())
                }
                else -> throw UiInvalid("unknown element type \"${clean(type, 24)}\"")
            }
        }
    }
}
