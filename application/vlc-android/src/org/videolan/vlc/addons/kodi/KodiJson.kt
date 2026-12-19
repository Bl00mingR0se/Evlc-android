package org.videolan.vlc.addons.kodi

/**
 * A small JSON reader and writer for the list of Kodi add-ons (index.json): objects, arrays, strings, numbers, true, false and
 * null, with the depth and the size limited. It exists so that the whole Kodi area runs on a plain JVM in its unit tests (the
 * JSON classes of Android are only stubs there). Objects are read as Map<String, Any?>, arrays as List<Any?>, whole numbers as
 * Long, other numbers as Double.
 */
object KodiJson {
    class JsonException(message: String) : Exception(message)

    private const val MAX_DEPTH = 32
    private const val MAX_LENGTH = 4 * 1024 * 1024

    fun render(value: Any?): String {
        val sb = StringBuilder()
        write(sb, value)
        return sb.toString()
    }

    /** Throws [JsonException] when [text] is not one valid JSON value (nothing but white space may follow it) */
    fun parse(text: String): Any? {
        if (text.length > MAX_LENGTH) throw JsonException("the text is too long")
        val reader = Reader(text)
        val value = reader.value(0)
        reader.skipSpace()
        if (!reader.atEnd()) throw JsonException("something follows the value")
        return value
    }

    private fun write(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int, is Long -> sb.append(value.toString())
            is Double -> sb.append(if (value.isNaN() || value.isInfinite()) "null" else value.toString())
            is String -> quote(sb, value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((key, item) in value) {
                    if (!first) sb.append(',')
                    first = false
                    quote(sb, key.toString())
                    sb.append(':')
                    write(sb, item)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    write(sb, item)
                }
                sb.append(']')
            }
            else -> quote(sb, value.toString())
        }
    }

    private fun quote(sb: StringBuilder, text: String) {
        sb.append('"')
        for (ch in text) {
            when {
                ch == '"' -> sb.append("\\\"")
                ch == '\\' -> sb.append("\\\\")
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch < ' ' || ch == '\u2028' || ch == '\u2029' -> sb.append(String.format("\\u%04x", ch.code))
                else -> sb.append(ch)
            }
        }
        sb.append('"')
    }

    private class Reader(private val text: String) {
        private var pos = 0

        fun atEnd() = pos >= text.length

        fun skipSpace() {
            while (pos < text.length && (text[pos] == ' ' || text[pos] == '\n' || text[pos] == '\r' || text[pos] == '\t')) pos++
        }

        fun value(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw JsonException("nested too deep")
            skipSpace()
            if (atEnd()) throw JsonException("the text ends too early")
            return when (val ch = text[pos]) {
                '{' -> obj(depth)
                '[' -> array(depth)
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (ch == '-' || ch in '0'..'9') number() else throw JsonException("unexpected character at $pos")
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            if (!text.startsWith(word, pos)) throw JsonException("unexpected text at $pos")
            pos += word.length
            return result
        }

        private fun obj(depth: Int): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            pos++ // {
            skipSpace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipSpace()
                if (peek() != '"') throw JsonException("a name was expected at $pos")
                val key = string()
                skipSpace()
                if (peek() != ':') throw JsonException("a colon was expected at $pos")
                pos++
                map[key] = value(depth + 1)
                skipSpace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw JsonException("a comma or } was expected at $pos")
                }
            }
        }

        private fun array(depth: Int): List<Any?> {
            val list = ArrayList<Any?>()
            pos++ // [
            skipSpace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(value(depth + 1))
                skipSpace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw JsonException("a comma or ] was expected at $pos")
                }
            }
        }

        private fun peek(): Char = if (pos < text.length) text[pos] else '\u0000'

        private fun string(): String {
            val sb = StringBuilder()
            pos++ // the opening quote
            while (true) {
                if (atEnd()) throw JsonException("a string is not closed")
                val ch = text[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (atEnd()) throw JsonException("a string is not closed")
                        when (val escaped = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) throw JsonException("a \\u escape is cut off")
                                val code = text.substring(pos, pos + 4).toIntOrNull(16) ?: throw JsonException("a \\u escape is not valid")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw JsonException("the escape \\$escaped is not valid")
                        }
                    }
                    ch < ' ' -> throw JsonException("a control character in a string")
                    else -> sb.append(ch)
                }
            }
        }

        private fun number(): Any {
            val start = pos
            if (peek() == '-') pos++
            val digits = pos
            while (pos < text.length && text[pos] in '0'..'9') pos++
            if (pos == digits) throw JsonException("a number was expected at $start")
            var integral = true
            if (peek() == '.') {
                integral = false
                pos++
                val fraction = pos
                while (pos < text.length && text[pos] in '0'..'9') pos++
                if (pos == fraction) throw JsonException("a number is not valid at $start")
            }
            if (peek() == 'e' || peek() == 'E') {
                integral = false
                pos++
                if (peek() == '+' || peek() == '-') pos++
                val exponent = pos
                while (pos < text.length && text[pos] in '0'..'9') pos++
                if (pos == exponent) throw JsonException("a number is not valid at $start")
            }
            val token = text.substring(start, pos)
            if (integral) token.toLongOrNull()?.let { return it }
            return token.toDoubleOrNull() ?: throw JsonException("a number is not valid at $start")
        }
    }
}
