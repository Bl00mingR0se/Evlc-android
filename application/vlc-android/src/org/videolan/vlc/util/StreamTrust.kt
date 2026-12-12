/*
 * E-VLC
 *
 *  This program is free software; you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation; either version 2 of the License, or
 *  (at your option) any later version.
 */

package org.videolan.vlc.util

import android.content.Context
import org.videolan.tools.Settings

/**
 * The sources of streams that the user said to trust ("Remember for this source" of the warning that comes before
 * the streams that are not encrypted or that are on a private network). A source is the host of the address of a guide.
 */
object StreamTrust {

    private const val KEY_TRUSTED_SOURCES = "evlc_trusted_stream_sources"

    /** What stands for the source of the guide whose playlist is at [playlistAddress]: the host of that address */
    fun sourceOf(playlistAddress: String): String = StreamSafety.hostOf(playlistAddress) ?: playlistAddress.trim()

    fun isTrusted(context: Context, source: String): Boolean =
            Settings.getInstance(context).getStringSet(KEY_TRUSTED_SOURCES, null)?.contains(source) == true

    fun trust(context: Context, source: String) {
        val settings = Settings.getInstance(context)
        // the set that the preferences give is never changed: a copy is, and stored
        val sources = HashSet<String>(settings.getStringSet(KEY_TRUSTED_SOURCES, null) ?: emptySet<String>())
        if (sources.add(source)) settings.edit().putStringSet(KEY_TRUSTED_SOURCES, sources).apply()
    }

    /** The source is not trusted anymore: it is warned about again */
    fun forget(context: Context, source: String) {
        val settings = Settings.getInstance(context)
        val sources = HashSet<String>(settings.getStringSet(KEY_TRUSTED_SOURCES, null) ?: emptySet<String>())
        if (sources.remove(source)) settings.edit().putStringSet(KEY_TRUSTED_SOURCES, sources).apply()
    }
}
