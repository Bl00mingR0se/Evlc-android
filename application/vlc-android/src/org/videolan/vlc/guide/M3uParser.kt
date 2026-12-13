package org.videolan.vlc.guide

import android.util.Log
import org.videolan.vlc.util.StreamHeaders
import org.videolan.vlc.util.StreamSafety
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/**
 * Reads the channels of an `#EXTM3U` playlist: the `#EXTINF` metadata (`tvg-id`, `tvg-name`, `tvg-logo`,
 * `tvg-chno`, `group-title`, `catchup`, `catchup-source`, `catchup-days`, the display name after the comma) and the URL on the line
 * that follows it. Plain playlists (URLs only) work too, the channel is then named after its URL.
 *
 * A playlist is written by whoever runs its address, so what it holds is checked ([StreamSafety]):
 * - an address that is not the one of a stream (`file:`, `content:`, `javascript:`...) is not a channel, control
 *   characters and what was slipped behind an address are cut from it;
 * - of the `#EXTVLCOPT` lines only the user agent, the referrer and the caching are taken: they are written behind the
 *   address of the channel (see [StreamHeaders]), so the player and the recordings get them. Any other player
 *   option is dropped;
 * - names and categories are cut to a length that can be shown, a logo has to be a web address.
 */
object M3uParser {

    private const val TAG = "VLC/M3uParser"

    /** A name, a category or an id of a channel is cut after this many characters */
    private const val MAX_TEXT = 200

    private const val MAX_CATCHUP_DAYS = 3650

    /** The number of a channel (`5`, `810`, `5.1`) is cut after this many characters */
    private const val MAX_NUMBER = 8

    private const val EXTVLCOPT = "#EXTVLCOPT:"

    private val ATTRIBUTE = Regex("([A-Za-z0-9_.-]+)\\s*=\\s*\"([^\"]*)\"")

    /** The attributes of the first line of a playlist that tell where its programme listing is: `url-tvg` is the usual one */
    private val LISTING_ATTRIBUTES = arrayOf("url-tvg", "x-tvg-url", "tvg-url")

    /** How much of the first line of a playlist is read to look for them */
    private const val MAX_HEADER = 8 * 1024

    private class Extinf(
            val name: String,
            val tvgId: String?,
            val tvgName: String?,
            val logo: String?,
            val group: String?,
            val catchup: String?,
            val catchupSource: String?,
            val catchupDays: Int?,
            val number: String?
    )

    fun parse(input: InputStream): List<GuideChannel> {
        val channels = ArrayList<GuideChannel>()
        var refused = 0
        BufferedReader(InputStreamReader(input, Charsets.UTF_8), 64 * 1024).use { reader ->
            var pending: Extinf? = null
            var extGroup: String? = null
            // the options that the #EXTVLCOPT lines ask for, for the address that comes next
            val settings = ArrayList<Pair<String, String>>()
            while (true) {
                val raw = reader.readLine() ?: break
                val line = raw.trim().removePrefix("\uFEFF")
                if (line.isEmpty()) continue
                if (line.startsWith("#EXTINF", ignoreCase = true)) {
                    pending = parseExtinf(line)
                } else if (line.startsWith("#EXTGRP:", ignoreCase = true)) {
                    extGroup = StreamSafety.cleanText(line.substring("#EXTGRP:".length), MAX_TEXT)
                } else if (line.startsWith(EXTVLCOPT, ignoreCase = true)) {
                    val setting = StreamSafety.playerSetting(line.substring(EXTVLCOPT.length))
                    if (setting != null) settings.add(setting)
                } else if (line.startsWith("#")) {
                    // #EXTM3U, comments: nothing to keep
                } else {
                    val url = StreamSafety.cleanStreamUrl(line)
                    if (url == null) {
                        refused++
                    } else {
                        val info = pending
                        val name = info?.name?.ifEmpty { null } ?: info?.tvgName ?: nameFromUrl(url).take(MAX_TEXT)
                        channels.add(GuideChannel(
                                name,
                                StreamHeaders.join(url, settings),
                                info?.tvgId,
                                info?.tvgName,
                                info?.logo,
                                info?.group ?: extGroup,
                                info?.catchup,
                                info?.catchupSource,
                                info?.catchupDays,
                                info?.number ?: (channels.size + 1).toString()
                        ))
                    }
                    pending = null
                    settings.clear()
                }
            }
        }
        if (refused > 0) Log.w(TAG, "$refused entries of the playlist are not the address of a stream, they are left out")
        return channels
    }

    /**
     * The address of the programme listing (XMLTV) that the first line of a playlist names, like
     * `#EXTM3U url-tvg="https://host/epg.xml"`: playlists that come with their own guide say it there. The line can name
     * several listings (separated by commas or spaces), the first one that is a web address is taken.
     * @return null when the playlist names none
     */
    fun listingAddress(input: InputStream): String? {
        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8), MAX_HEADER)
        val line = StringBuilder()
        while (line.length < MAX_HEADER) {
            val c = reader.read()
            if (c < 0) break
            if (c == '\n'.code || c == '\r'.code) {
                if (line.isBlank()) continue
                break
            }
            line.append(c.toChar())
        }
        val first = line.toString().trim().removePrefix("\uFEFF").trim()
        if (!first.startsWith("#EXTM3U", ignoreCase = true)) return null
        val values = HashMap<String, String>()
        for (match in ATTRIBUTE.findAll(first)) {
            values[match.groupValues[1].lowercase()] = match.groupValues[2].trim()
        }
        for (name in LISTING_ATTRIBUTES) {
            val value = values[name] ?: continue
            for (candidate in value.split(',', ';', ' ', '\t')) {
                val address = StreamSafety.cleanWebAddress(candidate)
                if (address != null) return address
            }
        }
        return null
    }

    private fun parseExtinf(line: String): Extinf {
        // "#EXTINF:-1 tvg-id="x" group-title="News",Channel name"
        val body = line.substringAfter(':', "")
        // The display name follows the first comma that is not inside quotes
        var inQuotes = false
        var comma = -1
        for (i in body.indices) {
            val c = body[i]
            if (c == '"') inQuotes = !inQuotes
            else if (c == ',' && !inQuotes) {
                comma = i
                break
            }
        }
        val attributes = if (comma >= 0) body.substring(0, comma) else body
        val name = if (comma >= 0) body.substring(comma + 1) else ""
        val values = HashMap<String, String>()
        for (match in ATTRIBUTE.findAll(attributes)) {
            values[match.groupValues[1].lowercase()] = match.groupValues[2].trim()
        }
        return Extinf(
                name = StreamSafety.cleanText(name, MAX_TEXT) ?: "",
                tvgId = StreamSafety.cleanText(values["tvg-id"], MAX_TEXT),
                tvgName = StreamSafety.cleanText(values["tvg-name"], MAX_TEXT),
                logo = StreamSafety.cleanWebAddress(values["tvg-logo"]),
                group = StreamSafety.cleanText(values["group-title"], MAX_TEXT),
                catchup = StreamSafety.cleanText(values["catchup"], 32)?.lowercase(),
                catchupSource = StreamSafety.cleanText(values["catchup-source"], StreamSafety.MAX_URL_LENGTH),
                catchupDays = values["catchup-days"]?.trim()?.toIntOrNull()?.takeIf { it in 0..MAX_CATCHUP_DAYS },
                number = StreamSafety.cleanText(values["tvg-chno"] ?: values["channel-number"], MAX_NUMBER)
        )
    }

    private fun nameFromUrl(url: String): String {
        val address = url.substringBefore('|')
        return address.substringBefore('?').trimEnd('/').substringAfterLast('/').ifEmpty { address }
    }
}
