package org.videolan.vlc.guide

/** One channel of an `#EXTM3U` playlist. */
data class GuideChannel(
        val name: String,
        /** What the player opens for this channel */
        val url: String,
        /** `tvg-id`: the id of the channel in the XMLTV listing */
        val tvgId: String?,
        val tvgName: String?,
        /** `tvg-logo`: the URL of the channel logo */
        val logo: String?,
        /** `group-title` (or `#EXTGRP`): the category of the channel */
        val group: String?,
        /** `catchup`: how the provider offers programmes that already aired (`default`, `append`, `shift`...), as written in the playlist */
        val catchup: String? = null,
        /** `catchup-source`: the template of the address of such a programme, as written in the playlist: it is not an address to open as it is */
        val catchupSource: String? = null,
        /** `catchup-days`: how many days back the provider keeps programmes */
        val catchupDays: Int? = null,
        /** What the guide calls the channel by: `tvg-chno` of the playlist, or when it has none the place of the channel in the playlist */
        val number: String? = null
)

/** One entry of an XMLTV listing. Times are milliseconds since the epoch. */
data class Programme(
        val start: Long,
        val stop: Long,
        val title: String,
        val description: String?,
        /** `sub-title`: the title of the episode, when the listing has one */
        val subTitle: String? = null
) {
    /** The show and, after a colon, its episode when the listing has one: `NBA Basketball: Portland Trail Blazers at Minnesota Timberwolves` */
    val displayTitle: String
        get() {
            val episode = subTitle
            if (episode.isNullOrEmpty() || title.contains(episode, ignoreCase = true)) return title
            return "$title: $episode"
        }
}

/** A channel name reduced to its letters and digits in lower case, so that "BBC One HD" and "bbc-one hd" match. */
fun normalizeName(name: String): String = name.lowercase().filter { it.isLetterOrDigit() }
