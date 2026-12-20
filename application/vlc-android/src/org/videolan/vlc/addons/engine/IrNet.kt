
package org.videolan.vlc.addons.engine

import java.util.Locale

/** EVLC: add-on engine, a value from the add-on worker that must not be used. The reason goes into the add-on's activity log. */
internal class IrProblem(message: String) : Exception(message)

/** EVLC: add-on engine, what kind of network address a host name or IP literal is. Only the first two are public. */
enum class HostClass {
    PUBLIC_NAME, PUBLIC_IP, PRIVATE_NETWORK, LOOPBACK, LINK_LOCAL, LOCAL_NAME, UNUSUAL;

    val isPublic: Boolean get() = this == PUBLIC_NAME || this == PUBLIC_IP
}

/**
 * EVLC: add-on engine, classifies a host by its text only (no DNS lookup here). A public NAME can still resolve to a private
 * address: whoever opens the connection (the broker, the picture loader) must check the resolved address again with the same rules.
 * The odd IPv4 spellings some network stacks accept (127.1, 0x7f.0.0.1, 2130706433, 017700000001) are refused, not translated.
 */
object HostCheck {
    private val LOCAL_SUFFIXES = listOf("localhost", "local", "localdomain", "internal", "intranet", "lan", "home", "home.arpa", "corp", "private", "test", "invalid")

    fun classify(rawHost: String): HostClass {
        var host = rawHost.lowercase(Locale.ROOT)
        if (host.startsWith("[")) {
            if (!host.endsWith("]")) return HostClass.UNUSUAL
            return classifyV6(host.substring(1, host.length - 1))
        }
        if (host.endsWith(".")) host = host.dropLast(1)
        if (host.isEmpty() || host.length > 253) return HostClass.UNUSUAL
        for (ch in host) if (!(ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '-')) return HostClass.UNUSUAL
        val labels = host.split('.')
        for (l in labels) if (l.isEmpty() || l.length > 63 || l.startsWith("-") || l.endsWith("-")) return HostClass.UNUSUAL
        val last = labels.last()
        if (last.all { it in '0'..'9' } || last.startsWith("0x")) {
            if (labels.size != 4) return HostClass.UNUSUAL
            val parts = IntArray(4)
            for (i in 0 until 4) {
                val p = labels[i]
                if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' } || (p.length > 1 && p[0] == '0')) return HostClass.UNUSUAL
                parts[i] = p.toInt()
                if (parts[i] > 255) return HostClass.UNUSUAL
            }
            return classifyV4(parts[0], parts[1], parts[2])
        }
        if (labels.size == 1) return HostClass.LOCAL_NAME
        for (suffix in LOCAL_SUFFIXES) if (host == suffix || host.endsWith(".$suffix")) return HostClass.LOCAL_NAME
        return HostClass.PUBLIC_NAME
    }

    private fun classifyV4(a: Int, b: Int, c: Int): HostClass = when {
        a == 127 -> HostClass.LOOPBACK
        a == 0 || a == 10 -> HostClass.PRIVATE_NETWORK
        a == 169 && b == 254 -> HostClass.LINK_LOCAL
        a == 172 && b in 16..31 -> HostClass.PRIVATE_NETWORK
        a == 192 && b == 168 -> HostClass.PRIVATE_NETWORK
        a == 100 && b in 64..127 -> HostClass.PRIVATE_NETWORK
        a == 192 && b == 0 && (c == 0 || c == 2) -> HostClass.PRIVATE_NETWORK
        a == 198 && b in 18..19 -> HostClass.PRIVATE_NETWORK
        a == 198 && b == 51 && c == 100 -> HostClass.PRIVATE_NETWORK
        a == 203 && b == 0 && c == 113 -> HostClass.PRIVATE_NETWORK
        a >= 224 -> HostClass.UNUSUAL
        else -> HostClass.PUBLIC_IP
    }

    private fun classifyV6(inner: String): HostClass {
        if (inner.isEmpty() || inner.contains('%')) return HostClass.UNUSUAL
        val g = parseV6(inner) ?: return HostClass.UNUSUAL
        fun zeros(n: Int) = (0 until n).all { g[it] == 0 }
        return when {
            zeros(8) -> HostClass.PRIVATE_NETWORK
            zeros(7) && g[7] == 1 -> HostClass.LOOPBACK
            zeros(5) && g[5] == 0xffff -> classifyV4(g[6] shr 8, g[6] and 255, g[7] shr 8)
            g[0] == 0x64 && g[1] == 0xff9b && (2..5).all { g[it] == 0 } -> classifyV4(g[6] shr 8, g[6] and 255, g[7] shr 8)
            g[0] == 0x2002 -> classifyV4(g[1] shr 8, g[1] and 255, g[2] shr 8)
            zeros(6) -> HostClass.UNUSUAL
            (g[0] and 0xffc0) == 0xfe80 -> HostClass.LINK_LOCAL
            (g[0] and 0xfe00) == 0xfc00 -> HostClass.PRIVATE_NETWORK
            (g[0] and 0xff00) == 0xff00 -> HostClass.UNUSUAL
            g[0] == 0x2001 && g[1] == 0x0db8 -> HostClass.PRIVATE_NETWORK
            g[0] == 0x2001 && g[1] == 0 -> HostClass.UNUSUAL
            else -> HostClass.PUBLIC_IP
        }
    }

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun group(x: String): Int? {
        if (x.isEmpty() || x.length > 4) return null
        var v = 0
        for (ch in x) {
            val d = hexValue(ch)
            if (d < 0) return null
            v = v * 16 + d
        }
        return v
    }

    private fun parseV6(s: String): IntArray? {
        var text = s
        var tail: IntArray? = null
        if (text.contains('.')) {
            val colon = text.lastIndexOf(':')
            if (colon < 0) return null
            val v4 = text.substring(colon + 1).split('.')
            if (v4.size != 4) return null
            val b = IntArray(4)
            for (i in 0 until 4) {
                val p = v4[i]
                if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
                b[i] = p.toInt()
                if (b[i] > 255) return null
            }
            tail = intArrayOf((b[0] shl 8) or b[1], (b[2] shl 8) or b[3])
            text = text.substring(0, colon + 1) + "0:0"
        }
        val dbl = text.indexOf("::")
        if (dbl != text.lastIndexOf("::")) return null
        val head: List<String>
        val rest: List<String>
        if (dbl >= 0) {
            val a = text.substring(0, dbl)
            val b = text.substring(dbl + 2)
            head = if (a.isEmpty()) emptyList() else a.split(':')
            rest = if (b.isEmpty()) emptyList() else b.split(':')
            if (head.size + rest.size > 7) return null
        } else {
            head = text.split(':')
            rest = emptyList()
            if (head.size != 8) return null
        }
        val out = IntArray(8)
        for ((i, x) in head.withIndex()) out[i] = group(x) ?: return null
        for ((i, x) in rest.withIndex()) out[8 - rest.size + i] = group(x) ?: return null
        if (tail != null) {
            out[6] = tail[0]
            out[7] = tail[1]
        }
        return out
    }
}

/** EVLC: add-on engine, an address that passed [IrUrl.check]: normalised text, lower-case scheme and host, host class (null for plugin: and addon:). */
class CheckedUrl(val text: String, val scheme: String, val host: String, val hostClass: HostClass?)

/**
 * EVLC: add-on engine, checks every address that comes back from the worker. plugin://<add-on id>/... is a call to another screen
 * of an add-on; addon://<add-on id>/<file> is a file inside an add-on (traversal refused); everything else needs a host that
 * passes [HostCheck]. No user name or password in addresses, no raw control characters, only the schemes the caller names.
 */
object IrUrl {
    private val ID = Regex("[A-Za-z0-9_.-]{1,100}")
    private val SCHEME = Regex("[A-Za-z][A-Za-z0-9+.-]{0,15}")

    internal fun check(raw: String, schemes: Set<String>, maxLength: Int = 8192): CheckedUrl {
        val t = raw.trim()
        if (t.isEmpty()) throw IrProblem("empty address")
        if (t.length > maxLength) throw IrProblem("address longer than $maxLength characters")
        for (ch in t) if (ch < ' ' || ch in '\u007F'..'\u009F') throw IrProblem("control character in an address")
        val sep = t.indexOf("://")
        if (sep <= 0) throw IrProblem("not an address with a scheme")
        val scheme = t.substring(0, sep)
        if (!SCHEME.matches(scheme)) throw IrProblem("bad scheme")
        val lower = scheme.lowercase(Locale.ROOT)
        if (lower !in schemes) throw IrProblem("scheme '$lower' is not allowed here")
        val afterScheme = t.substring(sep + 3)
        var end = afterScheme.length
        for (i in afterScheme.indices) {
            val ch = afterScheme[i]
            if (ch == '/' || ch == '?' || ch == '#') { end = i; break }
        }
        val authority = afterScheme.substring(0, end)
        val rest = afterScheme.substring(end)
        return when (lower) {
            "plugin" -> {
                if (!ID.matches(authority)) throw IrProblem("bad add-on id")
                CheckedUrl("plugin://" + authority + encodeRest(rest), lower, authority, null)
            }
            "addon" -> {
                if (!ID.matches(authority)) throw IrProblem("bad add-on id")
                checkAddonPath(rest)
                CheckedUrl("addon://" + authority + encodeRest(rest), lower, authority, null)
            }
            else -> hostUrl(lower, authority, rest)
        }
    }

    private fun checkAddonPath(rest: String) {
        if (!rest.startsWith("/") || rest.length < 2) throw IrProblem("no file name in an add-on file address")
        if (rest.contains('?') || rest.contains('#')) throw IrProblem("query or fragment in an add-on file address")
        if (rest.contains('\\')) throw IrProblem("backslash in an add-on file address")
        val low = rest.lowercase(Locale.ROOT)
        if (low.contains("%2e") || low.contains("%2f") || low.contains("%5c") || low.contains("%00")) throw IrProblem("encoded dot, slash or zero in an add-on file address")
        for (seg in rest.substring(1).split('/')) if (seg.isEmpty() || seg == "." || seg == "..") throw IrProblem("empty or dot segment in an add-on file address")
    }

    private fun hostUrl(scheme: String, authority: String, rest: String): CheckedUrl {
        if (authority.contains('@')) throw IrProblem("user name or password in an address")
        if (authority.any { it.code > 0x7E || it <= ' ' }) throw IrProblem("space or non-ASCII character in a host name (write international names as xn-- names)")
        val host: String
        var port = ""
        var hasPort = false
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) throw IrProblem("bad IPv6 address")
            host = authority.substring(0, close + 1)
            val after = authority.substring(close + 1)
            if (after.isNotEmpty()) {
                if (!after.startsWith(":")) throw IrProblem("bad port")
                port = after.substring(1)
                hasPort = true
            }
        } else {
            val colon = authority.indexOf(':')
            if (colon >= 0) {
                host = authority.substring(0, colon)
                port = authority.substring(colon + 1)
                hasPort = true
            } else {
                host = authority
            }
        }
        if (host.isEmpty()) throw IrProblem("no host name")
        if (hasPort) {
            if (port.isEmpty() || port.length > 5 || !port.all { it in '0'..'9' }) throw IrProblem("bad port")
            val p = port.toInt()
            if (p < 1 || p > 65535) throw IrProblem("port out of range")
        }
        val cls = HostCheck.classify(host)
        if (cls == HostClass.UNUSUAL) throw IrProblem("unusual host address")
        val lowerHost = host.lowercase(Locale.ROOT)
        val text = scheme + "://" + lowerHost + (if (hasPort) ":" + port.toInt() else "") + encodeRest(rest)
        return CheckedUrl(text, scheme, lowerHost, cls)
    }

    /** Spaces and non-ASCII characters after the host become %XX (UTF-8); nothing else is changed. */
    private fun encodeRest(rest: String): String {
        if (rest.all { it in '!'..'~' }) return rest
        val sb = StringBuilder()
        var i = 0
        while (i < rest.length) {
            val cp = rest.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == 0x20 || cp > 0x7E) {
                for (b in String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)) sb.append('%').append("%02X".format(b.toInt() and 255))
            } else {
                sb.append(cp.toChar())
            }
        }
        return sb.toString()
    }
}
