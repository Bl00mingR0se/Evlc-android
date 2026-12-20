
package org.videolan.vlc.addons.engine

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * EVLC: add-on engine, limits for [StrictJson]. Everything is checked while reading, so a hostile input can never make the reader
 * allocate more than a small multiple of its own size.
 */
class JsonLimits(
    val maxBytes: Int = 4 * 1024 * 1024,
    val maxDepth: Int = 8,
    val maxStringChars: Int = 65_536,
    val maxContainerSize: Int = 10_000,
    val maxNodes: Int = 200_000
)

class StrictJsonException(message: String, val position: Int) : Exception("$message (at character $position)")

/**
 * EVLC: add-on engine, a strict JSON reader for what the add-on worker sends back. org.json (built into Android) is lenient on
 * purpose (single quotes, unquoted keys, comments, text after the value); a security boundary must not be. Accepts exactly RFC 8259
 * JSON in valid UTF-8 and nothing else, rejects duplicate keys, lone surrogates and numbers that do not fit, and enforces [JsonLimits].
 * Result: Map (insertion ordered), List, String, Long (integers), Double (finite), Boolean or null.
 */
object StrictJson {
    fun parse(bytes: ByteArray, limits: JsonLimits = JsonLimits()): Any? {
        if (bytes.size > limits.maxBytes) throw StrictJsonException("input is ${bytes.size} bytes, more than the ${limits.maxBytes} allowed", 0)
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            throw StrictJsonException("not valid UTF-8", 0)
        }
        return parse(text, limits)
    }

    fun parse(text: String, limits: JsonLimits = JsonLimits()): Any? {
        val r = Reader(text, limits)
        r.skipWhitespace()
        val v = r.value(1)
        r.skipWhitespace()
        if (r.pos != text.length) throw r.fail("text after the value")
        return v
    }

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun printable(c: Char): String = if (c in ' '..'~') c.toString() else "U+%04X".format(c.code)

    private class Reader(private val s: String, private val limits: JsonLimits) {
        var pos = 0
        private var nodes = 0

        fun fail(message: String) = StrictJsonException(message, pos)

        private fun peek(): Char = if (pos < s.length) s[pos] else '\u0000'

        fun skipWhitespace() {
            while (pos < s.length) {
                val c = s[pos]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++ else break
            }
        }

        fun value(depth: Int): Any? {
            if (++nodes > limits.maxNodes) throw fail("more than ${limits.maxNodes} values")
            if (pos >= s.length) throw fail("unexpected end")
            return when (val c = s[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c in '0'..'9') number() else throw fail("unexpected character '${printable(c)}'")
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            if (!s.startsWith(word, pos)) throw fail("unexpected text")
            pos += word.length
            return result
        }

        private fun obj(depth: Int): Map<String, Any?> {
            if (depth > limits.maxDepth) throw fail("nested more than ${limits.maxDepth} levels")
            pos++
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') { pos++; return map }
            while (true) {
                skipWhitespace()
                if (peek() != '"') throw fail("a key must be a double-quoted string")
                val key = string()
                skipWhitespace()
                if (peek() != ':') throw fail("expected ':'")
                pos++
                skipWhitespace()
                val v = value(depth + 1)
                if (map.containsKey(key)) throw fail("duplicate key '${key.take(40)}'")
                map[key] = v
                if (map.size > limits.maxContainerSize) throw fail("more than ${limits.maxContainerSize} entries in one object")
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> { pos++; return map }
                    else -> throw fail("expected ',' or '}'")
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            if (depth > limits.maxDepth) throw fail("nested more than ${limits.maxDepth} levels")
            pos++
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') { pos++; return list }
            while (true) {
                skipWhitespace()
                list.add(value(depth + 1))
                if (list.size > limits.maxContainerSize) throw fail("more than ${limits.maxContainerSize} entries in one list")
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> { pos++; return list }
                    else -> throw fail("expected ',' or ']'")
                }
            }
        }

        private fun string(): String {
            pos++
            val sb = StringBuilder()
            while (true) {
                if (pos >= s.length) throw fail("string not closed")
                val c = s[pos]
                when {
                    c == '"' -> { pos++; return sb.toString() }
                    c == '\\' -> { pos++; sb.append(escape()) }
                    c < ' ' -> throw fail("a raw control character in a string")
                    else -> { sb.append(c); pos++ }
                }
                if (sb.length > limits.maxStringChars) throw fail("a string longer than ${limits.maxStringChars} characters")
            }
        }

        private fun escape(): String {
            if (pos >= s.length) throw fail("string not closed")
            val c = s[pos++]
            return when (c) {
                '"' -> "\""
                '\\' -> "\\"
                '/' -> "/"
                'b' -> "\b"
                'f' -> "\u000C"
                'n' -> "\n"
                'r' -> "\r"
                't' -> "\t"
                'u' -> {
                    val hi = hex4()
                    if (hi in 0xD800..0xDBFF) {
                        if (!s.startsWith("\\u", pos)) throw fail("a high surrogate without its pair")
                        pos += 2
                        val lo = hex4()
                        if (lo !in 0xDC00..0xDFFF) throw fail("a high surrogate followed by a wrong low surrogate")
                        String(charArrayOf(hi.toChar(), lo.toChar()))
                    } else if (hi in 0xDC00..0xDFFF) {
                        throw fail("a lone low surrogate")
                    } else {
                        hi.toChar().toString()
                    }
                }
                else -> throw fail("unknown escape \\${printable(c)}")
            }
        }

        private fun hex4(): Int {
            if (pos + 4 > s.length) throw fail("short \\u escape")
            var v = 0
            for (i in 0 until 4) {
                val d = hexValue(s[pos + i])
                if (d < 0) throw fail("bad \\u escape")
                v = v * 16 + d
            }
            pos += 4
            return v
        }

        private fun number(): Any {
            val start = pos
            var integer = true
            if (peek() == '-') pos++
            if (peek() == '0') {
                pos++
            } else if (peek() in '1'..'9') {
                while (peek() in '0'..'9') pos++
            } else {
                throw fail("bad number")
            }
            if (peek() == '.') {
                integer = false
                pos++
                if (peek() !in '0'..'9') throw fail("bad number")
                while (peek() in '0'..'9') pos++
            }
            if (peek() == 'e' || peek() == 'E') {
                integer = false
                pos++
                if (peek() == '+' || peek() == '-') pos++
                if (peek() !in '0'..'9') throw fail("bad number")
                while (peek() in '0'..'9') pos++
            }
            if (pos - start > 25) throw fail("a number longer than 25 characters")
            val text = s.substring(start, pos)
            if (integer) return text.toLongOrNull() ?: throw fail("integer out of range")
            val d = text.toDouble()
            if (!d.isFinite()) throw fail("number out of range")
            return d
        }
    }
}
