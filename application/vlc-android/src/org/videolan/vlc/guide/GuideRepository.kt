package org.videolan.vlc.guide

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.videolan.tools.HTTP_USER_AGENT
import org.videolan.tools.Settings
import org.videolan.vlc.database.MediaDatabase
import org.videolan.vlc.mediadb.models.CustomGuide
import org.videolan.vlc.util.StreamHeaders
import org.videolan.vlc.util.StreamSafety
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/** How the programme listing (XMLTV) of a guide went. A guide without shows says here why, so that the guide screen can tell. */
enum class ListingState {
    /** The guide has no listing address, and its playlist names none */
    NO_ADDRESS,

    /** The listing could not be downloaded or read */
    FAILED,

    /** The listing was read, but it has no show of the channels of the playlist for the coming days (their ids and names do not match, or the listing is old) */
    NO_MATCH,

    /** The listing has shows */
    READY
}

/** The channels of a guide and, when it has an XMLTV listing, their programmes. */
class GuideData(
        val channels: List<GuideChannel>,
        private val xmltv: XmltvResult?,
        /** How the programme listing went */
        val listing: ListingState,
        /** The listing is the one that the playlist names: the guide has no address of its own */
        val listingFromPlaylist: Boolean
) {
    /** The categories of the channels, sorted */
    val groups: List<String> = channels.mapNotNull { it.group }.distinct().sortedBy { it.lowercase() }

    val hasProgrammes: Boolean get() = xmltv != null && xmltv.programmes.isNotEmpty()

    /**
     * The programmes of a channel, sorted by start time. The XMLTV id (`tvg-id`) is tried first. Only when the channel has
     * none, or the listing does not know it, the names are tried: `tvg-name` and then the name of the channel, without
     * regard to case, spaces and punctuation, against the `display-name` of the XMLTV channels.
     */
    fun programmes(channel: GuideChannel): List<Programme> {
        val listing = xmltv ?: return emptyList()
        val tvgId = channel.tvgId?.lowercase()
        val id = if (tvgId != null && listing.programmes.containsKey(tvgId)) tvgId
        else channel.tvgName?.let { listing.idByName[normalizeName(it)] } ?: listing.idByName[normalizeName(channel.name)]
        return id?.let { listing.programmes[it] } ?: emptyList()
    }

    /** What is on at [now] (milliseconds since the epoch) and what follows it */
    fun nowAndNext(channel: GuideChannel, now: Long): Pair<Programme?, Programme?> {
        val list = programmes(channel)
        val current = list.firstOrNull { it.start <= now && now < it.stop }
        val after = current?.stop ?: now
        val next = list.firstOrNull { it.start >= after }
        return Pair(current, next)
    }
}

/**
 * Downloads the files of the custom guides, keeps them in the cache of the app and reads them.
 * A downloaded file is used for 12 hours. After that the server is asked whether the file changed (`ETag` and
 * `Last-Modified`), and only a changed file is downloaded. A failure that can pass is asked again, a download that
 * fails or is incomplete leaves the copy that works where it is.
 */
object GuideRepository {

    private const val TAG = "VLC/GuideRepository"
    private const val MAX_FILE_AGE = 12 * 60 * 60_000L
    private const val MAX_MEMORY_AGE = 30 * 60_000L

    /** The programmes kept from the XMLTV listing: from 3 hours ago to 2 days ahead */
    private const val PAST = 3 * 60 * 60_000L
    private const val FUTURE = 48 * 60 * 60_000L

    /** A download that fails is asked again after 1 s, then after 2 s. With a copy to fall back on it is asked once more only. */
    private const val MAX_ATTEMPTS = 3
    private const val FIRST_RETRY_DELAY = 1_000L

    /** How much of the end of a listing is read to see that it is complete, and how much of the start of a playlist to see that it is one */
    private const val TAIL_BYTES = 2048
    private const val HEAD_CHARS = 64 * 1024

    private class Parsed(val key: String, val at: Long, val data: GuideData)

    /** The server answered with an error that asking again does not change (not found, not allowed) */
    private class PermanentFailure(message: String) : IOException(message)

    /** What the server said about the stored copy of a file. Sent with the next request: the server then tells whether it changed. */
    private class Validators(val etag: String?, val lastModified: String?)

    private val memory = HashMap<Long, Parsed>()

    /** One lock for each stored file: two downloads of the same file would write the same temporary file */
    private val locks = ConcurrentHashMap<String, Mutex>()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()
    }

    private fun cacheFile(context: Context, guideId: Long, extension: String): File {
        val dir = File(context.cacheDir, "guides")
        if (!dir.isDirectory) dir.mkdirs()
        return File(dir, "$guideId.$extension")
    }

    /**
     * What is on now and what comes next on the channel with this address, for the guides that were opened since the app
     * started (they are kept in memory). The player uses it for the strip of its overlay.
     * @return null when none of those guides has a channel with this address
     */
    fun nowAndNextForUrl(url: String, now: Long): Pair<Programme?, Programme?>? {
        val guides = synchronized(memory) { memory.values.map { it.data } }
        for (guide in guides) {
            val channel = guide.channels.firstOrNull { it.url == url } ?: continue
            return guide.nowAndNext(channel, now)
        }
        return null
    }

    /** Forgets what was downloaded and read for a guide: the next [load] starts from scratch. */
    fun forget(context: Context, guideId: Long) {
        synchronized(memory) { memory.remove(guideId) }
        for (extension in arrayOf("m3u", "xml")) {
            val file = cacheFile(context.applicationContext, guideId, extension)
            file.delete()
            validatorsFile(file).delete()
        }
    }

    /**
     * Reads a guide, downloading its files first when they are missing or old.
     * A listing that can't be read doesn't fail the guide: the channels are returned without programmes.
     * @param refresh download the files again whatever their age
     * @throws IOException when the playlist can be neither downloaded nor found in the cache
     */
    @Throws(IOException::class)
    suspend fun load(context: Context, guide: CustomGuide, refresh: Boolean = false): GuideData = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val key = "${guide.m3uUrl}\n${guide.xmltvUrl}"
        val now = System.currentTimeMillis()
        if (!refresh) {
            val parsed = synchronized(memory) { memory[guide.id] }
            if (parsed != null && parsed.key == key && now - parsed.at < MAX_MEMORY_AGE) return@withContext parsed.data
        }

        // Only web addresses are read: a `file:` or `content:` address would make the app open files of the device for whoever wrote it.
        // Like in Kodi the address can carry a user agent or a referrer behind a pipe: `https://host/list.m3u|User-Agent=x&Referer=y`
        val m3uSource = StreamHeaders.split(guide.m3uUrl.trim())
        val m3uAddress = StreamSafety.cleanWebAddress(m3uSource.url) ?: throw IOException("The channel list is not at a web address (http:// or https://)")
        val m3uFile = cacheFile(app, guide.id, "m3u")
        var downloaded = fetch(app, m3uAddress, m3uSource.options, m3uFile, refresh) { checkPlaylist(it) }
        val channels = m3uFile.inputStream().use { M3uParser.parse(sniff(it)) }

        var xmltv: XmltvResult? = null
        var listing = ListingState.NO_ADDRESS
        var fromPlaylist = false
        val xmltvSource = guide.xmltvUrl?.let { StreamHeaders.split(it.trim()) }
        var xmltvUrl = StreamSafety.cleanWebAddress(xmltvSource?.url)
        var xmltvOptions: List<String> = xmltvSource?.options ?: emptyList()
        if (xmltvUrl == null && !guide.xmltvUrl.isNullOrBlank()) Log.w(TAG, "The programme listing of ${guide.name} is not at a web address, it is not read")
        if (xmltvUrl == null && guide.xmltvUrl.isNullOrBlank()) {
            // The guide has no listing of its own: the one that its playlist names in the first line (`#EXTM3U url-tvg="..."`)
            val named = try {
                m3uFile.inputStream().use { M3uParser.listingAddress(sniff(it)) }
            } catch (e: IOException) {
                null
            }
            if (named != null && mayFollow(named, m3uAddress)) {
                xmltvUrl = named
                // what the address of the playlist asks for behind a pipe is meant for the provider of the playlist, not for another host
                xmltvOptions = emptyList()
                fromPlaylist = true
            } else if (named != null) {
                Log.w(TAG, "The playlist of ${guide.name} names a programme listing on a private network, it is not read")
            }
        }
        if (xmltvUrl != null) {
            listing = ListingState.FAILED
            try {
                val xmlFile = cacheFile(app, guide.id, "xml")
                val replaced = fetch(app, xmltvUrl, xmltvOptions, xmlFile, refresh) { checkListing(it) }
                if (replaced) downloaded = true
                val ids = HashSet<String>()
                val names = HashSet<String>()
                for (channel in channels) {
                    channel.tvgId?.lowercase()?.let { ids.add(it) }
                    names.add(normalizeName(channel.name))
                    channel.tvgName?.let { names.add(normalizeName(it)) }
                }
                names.remove("")
                val read = xmlFile.inputStream().use { XmltvParser.parse(sniff(it), ids, names, now - PAST, now + FUTURE) }
                xmltv = read
                listing = if (read.programmes.isEmpty()) ListingState.NO_MATCH else ListingState.READY
            } catch (e: IOException) {
                Log.w(TAG, "No programme listing for ${guide.name}", e)
            }
        }

        if (downloaded) {
            try {
                MediaDatabase.getInstance(app).customGuideDao().update(guide.copy(lastSynced = now))
            } catch (e: Exception) {
                Log.w(TAG, "Could not store the synchronisation time of ${guide.name}", e)
            }
        }
        val data = GuideData(channels, xmltv, listing, fromPlaylist)
        synchronized(memory) { memory[guide.id] = Parsed(key, now, data) }
        data
    }

    /**
     * Brings the copy of a file in [target] up to date, when it is older than [MAX_FILE_AGE] or [force] is set:
     * - the server is asked whether the file changed since the copy (`If-None-Match` and `If-Modified-Since`), when it
     *   did not, nothing is downloaded and the copy is good for another [MAX_FILE_AGE];
     * - a failure that can pass (no network, a timeout, a 5xx, a 429) is asked again, after 1 s and then 2 s;
     * - the answer is written to a temporary file and checked with [verify] (it returns what is wrong, or null when it
     *   is fine) before it replaces the copy: a truncated, empty or wrong answer never damages the copy that works.
     * When the download fails the previous copy is used, if there is one.
     *
     * @param url a web address, cleaned with [StreamSafety.cleanWebAddress]
     * @param headers the player options that stand for headers of the address (see [StreamHeaders.split]): the user agent and the referrer
     * @return true when a new copy of the file was stored
     * @throws IOException when the download fails and there is no previous copy
     */
    @Throws(IOException::class)
    private suspend fun fetch(context: Context, url: String, headers: List<String>, target: File, force: Boolean, verify: (File) -> String?): Boolean {
        if (!force && isFresh(target)) return false
        val askedAt = System.currentTimeMillis()
        // One download of a file at a time: two of them would write the same temporary file
        return locks.getOrPut(target.path) { Mutex() }.withLock {
            // Someone else brought the file up to date while this call waited for its turn
            if (target.exists() && target.lastModified() >= askedAt) false else refresh(context, url, headers, target, verify)
        }
    }

    private fun isFresh(target: File) = target.exists() && System.currentTimeMillis() - target.lastModified() < MAX_FILE_AGE

    /** The requests and the new tries of [fetch]. @return true when a new copy of the file was stored */
    @Throws(IOException::class)
    private suspend fun refresh(context: Context, url: String, headers: List<String>, target: File, verify: (File) -> String?): Boolean {
        val request = try {
            val builder = Request.Builder().url(url)
            // The user agent that is set for the player is the one that the provider is used to: it is the one these files are asked for with.
            // What the address itself asks for wins over the setting.
            for ((name, value) in headersOf(context, headers)) builder.addSafe(name, value)
            val validators = readValidators(target)
            builder.addSafe("If-None-Match", validators?.etag)
            builder.addSafe("If-Modified-Since", validators?.lastModified)
            builder.build()
        } catch (e: IllegalArgumentException) {
            throw IOException("Not a valid address", e)
        }

        val attempts = if (target.exists()) 2 else MAX_ATTEMPTS
        var wait = FIRST_RETRY_DELAY
        var failure: IOException? = null
        for (attempt in 1..attempts) {
            try {
                return download(request, target, verify)
            } catch (e: PermanentFailure) {
                failure = e
                break
            } catch (e: IOException) {
                failure = e
                if (attempt < attempts) {
                    Log.w(TAG, "Download from ${StreamSafety.hostOf(url)} failed (${e.message}), asking again in $wait ms")
                    delay(wait)
                    wait *= 2
                }
            }
        }
        // Keep working with the copy that was downloaded earlier
        val last = failure ?: IOException("The download failed")
        if (!target.exists()) throw last
        // The address can hold the account of the user: only its host is written to the log
        Log.w(TAG, "Could not refresh the file of ${StreamSafety.hostOf(url)}, using the previous copy", last)
        return false
    }

    /**
     * The headers that the files of a guide and the logos of its channels are asked for with: the user agent that is set
     * for the player, then what the address of the playlist asks for behind a pipe (`url|User-Agent=x&Referer=y`).
     */
    fun headersFor(context: Context, guide: CustomGuide): Map<String, String> =
            headersOf(context.applicationContext, StreamHeaders.split(guide.m3uUrl.trim()).options)

    /**
     * @param options the player options that stand for headers of an address (see [StreamHeaders.split]): they win over the setting
     * @return the headers, only with values that can be sent
     */
    private fun headersOf(context: Context, options: List<String>): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        val setting = Settings.getInstance(context).getString(HTTP_USER_AGENT, null)?.trim()
        if (setting != null && StreamSafety.isSafeHeaderValue(setting)) headers["User-Agent"] = setting
        for (option in options) {
            val value = option.substringAfter('=', "")
            if (!StreamSafety.isSafeHeaderValue(value)) continue
            when {
                option.startsWith(":http-user-agent=") -> headers["User-Agent"] = value
                option.startsWith(":http-referrer=") -> headers["Referer"] = value
            }
        }
        return headers
    }

    /** Sets a header, unless there is nothing to send or the value is not one that can be sent */
    private fun Request.Builder.addSafe(name: String, value: String?) {
        if (value.isNullOrEmpty() || !StreamSafety.isSafeHeaderValue(value)) return
        try {
            header(name, value)
        } catch (e: IllegalArgumentException) {
            // a character that a header cannot hold: the header is left out
        }
    }

    /** One request. @return true when a new copy was stored, false when the server says that the copy is still the file */
    @Throws(IOException::class)
    private fun download(request: Request, target: File, verify: (File) -> String?): Boolean {
        return client.newCall(request).execute().use { response ->
            when {
                response.code == 304 && target.exists() -> {
                    // Not modified: the copy is good for another while
                    target.setLastModified(System.currentTimeMillis())
                    false
                }
                !response.isSuccessful -> {
                    val canPass = response.code == 408 || response.code == 425 || response.code == 429 || response.code >= 500
                    if (canPass) throw IOException("HTTP ${response.code}") else throw PermanentFailure("HTTP ${response.code}")
                }
                else -> {
                    val body = response.body ?: throw IOException("Empty response")
                    body.byteStream().use { store(it, target, verify) }
                    writeValidators(target, response)
                    true
                }
            }
        }
    }

    /**
     * Writes [input] to a temporary file first, checks it with [verify], and only then replaces [target] with it:
     * a failed, cut short or wrong download never damages the previous copy.
     */
    private fun store(input: InputStream, target: File, verify: (File) -> String?) {
        val part = File(target.parentFile, target.name + ".part")
        try {
            part.outputStream().use { input.copyTo(it) }
            if (part.length() == 0L) throw IOException("The answer is empty")
            val problem = verify(part)
            if (problem != null) throw IOException(problem)
            if (!part.renameTo(target)) {
                target.delete()
                if (!part.renameTo(target)) throw IOException("Could not store ${target.name}")
            }
        } finally {
            part.delete()
        }
    }

    /** Next to a stored file: the `ETag` and the `Last-Modified` that the server gave with it */
    private fun validatorsFile(target: File) = File(target.parentFile, target.name + ".meta")

    private fun readValidators(target: File): Validators? {
        val meta = validatorsFile(target)
        if (!target.exists() || !meta.isFile) return null
        return try {
            val lines = meta.readLines()
            Validators(lines.getOrNull(0)?.ifEmpty { null }, lines.getOrNull(1)?.ifEmpty { null })
        } catch (e: IOException) {
            null
        }
    }

    /** Keeps what the server said about the file that was just stored, so that the next request can ask whether it changed */
    private fun writeValidators(target: File, response: Response) {
        val etag = response.header("ETag")
        val modified = response.header("Last-Modified")
        val meta = validatorsFile(target)
        try {
            if (etag == null && modified == null) meta.delete() else meta.writeText((etag ?: "") + "\n" + (modified ?: "") + "\n")
        } catch (e: IOException) {
            Log.w(TAG, "Could not keep the validators of ${target.name}", e)
        }
    }

    /**
     * The check of a downloaded playlist: it has to look like one. An error page, an expired account or an answer that
     * is not a playlist must not replace the playlist that works.
     */
    private fun checkPlaylist(file: File): String? {
        val head = file.inputStream().use { input ->
            val reader = InputStreamReader(sniff(input), Charsets.UTF_8)
            val buffer = CharArray(HEAD_CHARS)
            val count = reader.read(buffer)
            if (count > 0) String(buffer, 0, count) else ""
        }
        val start = head.trimStart { it.isWhitespace() || it.code == 0xFEFF }
        val isPlaylist = start.startsWith("#EXTM3U", ignoreCase = true) || head.lineSequence().any { StreamSafety.cleanStreamUrl(it) != null }
        return if (isPlaylist) null else "The answer is not a playlist"
    }

    /**
     * The check of a downloaded listing: it has to be complete. A gzip file is read to its end, which checks its
     * trailer (a file that was cut short fails there); an XML file has to end with `</tv>`.
     */
    private fun checkListing(file: File): String? {
        val length = file.length()
        val gzipped = file.inputStream().use { it.read() == 0x1f && it.read() == 0x8b }
        val tail = if (gzipped) {
            GZIPInputStream(BufferedInputStream(file.inputStream())).use { lastBytes(it) }
        } else {
            RandomAccessFile(file, "r").use { access ->
                val size = minOf(length, TAIL_BYTES.toLong()).toInt()
                val bytes = ByteArray(size)
                access.seek(length - size)
                access.readFully(bytes)
                bytes
            }
        }
        return if (String(tail, Charsets.ISO_8859_1).contains("</tv>", ignoreCase = true)) null else "The listing is cut short"
    }

    /** Reads [input] to its end, and gives its last [TAIL_BYTES] bytes */
    private fun lastBytes(input: InputStream): ByteArray {
        val buffer = ByteArray(64 * 1024)
        var tail = ByteArray(0)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count >= TAIL_BYTES) {
                tail = buffer.copyOfRange(count - TAIL_BYTES, count)
            } else {
                // what is kept of the earlier part, and this part: at most TAIL_BYTES together
                val keep = minOf(tail.size, TAIL_BYTES - count)
                tail = tail.copyOfRange(tail.size - keep, tail.size) + buffer.copyOfRange(0, count)
            }
        }
        return tail
    }

    /**
     * Whether the programme listing that a playlist names may be downloaded: the playlist is written by whoever runs its
     * address, so it does not get to send the app into a private network (a device at home) unless it is on one itself.
     */
    private fun mayFollow(listing: String, playlist: String): Boolean =
            !StreamSafety.isPrivateHost(StreamSafety.hostOf(listing)) || StreamSafety.isPrivateHost(StreamSafety.hostOf(playlist))

    /** Playlists and listings are often served compressed: [input] is unzipped when it starts with the gzip signature. */
    private fun sniff(input: InputStream): InputStream {
        val buffered = if (input.markSupported()) input else BufferedInputStream(input)
        buffered.mark(2)
        val first = buffered.read()
        val second = buffered.read()
        buffered.reset()
        return if (first == 0x1f && second == 0x8b) GZIPInputStream(buffered) else buffered
    }
}
