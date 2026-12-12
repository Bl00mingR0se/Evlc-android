package org.videolan.vlc.util

import org.videolan.medialibrary.interfaces.media.MediaWrapper
import java.util.Locale

// A song and an episode of a podcast are told apart by their length: 15 minutes without an album, one hour with one
private const val PODCAST_THRESHOLD = 900_000L
private const val PODCAST_ABSOLUTE = 3_600_000L

/** The genres that name speech: a file of one of them is a podcast whatever its length or its place */
private val SPEECH_GENRES = setOf("podcast", "audiobooks", "audiobook", "speech", "vocal")

// What says that a long audio file is music (a DJ mix, a long piece, a tracker or chiptune file), not a podcast
private val MUSIC_EXTENSIONS = setOf(
        "mod", "xm", "it", "s3m", "mtm", "669", "med", "okt", "stm", "ult", "far", "amf", "ams", "dbm", "dsm", "mdl", "psm", "umx",
        "nsf", "nsfe", "spc", "sid", "gbs", "vgm", "vgz", "gym", "hes", "kss", "ay", "sap", "sndh", "ym", "ahx", "hvl", "mid", "midi")
private val MUSIC_GENRES = setOf(
        "chiptune", "chip music", "tracker", "tracker music", "video game music", "game", "soundtrack", "score",
        "electronic", "electronica", "ambient", "techno", "house", "trance", "dance", "dubstep", "drum & bass", "drum and bass",
        "dj mix", "dj set", "mix", "synthwave", "lo-fi", "lofi", "downtempo", "idm", "classical", "jazz", "rock", "pop", "metal",
        "hip-hop", "hip hop", "blues", "folk", "country", "reggae", "funk", "soul", "r&b", "new age", "instrumental", "experimental", "industrial")
private val MUSIC_FOLDERS = setOf(
        "music", "mixes", "mixtapes", "dj sets", "djsets", "albums", "soundtracks", "ost", "chiptune", "chiptunes", "tracker", "trackers", "tracker music")

/**
 * Whether the media is an episode of a podcast (or an audiobook): what the library wrapper calls a podcast, except that the
 * length alone does not make one. MediaWrapper.isPodcast says that any audio over an hour, or over 15 minutes without an album,
 * is a podcast, and gives a DJ mix, a long piece or a chiptune and tracker file the behaviours of a podcast (the "mark as played"
 * choice, the resume position, the podcast buttons of the media session). Here the length still counts, but not when the file
 * says that it is music: see [looksLikeMusic].
 *
 * It is kept in the app, and not in the medialibrary package: the release build uses that package as it was published, not the copy
 * of its sources that is in this repository.
 */
val MediaWrapper.isPodcastEpisode: Boolean
    get() {
        if (type != MediaWrapper.TYPE_AUDIO) return false
        val tag = genre?.lowercase(Locale.ROOT)
        if (tag != null && tag in SPEECH_GENRES) return true
        val ofPodcastLength = length > PODCAST_ABSOLUTE || (albumName.isNullOrEmpty() && length > PODCAST_THRESHOLD)
        return ofPodcastLength && !looksLikeMusic(tag, uri?.path)
    }

/**
 * Whether the tags or the place of a file say that it is music: a tracker or chiptune format, a genre of music, or a folder of
 * music (but a folder of podcasts or audiobooks, even inside the music folder, says nothing).
 *
 * @param genre the genre in lower case, null for none
 * @param path the path of the file, null when it has none
 */
internal fun looksLikeMusic(genre: String?, path: String?): Boolean {
    val lower = path?.lowercase(Locale.ROOT)
    if (lower != null) {
        val dot = lower.lastIndexOf('.')
        if (dot >= 0 && dot > lower.lastIndexOf('/') && lower.substring(dot + 1) in MUSIC_EXTENSIONS) return true
    }
    if (genre != null && genre in MUSIC_GENRES) return true
    if (lower == null) return false
    // the folders: the last part of the path is the name of the file
    val parts = lower.split('/')
    var music = false
    for (i in 0 until parts.size - 1) {
        val folder = parts[i]
        if (folder.contains("podcast") || folder.contains("audiobook") || folder.contains("audio book")) return false
        if (folder in MUSIC_FOLDERS) music = true
    }
    return music
}
