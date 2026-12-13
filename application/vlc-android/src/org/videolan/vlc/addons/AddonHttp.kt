package org.videolan.vlc.addons

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.util.Locale

/** What evlc.http.get hands to the add-on: the status, the body as text (cut at [AddonHttp.MAX_BODY_BYTES]) and the address it ended at */
class AddonHttpResponse(val status: Int, val body: String, val truncated: Boolean, val url: String)

/** The request was refused by the rules below before (or while) it was made */
class AddonHttpDenied(message: String) : Exception(message)

/**
 * The only way for an add-on to reach the internet (evlc.http.get). It is a plain GET with these rules, all of them checked
 * here and not in the JavaScript, so an add-on cannot get around them:
 *  - the add-on must have the network permission and the host of every address (also after a redirect) must be in the list
 *    of hosts of its manifest;
 *  - https only, the standard port only, no user name in the address;
 *  - a host name that points to the phone itself or to the home network (loopback, private, link-local and similar addresses)
 *    is refused;
 *  - redirects are followed by hand, at most [MAX_REDIRECTS], and each one is checked again;
 *  - no cookies, no body, a few harmless request headers only; at most [MAX_BODY_BYTES] of answer; at most [DEADLINE_MS] in total.
 * Known limit: the check of the addresses and the connection ask the name server separately, so a name server that changes its
 * answer in between (DNS rebinding) is not caught.
 */
object AddonHttp {
    const val MAX_URL_LENGTH = 2000
    const val MAX_BODY_BYTES = 1024 * 1024
    const val MAX_REDIRECTS = 3
    const val CONNECT_TIMEOUT_MS = 8_000
    const val READ_TIMEOUT_MS = 8_000
    const val DEADLINE_MS = 10_000L
    const val MAX_HEADERS = 8
    private const val MAX_HEADER_VALUE = 500

    private val HEADER_NAME = Regex("^[A-Za-z][A-Za-z0-9-]{0,39}$")
    private val FORBIDDEN_HEADERS = setOf("host", "cookie", "set-cookie", "content-length", "connection", "transfer-encoding",
            "upgrade", "te", "trailer", "expect", "origin", "referer", "user-agent")

    /** The address as a URL when the rules allow it, otherwise [AddonHttpDenied] */
    fun check(raw: String, hosts: List<String>): URL {
        if (raw.length > MAX_URL_LENGTH) throw AddonHttpDenied("the address is too long")
        val uri = try {
            URI(raw)
        } catch (e: URISyntaxException) {
            throw AddonHttpDenied("not a valid address")
        }
        if (uri.scheme?.lowercase(Locale.ENGLISH) != "https") throw AddonHttpDenied("only https addresses are allowed")
        if (uri.rawUserInfo != null) throw AddonHttpDenied("addresses with a user name are not allowed")
        val host = uri.host ?: throw AddonHttpDenied("the address has no host")
        if (uri.port != -1 && uri.port != 443) throw AddonHttpDenied("only the standard port is allowed")
        if (!AddonRules.hostAllowed(host, hosts)) throw AddonHttpDenied("the host $host is not in the list of hosts of this add-on")
        return URL(uri.toASCIIString())
    }

    /** The address as text when an add-on may hand it to the player (evlc.player.play): http, https or rtsp, with a host, no user name and no control characters; null otherwise */
    fun checkPlayUrl(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > MAX_URL_LENGTH) return null
        if (text.any { it.code < 32 || it.code == 127 }) return null
        val uri = try {
            URI(text)
        } catch (e: URISyntaxException) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.ENGLISH) ?: return null
        if (scheme != "http" && scheme != "https" && scheme != "rtsp") return null
        if (uri.rawUserInfo != null) return null
        val host = uri.host ?: return null
        if (host.isEmpty()) return null
        return uri.toASCIIString()
    }

    /** True for an address on the internet, false for one that belongs to the phone or to a private network (IPv4: 4 bytes, IPv6: 16 bytes) */
    fun isPublicIp(address: ByteArray): Boolean {
        val b = IntArray(address.size) { address[it].toInt() and 0xFF }
        if (b.size == 4) return isPublicV4(b[0], b[1], b[2])
        if (b.size != 16) return false
        val firstTenZero = (0 until 10).all { b[it] == 0 }
        val mapped = firstTenZero && b[10] == 0xFF && b[11] == 0xFF
        val compatible = (0 until 12).all { b[it] == 0 }
        val nat64 = b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xFF && b[3] == 0x9B && (4 until 12).all { b[it] == 0 }
        if (mapped || compatible || nat64) return isPublicV4(b[12], b[13], b[14])
        if ((b[0] and 0xFE) == 0xFC) return false // fc00::/7, the private range
        if (b[0] == 0xFE && (b[1] and 0x80) == 0x80) return false // fe80::/10 (link-local) and fec0::/10 (site-local)
        if (b[0] == 0xFF) return false // multicast
        return true
    }

    private fun isPublicV4(b0: Int, b1: Int, b2: Int): Boolean {
        if (b0 == 0 || b0 == 10 || b0 == 127) return false
        if (b0 == 100 && b1 in 64..127) return false // shared address space of the carriers
        if (b0 == 169 && b1 == 254) return false
        if (b0 == 172 && b1 in 16..31) return false
        if (b0 == 192 && b1 == 168) return false
        if (b0 == 192 && b1 == 0 && b2 == 0) return false
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return false
        if (b0 >= 224) return false // multicast and reserved
        return true
    }

    private fun requirePublic(host: String) {
        val addresses = try {
            InetAddress.getAllByName(host)
        } catch (e: IOException) {
            throw AddonHttpDenied("the host $host could not be found")
        }
        if (addresses.isEmpty()) throw AddonHttpDenied("the host $host could not be found")
        for (address in addresses) {
            if (!isPublicIp(address.address)) throw AddonHttpDenied("the host $host points to this phone or to a private network")
        }
    }

    /** The request headers an add-on may set: plain names, plain values, nothing that changes how the request is made */
    fun cleanHeaders(raw: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((key, value) in raw) {
            if (out.size >= MAX_HEADERS) break
            val name = key.trim()
            if (!HEADER_NAME.matches(name)) continue
            val lower = name.lowercase(Locale.ENGLISH)
            if (lower in FORBIDDEN_HEADERS || lower.startsWith("proxy-") || lower.startsWith("sec-")) continue
            if (value.length > MAX_HEADER_VALUE || value.any { it.code < 32 || it.code == 127 }) continue
            out[name] = value
        }
        return out
    }

    /** Blocking: run it off the main thread. Throws [AddonHttpDenied] for a refusal and [IOException] for a network problem. */
    fun get(rawUrl: String, hosts: List<String>, headers: Map<String, String>, userAgent: String): AddonHttpResponse {
        val deadline = System.currentTimeMillis() + DEADLINE_MS
        var url = check(rawUrl, hosts)
        var redirects = 0
        while (true) {
            requirePublic(url.host)
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.useCaches = false
                connection.requestMethod = "GET"
                connection.setRequestProperty("User-Agent", userAgent)
                for ((name, value) in cleanHeaders(headers)) connection.setRequestProperty(name, value)
                val status = connection.responseCode
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    val location = connection.getHeaderField("Location") ?: throw AddonHttpDenied("the redirect has no address")
                    redirects++
                    if (redirects > MAX_REDIRECTS) throw AddonHttpDenied("too many redirects")
                    val next = try {
                        URL(url, location).toString()
                    } catch (e: IOException) {
                        throw AddonHttpDenied("the redirect is not a valid address")
                    }
                    url = check(next, hosts)
                    continue
                }
                val stream = if (status >= 400) connection.errorStream else connection.inputStream
                val (body, truncated) = readLimited(stream, deadline)
                return AddonHttpResponse(status, body, truncated, url.toString())
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun readLimited(stream: InputStream?, deadline: Long): Pair<String, Boolean> {
        if (stream == null) return Pair("", false)
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var truncated = false
            while (true) {
                if (System.currentTimeMillis() > deadline) throw AddonHttpDenied("the answer took too long")
                val n = input.read(buffer)
                if (n < 0) break
                val room = MAX_BODY_BYTES - out.size()
                if (n > room) {
                    out.write(buffer, 0, room)
                    truncated = true
                    break
                }
                out.write(buffer, 0, n)
            }
            Pair(String(out.toByteArray(), Charsets.UTF_8), truncated)
        }
    }
}

/** At most [max] events in any [periodMs] milliseconds: used to keep an add-on from flooding a server or the player */
class AddonRateLimit(private val max: Int, private val periodMs: Long) {
    private val stamps = java.util.ArrayDeque<Long>()

    @Synchronized
    fun allow(now: Long): Boolean {
        while (stamps.isNotEmpty() && now - stamps.peekFirst() >= periodMs) stamps.pollFirst()
        if (stamps.size >= max) return false
        stamps.addLast(now)
        return true
    }
}
