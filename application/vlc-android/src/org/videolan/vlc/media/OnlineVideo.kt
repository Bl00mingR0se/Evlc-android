package org.videolan.vlc.media

import android.net.Uri

/**
 * A music video that lives on YouTube. It is linked to a song the way a video file is ([TrackVideoLinks]): the video of the link
 * is the address `https://www.youtube.com/watch?v=<id>`, and the title that was shown when the user chose it is kept after the
 * `#`, so the link can be named without asking YouTube again. Such a link is never opened by the player of the app: the
 * "Switch to video" button starts [org.videolan.vlc.gui.video.OnlineVideoActivity] for it.
 */
object OnlineVideo {

    private const val WATCH = "https://www.youtube.com/watch?v="

    private val WATCH_ADDRESS = Regex("^https?://(?:www\\.|m\\.|music\\.)?youtube\\.com/watch\\?(?:[^#]*&)?v=([A-Za-z0-9_-]{11})(?:[&#].*)?$", RegexOption.IGNORE_CASE)
    private val SHORT_ADDRESS = Regex("^https?://youtu\\.be/([A-Za-z0-9_-]{11})(?:[?#].*)?$", RegexOption.IGNORE_CASE)

    /** The id of the YouTube video at [url], or null when [url] is not the address of one */
    fun idOf(url: String): String? {
        val found = WATCH_ADDRESS.find(url) ?: SHORT_ADDRESS.find(url) ?: return null
        return found.groupValues[1]
    }

    /** Whether [url] is the address of a YouTube video */
    fun isLink(url: String): Boolean = idOf(url) != null

    /** The address that is saved in the link of video [id]; the [title] is kept after the `#` */
    fun linkFor(id: String, title: String?): String {
        val name = title?.trim().orEmpty()
        return if (name.isEmpty()) WATCH + id else WATCH + id + "#" + Uri.encode(name)
    }

    /** The title that [linkFor] saved in [url], null when there is none */
    fun titleOf(url: String): String? {
        val at = url.indexOf('#')
        if (at < 0 || at == url.length - 1) return null
        return Uri.decode(url.substring(at + 1)).trim().ifEmpty { null }
    }
}
