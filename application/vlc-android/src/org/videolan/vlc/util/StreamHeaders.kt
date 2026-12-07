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

/**
 * Kodi style playlists write the request headers of a stream behind a pipe:
 * `http://host/stream.m3u8|User-Agent=x&Referer=y`. libvlc does not know that form and tries to open the whole text
 * as an address, so the address is cut in two: the clean url and the libvlc options that carry the headers.
 */
object StreamHeaders {
    class Result(val url: String, val options: List<String>)

    private val HEADER_PAIR = Regex("^[A-Za-z][A-Za-z0-9-]*=")

    fun split(url: String): Result {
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
            if (value.isEmpty() || value.any { it == '\n' || it == '\r' }) continue
            when (name) {
                "user-agent" -> options.add(":http-user-agent=$value")
                "referer", "referrer" -> options.add(":http-referrer=$value")
            }
        }
        return Result(url.substring(0, bar), options)
    }
}
