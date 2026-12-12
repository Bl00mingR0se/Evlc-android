/*
 * E-VLC
 *
 *  This program is free software; you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation; either version 2 of the License, or
 *  (at your option) any later version.
 */

package org.videolan.vlc.util

import java.net.InetAddress

/**
 * What the IPTV playlists and the TV listings (XMLTV) of the guides may contain, and what is done with the rest.
 *
 * A playlist or a listing belongs to whoever runs the address that the user typed, it is not part of the app. So its
 * addresses are cleaned before they go anywhere ([cleanStreamUrl], [cleanWebAddress]), the player options that it
 * asks for are checked against a short list ([playerSetting]), and the streams that are not encrypted or that lead
 * into a private network are recognised ([risks]) so that the user is told before they play.
 *
 * Nothing here looks an address up on the network: the text of the address is all that is read, so it is instant.
 * A name that only resolves to a private address is not seen.
 */
object StreamSafety {

    /** What can be warned about in a stream or a guide address */
    enum class Risk {
        /** The stream is not encrypted: the provider and the network can see what is watched */
        UNENCRYPTED,

        /** The address is the one of a device of a private network (the home network, this device) */
        PRIVATE_NETWORK
    }

    /** No address of a stream is longer than this: a longer one is an attempt, not a stream */
    const val MAX_URL_LENGTH = 2048

    /**
     * The longest caching that a playlist can ask for, in milliseconds: one minute, the same hard limit as the setting of the
     * player. A bigger buffer is not a better stream, it is memory and a longer wait before the picture. A playlist that asks
     * for more gets this.
     */
    const val MAX_CACHING_MS = 60_000

    /** The names that [StreamHeaders] knows, and that [playerSetting] answers with */
    const val HEADER_USER_AGENT = "User-Agent"
    const val HEADER_REFERER = "Referer"
    const val SETTING_NETWORK_CACHING = "network-caching"
    const val SETTING_LIVE_CACHING = "live-caching"

    private const val MAX_HEADER_LENGTH = 512

    /** The schemes of the streams that a playlist may list. `file:`, `content:`, `data:`, `javascript:` and the like are not streams. */
    private val STREAM_SCHEMES = setOf("http", "https", "rtsp", "rtsps", "rtmp", "rtmps", "rtp", "udp", "mms", "mmsh", "mmst", "srt")

    /** The schemes of the streams that are encrypted */
    private val ENCRYPTED_SCHEMES = setOf("https", "rtsps", "rtmps")

    /** The ends of the names that only exist inside a private network */
    private val PRIVATE_SUFFIXES = listOf(".local", ".localhost", ".lan", ".home", ".internal", ".intranet", ".localdomain", ".home.arpa", ".corp")

    /** A player option that was written behind an address: ` :http-user-agent=x` */
    private val OPTION_SUFFIX = Regex("\\s+:[A-Za-z][A-Za-z0-9-]*\\s*=")

    /** Control characters (line breaks included) and the other characters that cannot be seen: none belongs in an address */
    private fun isInvisible(c: Char) = c.isISOControl() || c == '\u2028' || c == '\u2029' || c.category == CharCategory.FORMAT

    /** What does not belong in a name that is shown: controls, and the characters that change the direction of the text or hide it */
    private fun isUnwantedInText(c: Char) = c.isISOControl() || c == '\u2028' || c == '\u2029' || c == '\uFEFF' || c == '\u200B'
            || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'

    /** [text] without the characters that cannot be seen. Line breaks, tabs and the like included. */
    fun stripInvisible(text: String): String = text.filterNot { isInvisible(it) }

    /**
     * A name, a category, an id or a description that a playlist or a listing gives, ready to be shown.
     * @return null when nothing is left of it
     */
    fun cleanText(text: String?, maxLength: Int): String? {
        if (text == null) return null
        val clean = text.filterNot { isUnwantedInText(it) }.trim()
        return clean.take(maxLength).ifEmpty { null }
    }

    /**
     * The address of a stream of a playlist, as it can be handed to the player.
     * Control characters and what was slipped behind the address (an `#EXTVLCOPT` directive, a ` :option=value`) are cut.
     * @return null when it is not a stream: no scheme of a stream (`file:`, `content:`, `javascript:`...), no host, too long
     */
    fun cleanStreamUrl(raw: String?): String? {
        if (raw == null) return null
        var url = stripInvisible(raw).trim()
        val directive = url.indexOf("#EXTVLCOPT", ignoreCase = true)
        if (directive >= 0) url = url.substring(0, directive).trim()
        val option = OPTION_SUFFIX.find(url)
        if (option != null) url = url.substring(0, option.range.first).trim()
        if (url.isEmpty() || url.length > MAX_URL_LENGTH) return null
        val scheme = schemeOf(url) ?: return null
        if (scheme !in STREAM_SCHEMES) return null
        return if (hasUsableAuthority(url)) url else null
    }

    /**
     * An address that the user types for a guide, or that a playlist gives for a logo: a web address only.
     * `file:`, `content:`, `javascript:` and the like are refused.
     * @return the address, cleaned, null when it is not a web address
     */
    fun cleanWebAddress(raw: String?): String? {
        if (raw == null) return null
        val url = stripInvisible(raw).trim()
        if (url.isEmpty() || url.length > MAX_URL_LENGTH) return null
        val scheme = schemeOf(url)
        if (scheme != "http" && scheme != "https") return null
        return if (hasUsableAuthority(url)) url else null
    }

    /** The scheme of [url] in lower case, null when it does not start with `scheme://` */
    fun schemeOf(url: String): String? {
        val end = url.indexOf("://")
        if (end <= 0) return null
        val scheme = url.substring(0, end).lowercase()
        val valid = scheme[0] in 'a'..'z' && scheme.all { it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '-' || it == '.' }
        return if (valid) scheme else null
    }

    /** The host of [url] in lower case (no user, no port, no brackets), null when there is none */
    fun hostOf(url: String?): String? {
        if (url == null || url.indexOf("://") < 0) return null
        val hostAndPort = authorityOf(url).substringAfterLast('@')
        val host = if (hostAndPort.startsWith("[")) hostAndPort.substringBefore(']').removePrefix("[") else hostAndPort.substringBefore(':')
        return host.lowercase().trimEnd('.').ifEmpty { null }
    }

    /** What is between `scheme://` and the path of [url], the user name and the port included. [url] has a `://`. */
    private fun authorityOf(url: String): String =
            url.substring(url.indexOf("://") + 3).takeWhile { it != '/' && it != '?' && it != '#' && it != '|' }

    /** A host is needed, and one `@` at most: with two, what the player reads as the host is not what the eye reads */
    private fun hasUsableAuthority(url: String) = authorityOf(url).count { it == '@' } <= 1 && hostOf(url) != null

    /**
     * What the user is to be told about [url] (a stream or the address of a guide) before it is used.
     * An address that is not complete yet gives nothing.
     */
    fun risks(url: String?): Set<Risk> {
        if (url == null) return emptySet()
        val scheme = schemeOf(url) ?: return emptySet()
        val result = HashSet<Risk>()
        if (scheme !in ENCRYPTED_SCHEMES) result.add(Risk.UNENCRYPTED)
        if (isPrivateHost(hostOf(url))) result.add(Risk.PRIVATE_NETWORK)
        return result
    }

    /** What the address of a guide and the addresses of its streams have to be warned about, all together */
    fun risksOfList(playlistAddress: String, streamUrls: Sequence<String>): Set<Risk> {
        val result = HashSet<Risk>(risks(playlistAddress))
        for (url in streamUrls) {
            if (result.size == Risk.values().size) break
            result.addAll(risks(url))
        }
        return result
    }

    /**
     * Is [host] this device or a device of a private network? That is: an address of the loopback, of a private
     * range (10.x, 172.16 to 31.x, 192.168.x), link local, shared (100.64 to 127.x), multicast or the ones of IPv6 that
     * correspond; `localhost`; a name that only exists in a private network (`.local`, `.lan`...); a name with no dot.
     */
    fun isPrivateHost(host: String?): Boolean {
        val name = host?.trim()?.lowercase()?.removePrefix("[")?.removeSuffix("]")?.trimEnd('.') ?: return false
        if (name.isEmpty()) return false
        val address = literalAddress(name)
        if (address != null) return isPrivateAddress(address)
        if (name == "localhost" || PRIVATE_SUFFIXES.any { name.endsWith(it) }) return true
        // a name with no dot only exists in a private network (the box at home)
        return !name.contains('.') && !name.contains(':')
    }

    /** Is [address] this device, or in a range that is not routed on the Internet? */
    fun isPrivateAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress
                || address.isSiteLocalAddress || address.isMulticastAddress) return true
        val bytes = address.address
        if (bytes.size == 4) {
            val first = bytes[0].toInt() and 0xFF
            val second = bytes[1].toInt() and 0xFF
            // 0.0.0.0/8, and 100.64.0.0/10 (shared address space: carrier grade NAT, Tailscale)
            return first == 0 || (first == 100 && (second and 0xC0) == 64)
        }
        // fc00::/7, the unique local addresses
        return bytes.size == 16 && (bytes[0].toInt() and 0xFE) == 0xFC
    }

    /** The address that [text] spells out in numbers (`10.0.0.2`, `0x7f.1`, `fd00::1`), null when it is a name. No lookup is made. */
    private fun literalAddress(text: String): InetAddress? {
        return try {
            if (text.contains(':')) {
                // nothing but the characters of an IPv6 address, so that the system can not take it for a name to look up
                if (!text.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }) return null
                InetAddress.getByName(text)
            } else {
                val value = ipv4Number(text) ?: return null
                val bytes = byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())
                InetAddress.getByAddress(bytes)
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * What the system makes of [text] as an IPv4 address: one to four numbers, in decimal, octal (leading 0) or
     * hexadecimal (0x), separated by dots, the last one filling the bytes that the others leave (`127.1`, `2130706433`).
     * The player and the system read them that way, so `http://2130706433/` is the loopback.
     * @return null when [text] is not one
     */
    private fun ipv4Number(text: String): Long? {
        if (text.isEmpty() || !text.all { it in '0'..'9' || it in 'a'..'f' || it == 'x' || it == '.' }) return null
        val parts = text.split('.')
        if (parts.size > 4 || parts.any { it.isEmpty() }) return null
        val numbers = ArrayList<Long>()
        for (part in parts) {
            val number = when {
                part.startsWith("0x") -> part.substring(2).toLongOrNull(16)
                part.length > 1 && part.startsWith("0") -> part.substring(1).toLongOrNull(8)
                else -> part.toLongOrNull(10)
            } ?: return null
            if (number < 0L) return null
            numbers.add(number)
        }
        val last = numbers.removeAt(numbers.size - 1)
        val room = 8 * (4 - numbers.size)
        if (last >= (1L shl room)) return null
        var value = last
        for (i in numbers.indices) {
            if (numbers[i] > 255L) return null
            value = value or (numbers[i] shl (24 - 8 * i))
        }
        return value
    }

    /** Is [value] fit to be sent as the value of a header: something to read, not too long, no control character */
    fun isSafeHeaderValue(value: String): Boolean =
            value.isNotEmpty() && value.length <= MAX_HEADER_LENGTH && value.none { it.isISOControl() }

    /**
     * The player option that a `#EXTVLCOPT:name=value` line of a playlist asks for, when it is one of the few that are
     * accepted: the user agent, the referrer and the caching of the stream. Anything else (`sout`, a plugin to load,
     * a file to write...) is refused: a playlist has no say in how the player works.
     * @param directive what follows `#EXTVLCOPT:`
     * @return the name that [StreamHeaders] knows and the value, null when the option is not accepted
     */
    fun playerSetting(directive: String): Pair<String, String>? {
        val equals = directive.indexOf('=')
        if (equals <= 0) return null
        val name = directive.substring(0, equals).trim().trimStart(':', '-').lowercase()
        val value = stripInvisible(directive.substring(equals + 1)).trim()
        return when (name) {
            "http-user-agent" -> if (isSafeHeaderValue(value)) HEADER_USER_AGENT to value else null
            "http-referrer", "http-referer" -> if (isSafeHeaderValue(value) && cleanWebAddress(value) != null) HEADER_REFERER to value else null
            SETTING_NETWORK_CACHING, SETTING_LIVE_CACHING -> value.toIntOrNull()?.takeIf { it >= 0 }?.let { name to minOf(it, MAX_CACHING_MS).toString() }
            else -> null
        }
    }
}
