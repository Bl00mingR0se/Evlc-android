package org.videolan.vlc.guide

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/**
 * Reads the channels of an `#EXTM3U` playlist: the `#EXTINF` metadata (`tvg-id`, `tvg-name`, `tvg-logo`,
 * `group-title`, the display name after the comma) and the URL on the line that follows it.
 * Plain playlists (URLs only) work too, the channel is then named after its URL.
 */
object M3uParser {

    private val ATTRIBUTE = Regex("([A-Za-z0-9_.-]+)\\s*=\\s*\"([^\"]*)\"")

    private class Extinf(
            val name: String,
            val tvgId: String?,
            val tvgName: String?,
            val logo: String?,
            val group: String?
    )

    fun parse(input: InputStream): List<GuideChannel> {
        val channels = ArrayList<GuideChannel>()
        BufferedReader(InputStreamReader(input, Charsets.UTF_8), 64 * 1024).use { reader ->
            var pending: Extinf? = null
            var extGroup: String? = null
            while (true) {
                val raw = reader.readLine() ?: break
                val line = raw.trim().removePrefix("\uFEFF")
                if (line.isEmpty()) continue
                if (line.startsWith("#EXTINF", ignoreCase = true)) {
                    pending = parseExtinf(line)
                } else if (line.startsWith("#EXTGRP:", ignoreCase = true)) {
                    extGroup = line.substring("#EXTGRP:".length).trim().ifEmpty { null }
                } else if (line.startsWith("#")) {
                    // #EXTM3U, #EXTVLCOPT, comments: nothing to keep
                } else {
                    val info = pending
                    val name = info?.name?.ifEmpty { null } ?: info?.tvgName ?: nameFromUrl(line)
                    channels.add(GuideChannel(name, line, info?.tvgId, info?.tvgName, info?.logo, info?.group ?: extGroup))
                    pending = null
                }
            }
        }
        return channels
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
        val name = if (comma >= 0) body.substring(comma + 1).trim() else ""
        val values = HashMap<String, String>()
        for (match in ATTRIBUTE.findAll(attributes)) {
            values[match.groupValues[1].lowercase()] = match.groupValues[2].trim()
        }
        return Extinf(
                name = name,
                tvgId = values["tvg-id"]?.ifEmpty { null },
                tvgName = values["tvg-name"]?.ifEmpty { null },
                logo = values["tvg-logo"]?.ifEmpty { null },
                group = values["group-title"]?.ifEmpty { null }
        )
    }

    private fun nameFromUrl(url: String) = url.substringBefore('?').trimEnd('/').substringAfterLast('/').ifEmpty { url }
}
