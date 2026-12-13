package org.videolan.vlc.guide

import android.net.Uri
import android.util.Log
import androidx.core.text.HtmlCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Looks a show of the guide up on the internet, only when the user asks for its summary. The guide has the title, the
 * times and often a short text, so the title is searched on TVmaze (tvmaze.com: free, no account, no key) and then the
 * episode of that series that aired on the day of the show. Nothing else leaves the device: not the channel, not the
 * address of the stream. TVmaze lists series, so films and local shows are often not found.
 * The data of TVmaze is licensed CC BY-SA 4.0: the summary names TVmaze as its source.
 */
object ProgrammeLookup {

    private const val TAG = "VLC/ProgrammeLookup"
    private const val API = "https://api.tvmaze.com"
    private const val USER_AGENT = "E-VLC (unofficial VLC for Android fork)"
    private const val DAY_MS = 24 * 60 * 60_000L

    /** How many answers are kept: asking again for the same show of the same day does not ask TVmaze again */
    private const val MAX_CACHED = 32

    /** What TVmaze knows about a show of the guide */
    class Summary(
            /** The series, as TVmaze names it, and the year it began */
            val series: String,
            val year: String?,
            /** The episode that aired on the day of the show, when TVmaze has one */
            val episode: String?,
            val season: Int?,
            val number: Int?,
            /** The day the episode aired, as `2026-12-12` */
            val airDate: String?,
            /** What the episode is about as plain text; when it has no text, what the series is about */
            val text: String?,
            /** [text] is about the series, not about the episode */
            val ofSeries: Boolean
    )

    sealed class Answer {
        class Found(val summary: Summary) : Answer()

        /** TVmaze answered and has no series with this title */
        object NotFound : Answer()

        /** TVmaze could not be reached or its answer could not be read */
        object Unavailable : Answer()
    }

    /** What is not part of the name of a show: `(HD)`, `(2005)`, `[Live]` */
    private val NOTES = Regex("\\([^)]*\\)|\\[[^\\]]*]")

    /** `S12E04` and `S12 E4` */
    private val EPISODE_MARK = Regex("\\bS\\d{1,2}\\s?E\\d{1,3}\\b", RegexOption.IGNORE_CASE)
    private val SPACES = Regex("\\s+")
    private val LEADING_THE = Regex("^the\\s+", RegexOption.IGNORE_CASE)

    /** Where the name of the series ends in a title like `Show: The episode` or `Show - The episode` */
    private val SEPARATOR = Regex(":\\s| - ")

    private val cache = HashMap<String, Answer>()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .build()
    }

    /** Looks the show up. The answer of a lookup that worked is kept, one that could not be done is asked again next time. */
    suspend fun find(programme: Programme): Answer = withContext(Dispatchers.IO) {
        val names = candidates(programme.title)
        if (names.isEmpty()) return@withContext Answer.NotFound
        val key = titleKey(names[0]) + "|" + dayOf(programme.start)
        val known = synchronized(cache) { cache[key] }
        if (known != null) return@withContext known
        val answer: Answer = try {
            lookUp(names, programme.start)
        } catch (e: IOException) {
            Log.w(TAG, "The lookup failed: " + e.javaClass.simpleName)
            Answer.Unavailable
        } catch (e: JSONException) {
            Log.w(TAG, "The answer could not be read: " + e.message)
            Answer.Unavailable
        }
        if (answer !is Answer.Unavailable) {
            synchronized(cache) {
                if (cache.size >= MAX_CACHED) cache.clear()
                cache[key] = answer
            }
        }
        answer
    }

    /** The series is searched by its title, then the episodes of the day of the show (and the days around it: the listing of TVmaze is in the time zone of the network) */
    private fun CoroutineScope.lookUp(names: List<String>, start: Long): Answer {
        var series: JSONObject? = null
        for (name in names) {
            ensureActive()
            val body = get("$API/search/shows?q=" + Uri.encode(name)) ?: continue
            series = pickSeries(JSONArray(body), name)
            if (series != null) break
        }
        val found = series ?: return Answer.NotFound
        val id = found.optLong("id", 0L)
        if (id <= 0L) return Answer.NotFound
        var episode: JSONObject? = null
        for (shift in intArrayOf(0, -1, 1)) {
            ensureActive()
            val body = get("$API/shows/$id/episodesbydate?date=" + dayOf(start + shift * DAY_MS)) ?: continue
            episode = pickEpisode(JSONArray(body), minuteOfDay(start))
            if (episode != null) break
        }
        val seriesText = plain(found.text("summary"))
        val episodeText = plain(episode?.text("summary"))
        return Answer.Found(Summary(
                series = found.optString("name"),
                year = found.text("premiered")?.take(4),
                episode = episode?.text("name"),
                season = episode?.optInt("season", -1)?.takeIf { it > 0 },
                number = episode?.optInt("number", -1)?.takeIf { it > 0 },
                airDate = episode?.text("airdate"),
                text = episodeText ?: seriesText,
                ofSeries = episodeText == null && seriesText != null
        ))
    }

    /** The body of the answer, or null when TVmaze has nothing for the request (404) */
    @Throws(IOException::class)
    private fun get(url: String): String? {
        val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()
        return client.newCall(request).execute().use { response ->
            when {
                response.code == 404 -> null
                !response.isSuccessful -> throw IOException("HTTP ${response.code}")
                else -> response.body?.string()
            }
        }
    }

    /** A text of the JSON that is there: JSON null, missing and empty are all null (`optString` would give "null" for a JSON null) */
    private fun JSONObject.text(name: String): String? =
            if (isNull(name)) null else optString(name).trim().ifEmpty { null }

    /** The text of TVmaze has HTML in it (`<p>`, `<b>`) */
    private fun plain(html: String?): String? =
            if (html == null) null else HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_COMPACT).toString().trim().ifEmpty { null }

    /** The title of the guide without what is not part of the name of the show */
    internal fun cleanTitle(title: String): String {
        var text = NOTES.replace(title, " ")
        text = EPISODE_MARK.replace(text, " ")
        text = SPACES.replace(text, " ")
        return text.trim().trim(':', '-', ',').trim()
    }

    /** A title reduced to its letters and digits, without a leading "the": two titles with the same key are the same show */
    internal fun titleKey(title: String): String = normalizeName(LEADING_THE.replaceFirst(cleanTitle(title), ""))

    /** The titles to search for: the title itself, then what comes before a colon or a dash (`Show: The episode`) */
    internal fun candidates(title: String): List<String> {
        val cleaned = cleanTitle(title)
        if (titleKey(cleaned).length < 2) return emptyList()
        val names = ArrayList<String>()
        names.add(cleaned)
        val separator = SEPARATOR.find(cleaned)
        if (separator != null) {
            val head = cleaned.substring(0, separator.range.first).trim()
            if (titleKey(head).length >= 3 && titleKey(head) != titleKey(cleaned)) names.add(head)
        }
        return names
    }

    /** The first result of a search whose name is the title. A look-alike is not taken: a wrong summary is worse than none. */
    internal fun pickSeries(results: JSONArray, title: String): JSONObject? {
        val wanted = titleKey(title)
        for (index in 0 until results.length()) {
            val show = results.optJSONObject(index)?.optJSONObject("show") ?: continue
            if (titleKey(show.optString("name")) == wanted) return show
        }
        return null
    }

    /** Of the episodes that aired on a day, the one whose air time is the closest to the start of the show; the first one when none has a time */
    internal fun pickEpisode(episodes: JSONArray, minuteOfDay: Int): JSONObject? {
        var best: JSONObject? = null
        var bestGap = Int.MAX_VALUE
        for (index in 0 until episodes.length()) {
            val episode = episodes.optJSONObject(index) ?: continue
            val airtime = minutesOf(episode.optString("airtime"))
            val gap = if (airtime < 0) Int.MAX_VALUE - 1 else Math.abs(airtime - minuteOfDay)
            if (best == null || gap < bestGap) {
                best = episode
                bestGap = gap
            }
        }
        return best
    }

    /** `20:05` as minutes since midnight, -1 when it is not a time */
    internal fun minutesOf(time: String): Int {
        val parts = time.split(':')
        if (parts.size < 2) return -1
        val hours = parts[0].toIntOrNull() ?: return -1
        val minutes = parts[1].toIntOrNull() ?: return -1
        return hours * 60 + minutes
    }

    /** The time of day of [time] on this device, as minutes since midnight */
    private fun minuteOfDay(time: Long): Int {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = time
        return calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
    }

    /** The day of [time] on this device, as `2026-12-12` */
    internal fun dayOf(time: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(time))
}
