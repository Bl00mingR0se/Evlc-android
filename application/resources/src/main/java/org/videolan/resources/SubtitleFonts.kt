/*
 * ************************************************************************
 *  SubtitleFonts.kt
 * *************************************************************************
 * E-VLC: finds out which fonts libvlc can use to draw Chinese, Japanese and Korean subtitles on this device.
 *
 * libvlc's text renderer does not take a font FILE on Android. Its font option holds a font family NAME that is looked up
 * in the system font list (/system/etc/fonts.xml; the files are the ones of /system/fonts, regular and bold weights only,
 * and of a font collection it only ever opens the first font). The characters that family does not have are searched,
 * one by one, in the families of that list that have no name (the system fallback fonts), which is where the Chinese,
 * Japanese and Korean fonts of Android are. A file path handed to the font option would be taken for the name of a family
 * nobody has: libvlc would drop its usual font for it, and gain nothing.
 *
 * So this reads the same list in the same way, says whether such a font is reachable through it, and gives libvlc a family
 * name only when a font of that kind can be reached by that name alone. The result is kept in the settings, for as long
 * as the system fonts stay the same.
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 * **************************************************************************
 */

package org.videolan.resources

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream

object SubtitleFonts {
    private const val TAG = "VLC/SubtitleFonts"

    private const val FONT_DIR = "/system/fonts"
    private const val FONT_LIST = "/system/etc/fonts.xml"

    /** The scan is kept in the settings under this key */
    private const val KEY_SCAN = "subtitle_font_scan"

    /** The usual font files for Chinese, Japanese and Korean text and, last, a Latin one: best first */
    private val CANDIDATES = listOf("NotoSansCJK-Regular.ttc", "NotoSansJP-Regular.otf", "NotoSansKR-Regular.otf", "DroidSansFallback.ttf", "NotoSans-Regular.ttf")

    /** The language and script tags of the system font list that stand for Chinese, Japanese and Korean text */
    private val CJK_TAGS = setOf("ja", "ko", "zh", "jpan", "kore", "hans", "hant", "hani", "hira", "kana", "hang", "bopo")

    /**
     * @property key what the system fonts were when this was worked out
     * @property present the usual font files that are in /system/fonts, best first
     * @property fallbacks the Chinese, Japanese and Korean font files that libvlc reaches through the fallback families
     * of the system font list, best first
     * @property family the name of a family of the system font list that has such a font and is no fallback family: the
     * only way to reach that font is to give libvlc that name. Null if there is none.
     * @property listRead false if the system font list is not there to be read
     */
    class Scan(val key: String, val present: List<String>, val fallbacks: List<String>, val family: String?, val listRead: Boolean)

    /** A regular or bold font of the system font list: the family it belongs to (null for a fallback family), the languages of the family and the file */
    private class Entry(val family: String?, val lang: String?, val file: String)

    /**
     * The font family name to give libvlc's font option, or null to leave the choice of the fonts to libvlc.
     * When libvlc reaches a Chinese, Japanese or Korean font through its fallback families it needs no help,
     * and the usual font of the subtitles stays the main one.
     */
    fun libvlcFamily(prefs: SharedPreferences): String? {
        val fonts = scan(prefs)
        return if (fonts.fallbacks.isEmpty()) fonts.family else null
    }

    /** What the settings show about the fonts for Chinese, Japanese and Korean subtitles */
    fun describe(context: Context, prefs: SharedPreferences): String {
        val fonts = scan(prefs)
        val status = when {
            !fonts.listRead -> context.getString(R.string.subtitles_font_info_no_list)
            fonts.fallbacks.isNotEmpty() -> context.getString(R.string.subtitles_font_info_fallback, fonts.fallbacks.joinToString(", "))
            fonts.family != null -> context.getString(R.string.subtitles_font_info_family, fonts.family)
            else -> context.getString(R.string.subtitles_font_info_none)
        }
        val files = if (fonts.present.isEmpty()) context.getString(R.string.subtitles_font_info_no_files) else fonts.present.joinToString(", ")
        return context.getString(R.string.subtitles_font_info_summary, status, files)
    }

    /** What the system fonts offer: read from the settings, or scanned (and kept in the settings) if the system fonts are not the ones it was worked out for */
    fun scan(prefs: SharedPreferences): Scan {
        val key = "${Build.FINGERPRINT}|${File(FONT_LIST).lastModified()}"
        parse(prefs.getString(KEY_SCAN, null), key)?.let { return it }
        val result = try {
            scanNow(key)
        } catch (t: Throwable) {
            // not kept: it is tried again next time
            Log.w(TAG, "Cannot scan the system fonts", t)
            return Scan(key, emptyList(), emptyList(), null, false)
        }
        prefs.edit().putString(KEY_SCAN, format(result)).apply()
        Log.i(TAG, "System fonts: in $FONT_DIR ${result.present}, fallback fonts for Chinese, Japanese and Korean ${result.fallbacks}, " +
                "family ${result.family ?: "none"}, font list read ${result.listRead}")
        return result
    }

    private fun scanNow(key: String): Scan {
        val present = CANDIDATES.filter { isFile(it) }
        val entries = readList() ?: return Scan(key, present, emptyList(), null, false)
        // libvlc only loads files of /system/fonts
        val usable = entries.filter { isCjk(it) && isFile(it.file) }
        val fallbacks = usable.filter { it.family == null }.map { it.file }.distinct().sortedBy { rank(it) }
        val family = usable.filter { it.family != null }.sortedBy { rank(it.file) }.firstOrNull()?.family
        return Scan(key, present, fallbacks, family, true)
    }

    private fun isFile(name: String): Boolean {
        val file = File(FONT_DIR, name)
        return file.isFile && file.length() > 0
    }

    /** The place of a font file in the list of the usual ones: the lower, the better */
    private fun rank(file: String): Int {
        val index = CANDIDATES.indexOf(file)
        return if (index < 0) CANDIDATES.size else index
    }

    private fun isCjk(entry: Entry): Boolean {
        val tags = entry.lang?.lowercase()?.split(',', ' ', '-', '_').orEmpty()
        return tags.any { it in CJK_TAGS } || entry.file.contains("CJK", ignoreCase = true) || entry.file in CANDIDATES.take(4)
    }

    /**
     * The fonts of the system font list that libvlc loads: the regular (400) and bold (700) ones.
     * Null if the list is not there.
     */
    private fun readList(): List<Entry>? {
        val list = File(FONT_LIST)
        if (!list.isFile) return null
        val entries = ArrayList<Entry>()
        FileInputStream(list).use { input ->
            val parser = Xml.newPullParser()
            parser.setInput(input, null)
            var family: String? = null
            var lang: String? = null
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "family") {
                    val name = parser.getAttributeValue(null, "name")
                    family = if (name.isNullOrEmpty()) null else name
                    lang = parser.getAttributeValue(null, "lang")
                } else if (event == XmlPullParser.END_TAG && parser.name == "family") {
                    family = null
                    lang = null
                } else if (event == XmlPullParser.START_TAG && parser.name == "font") {
                    val weight = parser.getAttributeValue(null, "weight")?.toIntOrNull() ?: 0
                    val file = readFontFile(parser)
                    if ((weight == 400 || weight == 700) && file.isNotEmpty()) entries.add(Entry(family, lang, file))
                }
                event = parser.next()
            }
        }
        return entries
    }

    /** The file name in a font element: its text, with whatever elements (the variation axes) come along. Leaves the parser on the end of the element. */
    private fun readFontFile(parser: XmlPullParser): String {
        val name = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.TEXT -> if (depth == 1) name.append(parser.text)
                XmlPullParser.END_DOCUMENT -> depth = 0
            }
        }
        return name.toString().trim()
    }

    private fun format(fonts: Scan): String =
            listOf(fonts.key, fonts.present.joinToString(","), fonts.fallbacks.joinToString(","), fonts.family.orEmpty(), if (fonts.listRead) "1" else "0").joinToString("\n")

    /** The scan kept in the settings, if it was worked out for the system fonts of [key] */
    private fun parse(text: String?, key: String): Scan? {
        if (text == null) return null
        val parts = text.split("\n")
        if (parts.size != 5 || parts[0] != key) return null
        return Scan(key, split(parts[1]), split(parts[2]), if (parts[3].isEmpty()) null else parts[3], parts[4] == "1")
    }

    private fun split(text: String): List<String> = if (text.isEmpty()) emptyList() else text.split(",")
}
