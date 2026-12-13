/*
 * ************************************************************************
 *  StreamBadges.kt
 * *************************************************************************
 * E-VLC: the small tags (HDR, DV, 10-Bit, Atmos, ASS) that the rows of the file browser show after their description.
 *
 * Where they come from, honestly: the rows of a folder are made without opening the files (opening every file of a folder to
 * read its streams would make the list slow and, on a network, unusable). So the tags are read from the NAME of the file, which
 * is how files that carry these formats are usually named ("Movie.2160p.UHD.BluRay.DV.HDR10.Atmos.mkv"), and a file whose name
 * says nothing gets no tag even when its streams are HDR. The tag ASS is the one that does not come from the name: it is shown
 * when a subtitle file of that kind (.ass or .ssa) with the same name sits in the same folder.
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

package org.videolan.vlc.gui.browser

import java.util.Locale

object StreamBadges {

    const val HDR = "HDR"
    const val DOLBY_VISION = "DV"
    const val TEN_BIT = "10-Bit"
    const val ATMOS = "Atmos"
    const val ASS = "ASS"

    /** Everything that is not a letter, a digit or a plus (HDR10+) separates two words of a name */
    private val separators = Regex("[^a-z0-9+]+")

    private val hdrWords = setOf("hdr", "hdr10", "hdr10+", "hdr10plus", "hlg")
    private val dolbyVisionWords = setOf("dv", "dovi", "dolbyvision")
    private val tenBitWords = setOf("10bit", "10bits", "hi10", "hi10p", "main10")

    /** The extensions of the subtitle files that the tag ASS stands for */
    private val assExtensions = setOf("ass", "ssa")

    /**
     * The tags that the name of a file announces, in the order HDR, DV, 10-Bit, Atmos.
     *
     * @param name the name of the file, with or without its extension
     */
    fun fromName(name: String?): List<String> {
        if (name.isNullOrEmpty()) return emptyList()
        val words = name.lowercase(Locale.ENGLISH).split(separators).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val tags = ArrayList<String>(4)
        if (words.any { it in hdrWords }) tags.add(HDR)
        if (words.any { it in dolbyVisionWords } || hasPair(words, "dolby", "vision")) tags.add(DOLBY_VISION)
        if (words.any { it in tenBitWords } || hasPair(words, "10", "bit") || hasPair(words, "10", "bits")) tags.add(TEN_BIT)
        if ("atmos" in words) tags.add(ATMOS)
        return tags
    }

    private fun hasPair(words: List<String>, first: String, second: String): Boolean {
        for (i in 0 until words.size - 1) if (words[i] == first && words[i + 1] == second) return true
        return false
    }

    /** The name of a file without its extension ("Movie.2160p.mkv" gives "Movie.2160p") */
    fun withoutExtension(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) else fileName
    }

    /** Whether a name is the one of an ASS or SSA subtitle file */
    fun isAssFile(fileName: String): Boolean {
        val dot = fileName.lastIndexOf('.')
        return dot > 0 && fileName.substring(dot + 1).lowercase(Locale.ENGLISH) in assExtensions
    }

    /**
     * What the names of the ASS and SSA files of a folder say about its videos: every start of such a name that ends before a dot.
     * "Movie.en.forced.ass" gives "movie.en.forced", "movie.en" and "movie", so the video "Movie.mkv" finds it with the key "movie".
     *
     * @param fileNames the names of the files of the folder
     */
    fun assKeys(fileNames: Collection<String>): Set<String> {
        val keys = HashSet<String>()
        for (fileName in fileNames) {
            if (!isAssFile(fileName)) continue
            var key = withoutExtension(fileName).lowercase(Locale.ENGLISH)
            while (key.isNotEmpty()) {
                keys.add(key)
                val dot = key.lastIndexOf('.')
                if (dot <= 0) break
                key = key.substring(0, dot)
            }
        }
        return keys
    }

    /** Whether a video has an ASS or SSA subtitle file next to it, given the keys of [assKeys] */
    fun hasAss(videoFileName: String, assKeys: Set<String>): Boolean =
            assKeys.isNotEmpty() && withoutExtension(videoFileName).lowercase(Locale.ENGLISH) in assKeys
}
