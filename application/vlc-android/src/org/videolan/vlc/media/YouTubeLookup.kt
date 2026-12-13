package org.videolan.vlc.media

import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Looks the official video of a song up on YouTube, only when the user chooses "Look up online" in the "Link to video" list.
 *
 * The phone asks YouTube for its search page (the same page a browser shows: there is no key, no account and no other
 * server in between), reads the videos out of it and puts the likeliest first: the title has the words of the song, the
 * channel is a VEVO or an artist channel, the video is called "official video" and is as long as the song; lyric videos, covers,
 * live versions, remixes and the auto-made "Topic" channels come later. The user then picks the video. Nothing but the
 * words of the search leaves the phone, and nothing is asked when the user did not ask: a song linked to a video file
 * never goes online.
 *
 * YouTube offers no program interface for this without a key and a quota, and it may change the page: then the lookup says that
 * the page could not be read and the user links a file instead ([Answer.Failed]).
 */
object YouTubeLookup {

    private const val TAG = "VLC/YouTubeLookup"
    private const val RESULTS = "https://www.youtube.com/results"

    /** The filter of YouTube that keeps videos (no channels, playlists or shelves) in the results */
    private const val VIDEOS_ONLY = "EgIQAQ%253D%253D"
    private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36"

    /** How many videos the user is shown, and how many when none of them has the words of the song */
    private const val MAX_SHOWN = 6
    private const val FALLBACK_SHOWN = 4

    /** The page is cut off here: how deep the data of YouTube is searched and how many videos are read */
    private const val MAX_DEPTH = 40
    private const val MAX_RAW = 40

    /** The title of a video on YouTube has more words than a file name ("Official Video", the artist, a guest): each extra word takes this much off, at most [MAX_EXTRA_WORDS] of them count */
    private const val EXTRA_WORD_COST = 10
    private const val MAX_EXTRA_WORDS = 5

    private const val VEVO_BONUS = 30
    private const val ARTIST_CHANNEL_BONUS = 10
    private const val ARTIST_BADGE_BONUS = 10
    private const val OFFICIAL_BONUS = 10
    private const val TOPIC_PENALTY = 40
    private const val MAX_PENALTY = 60
    private const val CLOSE_SECONDS = 10L
    private const val NEAR_SECONDS = 30L
    private const val FAR_SECONDS = 60L

    private val ID = Regex("^[A-Za-z0-9_-]{11}$")
    private val BRACKETS = Regex("\\([^)]*\\)|\\[[^\\]]*]")
    private val GUEST_TAIL = Regex("\\s+(?:feat|ft|featuring)\\b.*$", RegexOption.IGNORE_CASE)
    private val SPACES = Regex("\\s+")
    private val MARKERS = arrayOf("var ytInitialData = ", "window[\"ytInitialData\"] = ", "ytInitialData = ")

    /** What makes a video worse than the official one, unless the song itself is called so; each word counts once */
    private val PENALTY: Map<String, Int> = mapOf(
            "lyrics" to 30, "lyric" to 30, "audio" to 30, "visualizer" to 30, "visualiser" to 30,
            "live" to 40, "cover" to 40, "reaction" to 40, "karaoke" to 40, "remix" to 40, "instrumental" to 40,
            "mashup" to 40, "nightcore" to 40, "slowed" to 40, "reverb" to 40, "sped" to 40, "tutorial" to 40, "8d" to 40)

    /** The song that a video is looked for; [lengthMs] is 0 when it is not known */
    class Song(val title: String, val artist: String?, val lengthMs: Long)

    /**
     * The song of a media of the library. A title that is only the name of the file ("03 - Blinding Lights") loses the track number
     * in front of it; the title of a tag is kept as it is ("7 Rings").
     */
    fun songOf(audio: MediaWrapper): Song {
        val title = audio.title.orEmpty()
        val file = audio.fileName.orEmpty().substringBeforeLast('.')
        val name = if (title.isNotEmpty() && title == file) MusicVideoMatcher.withoutTrackNumber(title) else title
        return Song(name, audio.artistName, audio.length)
    }

    /** A video of the results of YouTube; [seconds] is 0 when YouTube does not say how long it is (a live stream) */
    class Video(val id: String, val title: String, val channel: String, val seconds: Int, val artistChannel: Boolean) {

        /** `4:23` or `1:02:03`, null when the length is not known */
        val length: String?
            get() = when {
                seconds <= 0 -> null
                seconds >= 3600 -> String.format(Locale.ENGLISH, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
                else -> String.format(Locale.ENGLISH, "%d:%02d", seconds / 60, seconds % 60)
            }
    }

    /** Why a lookup did not work */
    enum class Problem {
        /** The phone could not reach YouTube */
        NETWORK,

        /** YouTube answered with an error status */
        HTTP,

        /** YouTube answered with a page that holds no data that can be read (it asks for a consent, or it was changed) */
        UNREADABLE
    }

    sealed class Answer {
        /** The videos that may be the music video, the likeliest first */
        class Found(val videos: List<Video>) : Answer()

        /** YouTube answered and the answer holds no video */
        object NothingFound : Answer()

        /** [code] is the HTTP status of [Problem.HTTP] */
        class Failed(val problem: Problem, val code: Int = 0) : Answer()
    }

    private class Page(val code: Int, val body: String)

    private class Ranked(val video: Video, val points: Int, val order: Int)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
    }

    /** Looks the video of [song] up. Blocking work is done off the main thread. */
    suspend fun find(song: Song): Answer = withContext(Dispatchers.IO) {
        val query = searchText(song.title, song.artist)
        if (query.isEmpty()) return@withContext Answer.NothingFound
        val page = try {
            fetch(query)
        } catch (e: IOException) {
            Log.w(TAG, "The search could not be made: " + e.javaClass.simpleName)
            return@withContext Answer.Failed(Problem.NETWORK)
        }
        if (page.code !in 200..299) {
            Log.w(TAG, "YouTube answered with status " + page.code)
            return@withContext Answer.Failed(Problem.HTTP, page.code)
        }
        val videos = parse(page.body)
        if (videos == null) {
            Log.w(TAG, "The data of the page was not found")
            return@withContext Answer.Failed(Problem.UNREADABLE)
        }
        if (videos.isEmpty()) return@withContext Answer.NothingFound
        Answer.Found(rank(song, videos))
    }

    @Throws(IOException::class)
    private fun fetch(query: String): Page {
        val request = Request.Builder()
                .url(RESULTS + "?search_query=" + Uri.encode(query) + "&sp=" + VIDEOS_ONLY)
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "en-US,en;q=0.9")
                // Without this a visitor from some countries gets a page that asks for a consent first
                .header("Cookie", "SOCS=CAI; CONSENT=YES+1")
                .build()
        return client.newCall(request).execute().use { response ->
            Page(response.code, if (response.isSuccessful) response.body?.string().orEmpty() else "")
        }
    }

    // ---- What is typed in the search box ----

    /** The title of a song without what only dresses it: what is in brackets ("(Remastered 2011)") */
    private fun cleanTitle(title: String): String {
        val bare = SPACES.replace(BRACKETS.replace(title, " "), " ").trim()
        return if (bare.isEmpty()) SPACES.replace(title, " ").trim() else bare
    }

    /** The artist without brackets and the guests after "feat."; null when the song has no known artist */
    private fun cleanArtist(artist: String?): String? {
        val name = SPACES.replace(GUEST_TAIL.replace(BRACKETS.replace(artist.orEmpty(), " "), ""), " ").trim()
        if (name.isEmpty() || name.equals("unknown artist", ignoreCase = true) || name.equals("unknown", ignoreCase = true) || name.equals("<unknown>", ignoreCase = true)) return null
        return name
    }

    /** What is typed in the search box of YouTube for the song: the artist, the title and "official video"; empty when the song has no title */
    fun searchText(title: String, artist: String?): String {
        val name = cleanTitle(title)
        if (name.isEmpty()) return ""
        val singer = cleanArtist(artist)
        return if (singer == null) "$name official video" else "$singer $name official video"
    }

    // ---- Which video is the one ----

    /**
     * How well the title of a video has the words of the song, 0 to 100: 0 when a word of the title of the song is missing, otherwise 100
     * less a little for each word that is neither in the title of the song nor in the name of the artist (a title on YouTube dresses
     * the name more than a file does, so this is milder than [MusicVideoMatcher.score]).
     */
    private fun fit(title: String, artist: String?, name: String): Int {
        val wanted = MusicVideoMatcher.tokens(title)
        val found = MusicVideoMatcher.tokens(name)
        if (wanted.isEmpty() || found.isEmpty()) return 0
        for (word in wanted) {
            if (word !in found) return 0
        }
        val artistWords = if (artist == null) emptySet<String>() else MusicVideoMatcher.tokens(artist)
        var extra = 0
        for (word in found) {
            if (word !in wanted && word !in artistWords) extra++
        }
        return 100 - minOf(extra, MAX_EXTRA_WORDS) * EXTRA_WORD_COST
    }

    /**
     * How likely [video] is the official music video of [song], 0 when it does not have every word of the title of the song.
     * Starts from [fit] (the words of the title), then adds and takes off for the channel, the kind of video and the length.
     */
    fun score(song: Song, video: Video): Int {
        val title = cleanTitle(song.title)
        val artist = cleanArtist(song.artist)
        val words = fit(title, artist, video.title)
        if (words <= 0) return 0
        var points = words
        val channel = MusicVideoMatcher.rawWords(video.channel).joinToString("")
        if (channel.endsWith("vevo")) points += VEVO_BONUS
        val artistKey = if (artist == null) "" else MusicVideoMatcher.tokens(artist).joinToString("")
        if (artistKey.isNotEmpty() && channel.contains(artistKey)) points += ARTIST_CHANNEL_BONUS
        if (video.artistChannel) points += ARTIST_BADGE_BONUS
        val named = MusicVideoMatcher.rawWords(video.title)
        if ("official" in named && "video" in named) points += OFFICIAL_BONUS
        val own = HashSet<String>(MusicVideoMatcher.rawWords(title))
        if (artist != null) own.addAll(MusicVideoMatcher.rawWords(artist))
        var penalty = if (channel.endsWith("topic")) TOPIC_PENALTY else 0
        for (word in named) {
            if (word !in own) penalty += PENALTY[word] ?: 0
        }
        points -= minOf(penalty, MAX_PENALTY)
        if (song.lengthMs > 0L && video.seconds > 0) {
            val apart = abs(video.seconds * 1000L - song.lengthMs) / 1000L
            points += when {
                apart <= CLOSE_SECONDS -> 15
                apart <= NEAR_SECONDS -> 5
                apart > FAR_SECONDS -> -20
                else -> 0
            }
        }
        return points.coerceAtLeast(1)
    }

    /**
     * The videos to show the user, the likeliest first (YouTube's own order breaks ties). Videos without the words of the title are
     * left out; when no video has them (the title in the file may be misspelled), the first ones of YouTube are shown as they came.
     */
    fun rank(song: Song, videos: List<Video>): List<Video> {
        val seen = HashSet<String>()
        val ranked = ArrayList<Ranked>()
        for (video in videos) {
            if (!seen.add(video.id)) continue
            ranked.add(Ranked(video, score(song, video), ranked.size))
        }
        ranked.sortWith(compareByDescending<Ranked> { it.points }.thenBy { it.order })
        val good = ranked.filter { it.points > 0 }
        val shown = if (good.isEmpty()) ranked.take(FALLBACK_SHOWN) else good.take(MAX_SHOWN)
        return shown.map { it.video }
    }

    // ---- Reading the page ----

    /** The videos in the data of a search page, in the order of the page; null when the page has no such data */
    internal fun parse(page: String): List<Video>? {
        val data = initialData(page) ?: return null
        val found = ArrayList<Video>()
        collect(data, found, 0)
        return found
    }

    /** The page carries what it shows as one JSON object: `var ytInitialData = {...};` */
    private fun initialData(page: String): JSONObject? {
        for (marker in MARKERS) {
            val at = page.indexOf(marker)
            if (at < 0) continue
            val value = try {
                JSONTokener(page.substring(at + marker.length)).nextValue()
            } catch (e: JSONException) {
                null
            }
            if (value is JSONObject) return value
        }
        return null
    }

    /** Walks the data and collects the video of every `videoRenderer`; the newer `lockupViewModel` of a video is read too */
    private fun collect(node: Any?, into: MutableList<Video>, depth: Int) {
        if (depth > MAX_DEPTH || into.size >= MAX_RAW) return
        when (node) {
            is JSONObject -> {
                val renderer = node.optJSONObject("videoRenderer")
                if (renderer != null) {
                    val video = videoOf(renderer)
                    if (video != null) into.add(video)
                    return
                }
                val lockup = node.optJSONObject("lockupViewModel")
                if (lockup != null) {
                    val video = lockupOf(lockup)
                    if (video != null) into.add(video)
                    return
                }
                for (key in node.keys()) {
                    collect(node.opt(key), into, depth + 1)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collect(node.opt(i), into, depth + 1)
                }
            }
        }
    }

    private fun videoOf(renderer: JSONObject): Video? {
        val id = renderer.optString("videoId")
        if (!ID.matches(id)) return null
        val title = textOf(renderer.optJSONObject("title")) ?: return null
        val channel = textOf(renderer.optJSONObject("ownerText"))
                ?: textOf(renderer.optJSONObject("longBylineText"))
                ?: textOf(renderer.optJSONObject("shortBylineText"))
                ?: ""
        val seconds = secondsOf(textOf(renderer.optJSONObject("lengthText")))
        // The musical note next to the name of the channel of an artist
        val badges = renderer.optJSONArray("ownerBadges")?.toString().orEmpty()
        return Video(id, title, channel, seconds, badges.contains("VERIFIED_ARTIST"))
    }

    private fun lockupOf(lockup: JSONObject): Video? {
        if (lockup.optString("contentType") != "LOCKUP_CONTENT_TYPE_VIDEO") return null
        val id = lockup.optString("contentId")
        if (!ID.matches(id)) return null
        val meta = lockup.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel") ?: return null
        val title = meta.optJSONObject("title")?.optString("content")?.trim().orEmpty()
        if (title.isEmpty()) return null
        val rows = meta.optJSONObject("metadata")?.optJSONObject("contentMetadataViewModel")?.optJSONArray("metadataRows")
        val channel = rows?.optJSONObject(0)?.optJSONArray("metadataParts")?.optJSONObject(0)?.optJSONObject("text")?.optString("content")?.trim().orEmpty()
        return Video(id, title, channel, 0, false)
    }

    /** A text of the data of YouTube: either `simpleText`, or the pieces of `runs` put together */
    private fun textOf(node: JSONObject?): String? {
        if (node == null) return null
        if (!node.isNull("simpleText")) {
            val simple = node.optString("simpleText").trim()
            if (simple.isNotEmpty()) return simple
        }
        val runs = node.optJSONArray("runs") ?: return null
        val text = StringBuilder()
        for (i in 0 until runs.length()) {
            val run = runs.optJSONObject(i) ?: continue
            if (!run.isNull("text")) text.append(run.optString("text"))
        }
        return text.toString().trim().ifEmpty { null }
    }

    /** `4:23` is 263 and `1:02:03` is 3723; 0 for anything else (a live stream has no length) */
    private fun secondsOf(text: String?): Int {
        if (text == null) return 0
        var total = 0
        for (part in text.split(':')) {
            val number = part.trim().toIntOrNull() ?: return 0
            total = total * 60 + number
        }
        return total
    }
}
