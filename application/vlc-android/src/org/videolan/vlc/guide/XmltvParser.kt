package org.videolan.vlc.guide

import android.util.Log
import android.util.Xml
import org.videolan.vlc.util.StreamSafety
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.IOException
import java.io.InputStream
import java.util.GregorianCalendar
import java.util.TimeZone

/** What was read from an XMLTV listing. */
class XmltvResult(
        /** The programmes of each wanted channel, by lower-case channel id, sorted by start time */
        val programmes: Map<String, List<Programme>>,
        /** [normalizeName] of a display name -> lower-case channel id, for the wanted channels */
        val idByName: Map<String, String>
)

/**
 * Reads an XMLTV listing (`<channel>` and `<programme>` elements) as a stream.
 * Listings can be very large, so only the wanted channels and the wanted period are kept.
 *
 * A listing belongs to whoever runs its address, so the parser is hardened: the DOCTYPE is not processed (no entity is
 * expanded, no external one is fetched) and a listing that declares entities is not read at all, what is kept of a
 * programme is cut to a length that can be shown, and no channel keeps more than [MAX_PROGRAMMES_PER_CHANNEL] of them.
 */
object XmltvParser {

    private const val TAG = "VLC/XmltvParser"
    private const val DEFAULT_LENGTH = 30 * 60_000L
    private const val MAX_TITLE = 300
    private const val MAX_DESCRIPTION = 4000
    private const val MAX_PROGRAMMES_PER_CHANNEL = 2000

    /**
     * @param wantedIds lower-case XMLTV channel ids (the `tvg-id` of the playlist channels)
     * @param wantedNames [normalizeName] of the playlist channel names, to find channels whose id does not match
     * @param from the start of the period to keep, milliseconds since the epoch
     * @param until the end of the period to keep
     */
    fun parse(input: InputStream, wantedIds: Set<String>, wantedNames: Set<String>, from: Long, until: Long): XmltvResult {
        val matched = HashSet<String>()
        val idByName = HashMap<String, String>()
        val programmes = HashMap<String, MutableList<Programme>>()
        try {
            val parser = Xml.newPullParser()
            // android.util.Xml turns the processing of the DOCTYPE on: it is turned off, an XMLTV listing has no use for it
            try {
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            } catch (e: XmlPullParserException) {
                Log.w(TAG, "The parser cannot turn off the processing of the DOCTYPE", e)
            }
            parser.setInput(input, null)
            if (!isSafeProlog(parser)) {
                Log.w(TAG, "The listing declares entities, it is not read")
                return XmltvResult(emptyMap(), emptyMap())
            }
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    if (parser.name == "channel") {
                        readChannel(parser, wantedIds, wantedNames, matched, idByName)
                    } else if (parser.name == "programme") {
                        readProgramme(parser, wantedIds, matched, from, until, programmes)
                    }
                }
                event = parser.next()
            }
        } catch (e: XmlPullParserException) {
            // A broken listing still gives what was read before the error
            Log.w(TAG, "The listing is not valid XML, keeping what was read", e)
        } catch (e: IOException) {
            Log.w(TAG, "The listing could not be read to the end, keeping what was read", e)
        }
        for (list in programmes.values) list.sortBy { it.start }
        return XmltvResult(programmes, idByName)
    }

    private fun readChannel(
            parser: XmlPullParser,
            wantedIds: Set<String>,
            wantedNames: Set<String>,
            matched: MutableSet<String>,
            idByName: MutableMap<String, String>
    ) {
        val id = parser.getAttributeValue(null, "id")?.trim()?.lowercase()
        val names = ArrayList<String>()
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth) && event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "display-name") {
                names.add(parser.nextText().trim())
            }
            event = parser.next()
        }
        if (id.isNullOrEmpty()) return
        if (id in wantedIds || names.any { normalizeName(it) in wantedNames }) {
            matched.add(id)
            for (name in names) idByName[normalizeName(name)] = id
        }
    }

    private fun readProgramme(
            parser: XmlPullParser,
            wantedIds: Set<String>,
            matched: Set<String>,
            from: Long,
            until: Long,
            out: MutableMap<String, MutableList<Programme>>
    ) {
        val channel = parser.getAttributeValue(null, "channel")?.trim()?.lowercase()
        val start = parseTime(parser.getAttributeValue(null, "start"))
        val stop = parseTime(parser.getAttributeValue(null, "stop"))
        val end = if (stop > start) stop else start + DEFAULT_LENGTH
        val keep = !channel.isNullOrEmpty() && start >= 0 && (channel in matched || channel in wantedIds) && end >= from && start <= until
        var title: String? = null
        var subTitle: String? = null
        var description: String? = null
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth) && event != XmlPullParser.END_DOCUMENT) {
            if (keep && event == XmlPullParser.START_TAG) {
                if (parser.name == "title" && title == null) {
                    title = parser.nextText().trim()
                } else if (parser.name == "sub-title" && subTitle == null) {
                    subTitle = parser.nextText().trim()
                } else if (parser.name == "desc" && description == null) {
                    description = parser.nextText().trim()
                }
            }
            event = parser.next()
        }
        if (keep && channel != null) {
            val list = out.getOrPut(channel) { ArrayList() }
            if (list.size < MAX_PROGRAMMES_PER_CHANNEL) {
                list.add(Programme(start, end, StreamSafety.cleanText(title, MAX_TITLE) ?: "?", StreamSafety.cleanText(description, MAX_DESCRIPTION),
                        StreamSafety.cleanText(subTitle, MAX_TITLE)))
            }
        }
    }

    /**
     * Reads the start of the listing, up to its first element, and tells whether it is fine to go on: a DOCTYPE that
     * declares entities (`<!ENTITY ...>`) is how an entity expansion bomb or a read of a file of the device is written,
     * and no XMLTV listing has a reason to have one. A DOCTYPE that only names the DTD (`<!DOCTYPE tv SYSTEM "xmltv.dtd">`),
     * as many listings do, is fine: it is not processed, the DTD is never fetched.
     */
    private fun isSafeProlog(parser: XmlPullParser): Boolean {
        var event = parser.eventType
        while (event != XmlPullParser.START_TAG && event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.DOCDECL && (parser.text ?: "").contains("<!ENTITY", ignoreCase = true)) return false
            event = parser.nextToken()
        }
        return true
    }

    /**
     * XMLTV times look like `20261206120000 +0100`: the seconds and the offset are optional (no offset means UTC).
     * @return milliseconds since the epoch, or -1 when [text] is not a time
     */
    fun parseTime(text: String?): Long {
        if (text == null) return -1L
        val s = text.trim()
        if (s.length < 12) return -1L
        return try {
            val year = s.substring(0, 4).toInt()
            val month = s.substring(4, 6).toInt()
            val day = s.substring(6, 8).toInt()
            val hour = s.substring(8, 10).toInt()
            val minute = s.substring(10, 12).toInt()
            val hasSeconds = s.length >= 14 && s[12].isDigit() && s[13].isDigit()
            val second = if (hasSeconds) s.substring(12, 14).toInt() else 0
            val rest = s.substring(if (hasSeconds) 14 else 12).trim().replace(":", "")
            var offsetMinutes = 0
            if (rest.length >= 5 && (rest[0] == '+' || rest[0] == '-')) {
                val minutes = rest.substring(1, 3).toInt() * 60 + rest.substring(3, 5).toInt()
                offsetMinutes = if (rest[0] == '-') -minutes else minutes
            }
            val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC"))
            calendar.clear()
            calendar.set(year, month - 1, day, hour, minute, second)
            calendar.timeInMillis - offsetMinutes * 60_000L
        } catch (e: NumberFormatException) {
            -1L
        }
    }
}
