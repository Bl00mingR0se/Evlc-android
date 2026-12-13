package org.videolan.vlc.media

import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.interfaces.Medialibrary
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.vlc.mediadb.models.TrackVideoLink
import java.text.Normalizer
import java.util.Locale

/**
 * Finds the music video of a song among the videos of the library: nothing leaves the phone, the names are compared as words.
 *
 * What a song and a video are called is cut into words ([tokens]): capitals, accents, punctuation and what only dresses a
 * name ("Official Video", "HD", "feat.", a track number in front of a file name) do not count. A video goes with a song
 * when it has every word of the title of the song ([score]); words that it has on top of them and that are not the name of the
 * artist make it less sure, so "Love Me Do" is not offered as sure for "Love Me".
 * - [candidates] are the videos worth showing to the user (the "Link to video" list),
 * - [companionOf] is the one video that can be offered without asking: the only video in the folder of the song that
 *   is called what the song is called (the "Switch to video" button then shows by itself, see [LinkedMedia.suggested]).
 */
object MusicVideoMatcher {

    private const val TAG = "VLC/MusicVideoMatcher"

    /** A video that may be the music video of a song: [score] is 0 to 100, [sameFolder] is true when it lies next to the song */
    class Candidate(val uri: Uri, val name: String, val score: Int, val sameFolder: Boolean)

    /** From this score on a video is called what the song is called, and nothing else (a video in the folder of the song is then offered without asking) */
    const val CONFIDENT = 90

    /** From this score on a video is shown as a possible match */
    const val POSSIBLE = 60

    private const val SEARCH_LIMIT = 30

    /** Each extra word in the name of the video takes this much off the score */
    private const val EXTRA_WORD_COST = 20

    private val MARKS = Regex("\\p{M}+")
    private val GUEST = Regex("[(\\[]\\s*(?:feat|ft|featuring)\\b[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE)
    private val APOSTROPHE = Regex("['\u2019]")
    private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")
    private val TRACK_NUMBER = Regex("^\\s*\\d{1,3}[\\s._)-]+(?=\\p{L})")

    /** Words that only dress a name */
    private val NOISE = setOf("official", "video", "videoclip", "music", "lyrics", "lyric", "audio", "hd", "hq", "4k", "1080p", "720p", "480p",
            "mv", "clip", "visualizer", "remastered", "remaster", "feat", "ft", "featuring")

    /** The words of a name: lower case, without accents, punctuation and the words that only dress a name. A guest in brackets ("(feat. X)") is left out. */
    fun tokens(text: String): Set<String> {
        val plain = MARKS.replace(Normalizer.normalize(text, Normalizer.Form.NFKD), "")
        val words = NOT_WORD.split(APOSTROPHE.replace(GUEST.replace(plain, " ").lowercase(Locale.ENGLISH), ""))
        val result = LinkedHashSet<String>()
        for (word in words) {
            if (word.isNotEmpty() && word !in NOISE) result.add(word)
        }
        return result
    }

    /** All the words of a name, the words that only dress it included ("lyrics", "audio"): [YouTubeLookup] needs to see what kind of video it is */
    fun rawWords(text: String): Set<String> {
        val plain = MARKS.replace(Normalizer.normalize(text, Normalizer.Form.NFKD), "")
        val result = LinkedHashSet<String>()
        for (word in NOT_WORD.split(APOSTROPHE.replace(plain.lowercase(Locale.ENGLISH), ""))) {
            if (word.isNotEmpty()) result.add(word)
        }
        return result
    }

    /**
     * How well the name of a video fits a song, 0 to 100. 0 when the name lacks a word of the [title]; otherwise 100 minus
     * 20 for every word of the name that is neither in the title nor in the [artist] (the name of the artist in front of
     * the title is expected).
     */
    fun score(title: String, artist: String?, name: String): Int {
        val wanted = tokens(title)
        val found = tokens(name)
        if (wanted.isEmpty() || found.isEmpty()) return 0
        for (word in wanted) {
            if (word !in found) return 0
        }
        val artistWords = if (artist.isNullOrBlank()) emptySet<String>() else tokens(artist)
        var extra = 0
        for (word in found) {
            if (word !in wanted && word !in artistWords) extra++
        }
        return (100 - EXTRA_WORD_COST * extra).coerceAtLeast(0)
    }

    /** A file name without its extension */
    private fun baseName(fileName: String) = fileName.substringBeforeLast('.', fileName)

    /** "01 - Liar" is "Liar": the number of a track in front of a file name is left out (only when a word follows it) */
    fun withoutTrackNumber(name: String) = TRACK_NUMBER.replaceFirst(name, "")

    /** The folder of a file ("file:" addresses only), null for the others (a network share, a document of another app) */
    private fun folderOf(uri: Uri): String? {
        if (uri.scheme != "file") return null
        val path = uri.path ?: return null
        val folder = path.substringBeforeLast('/', "")
        return if (folder.isEmpty()) null else folder
    }

    /**
     * The videos of the library that may go with [audio], the best first: found by the words of the title, then compared
     * with the title and the artist of the song and with its file name. Blocking work is done off the main thread.
     */
    suspend fun candidates(audio: MediaWrapper): List<Candidate> = withContext(Dispatchers.IO) {
        val library = Medialibrary.getInstance()
        if (!library.isStarted) return@withContext emptyList<Candidate>()
        val title = audio.title.orEmpty()
        val songFile = withoutTrackNumber(baseName(audio.fileName.orEmpty()))
        val query = tokens(title).joinToString(" ").ifEmpty { tokens(songFile).joinToString(" ") }
        if (query.isEmpty()) return@withContext emptyList<Candidate>()
        val hits = try {
            library.searchVideo(query, Medialibrary.SORT_DEFAULT, false, false, false, SEARCH_LIMIT, 0)
        } catch (e: Exception) {
            Log.w(TAG, "The library could not be searched for the video of $query", e)
            null
        }
        val artist = audio.artistName
        val songFolder = folderOf(audio.uri)
        val found = ArrayList<Candidate>()
        for (hit in hits.orEmpty()) {
            val uri = hit.uri ?: continue
            val videoFile = withoutTrackNumber(baseName(hit.fileName.orEmpty()))
            val videoTitle = hit.title.orEmpty().ifEmpty { videoFile }
            val points = maxOf(score(title, artist, videoTitle), score(songFile, null, videoFile))
            if (points < POSSIBLE) continue
            val folder = folderOf(uri)
            found.add(Candidate(uri, videoTitle, points, songFolder != null && songFolder == folder))
        }
        found.sortWith(compareByDescending<Candidate> { it.score }.thenByDescending { it.sameFolder }.thenBy { it.name })
        found
    }

    /**
     * The music video that can be offered for [media] without asking, as a link that is not saved yet: the only video next to the song
     * whose name says the same as the song ([CONFIDENT]). Null for anything that is not a song of the library's folders, and when
     * there are two such videos (it is not clear which is meant: the user chooses with "Link to video").
     */
    suspend fun companionOf(media: MediaWrapper): LinkedMedia? {
        if (media.type != MediaWrapper.TYPE_AUDIO) return null
        val sure = candidates(media).filter { it.sameFolder && it.score >= CONFIDENT }
        val only = sure.singleOrNull() ?: return null
        return LinkedMedia(TrackVideoLink(media.uri.toString(), only.uri.toString(), 0L), toVideo = true, suggested = true)
    }
}
