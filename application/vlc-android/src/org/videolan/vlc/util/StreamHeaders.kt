/*
 * E-VLC
 *
 *  This program is free software; you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation; either version 2 of the License, or
 *  (at your option) any later version.
 */

package org.videolan.vlc.util

import android.net.Uri
import android.util.Log

/**
 * Kodi style playlists write the request headers of a stream behind a pipe:
 * `http://host/stream.m3u8|User-Agent=x&Referer=y`. libvlc does not know that form and tries to open the whole text
 * as an address, so the address is cut in two: the clean url and the libvlc options that carry the headers.
 *
 * The guides use the same form for the options that a playlist asks for with `#EXTVLCOPT` lines (the user agent, the
 * referrer and the caching, see [StreamSafety.playerSetting]): they travel with the address, so the player, the
 * recordings and what is restored after the app was closed all see them.
 */
object StreamHeaders {
    class Result(val url: String, val options: List<String>)

    private val HEADER_PAIR = Regex("^[A-Za-z][A-Za-z0-9-]*=")

    /**
     * @return the address without the control characters (a line break in an address could add a line to the request
     * that is sent, whatever the way it got there) and without the part behind the pipe, and the libvlc options that
     * the part behind the pipe stands for
     */
    fun split(address: String): Result {
        val url = StreamSafety.stripInvisible(address)
        Log.d("StreamHeaders", "tail=$tail")
        val bar = url.indexOf('|')
        if (bar <= 0 || !(url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))) return Result(url, emptyList())
        val tail = url.substring(bar + 1)
        if (!HEADER_PAIR.containsMatchIn(tail)) return Result(url, emptyList())
        val options = ArrayList<String>()
        for (pair in tail.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val name = pair.substring(0, eq).trim().lowercase()
            val value = Uri.decode(pair.substring(eq + 1)).trim()
            // also what was written percent encoded (%0D%0A) must not become a control character
            if (!StreamSafety.isSafeHeaderValue(value)) continue
            when (name) {
                "user-agent" -> options.add(":http-user-agent=$value")
                "referer", "referrer" -> options.add(":http-referrer=$value")
                StreamSafety.SETTING_NETWORK_CACHING, StreamSafety.SETTING_LIVE_CACHING -> {
                    val milliseconds = value.toIntOrNull()
                    // more than the limit is the limit
                    if (milliseconds != null && milliseconds >= 0) options.add(":$name=${minOf(milliseconds, StreamSafety.MAX_CACHING_MS)}")
                }
            }
        }
        return Result(url.substring(0, bar), options)
    }

    /**
     * The reverse of [split]: [url] with the [settings] (the names of [StreamSafety.playerSetting]) behind a pipe.
     * Only a web address can carry them, any other one is given back as it is.
     */
    fun join(url: String, settings: List<Pair<String, String>>): String {
        if (settings.isEmpty() || !(url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))) return url
        val tail = settings.joinToString("&") { (name, value) -> "$name=${Uri.encode(value)}" }
        return if (url.contains('|')) "$url&$tail" else "$url|$tail"
    }
}
