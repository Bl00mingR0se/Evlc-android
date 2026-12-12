package org.videolan.vlc.util

import android.net.Uri
import org.videolan.medialibrary.interfaces.media.MediaWrapper

/**
 * The title of an entry of a playlist file (XSPF, M3U, PLS...) that has none.
 *
 * libvlc names such an entry with its address, and the library takes that for a title (it only drops it for the address of a
 * stream, see MediaWrapper.getMetaTitle): the queue shows "http://host/music/track%2001.mp3" where the name of the file, "track 01",
 * is meant. [fill] gives a new entry the name of the file that its address ends with (the host when there is no file), and [keep]
 * gives it back after the tags of the media were read again, which brings the address back.
 *
 * It is kept in the app, and not in the medialibrary package: the release build uses that package as it was published, not the
 * copy of its sources that is in this repository.
 */
object EntryTitle {
    /** Set on the media whose title was made from its address; the flags of the library are the bits up to 0x40 */
    const val FLAG_FROM_ADDRESS = 0x1000

    /** The longest extension that is cut from the name of a file: ".m3u8" and ".flac" are, ".archive" is not */
    private const val MAX_EXTENSION = 5

    /** To call for an entry that was just read from a playlist file: it gets a title from its address when it has none */
    fun fill(media: MediaWrapper) {
        val location = media.location ?: return
        if (!isMissing(media.title, location)) return
        val name = nameOf(location) ?: return
        set(media, name)
        media.addFlags(FLAG_FROM_ADDRESS)
    }

    /** To call after the tags of a media were read again: an entry whose title was made from its address gets it back */
    fun keep(media: MediaWrapper) {
        if (!media.hasFlag(FLAG_FROM_ADDRESS)) return
        val location = media.location ?: return
        val name = nameOf(location) ?: return
        set(media, name)
    }

    /** Both titles are set: the one that is shown comes from the display title as soon as it is not empty */
    private fun set(media: MediaWrapper, name: String) {
        media.title = name
        media.setDisplayTitle(name)
    }

    /**
     * @return true when [title] is no title: it is empty, or it is the address itself (what libvlc names an entry that has none)
     */
    internal fun isMissing(title: String?, location: String): Boolean {
        if (title.isNullOrBlank()) return true
        return title == location || Uri.decode(title) == Uri.decode(location)
    }

    /**
     * @return the name of the file that the address ends with, without its extension and without the query that follows it; the
     * host of the address when it has no file; null when there is neither
     */
    internal fun nameOf(location: String): String? {
        if (location.isBlank()) return null
        val uri = Uri.parse(location.trim())
        val last = uri.lastPathSegment?.trim()
        if (last.isNullOrEmpty()) return uri.host?.trim()?.takeIf { it.isNotEmpty() }
        return withoutExtension(last).takeIf { it.isNotEmpty() }
    }

    /** ".mp3" is an extension; ".hidden", ".2" (a version number) and a long ending are not */
    private fun withoutExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return name
        val extension = name.substring(dot + 1)
        if (extension.isEmpty() || extension.length > MAX_EXTENSION) return name
        if (!extension.all { it.isLetterOrDigit() } || !extension.any { it.isLetter() }) return name
        return name.substring(0, dot).trim()
    }
}
