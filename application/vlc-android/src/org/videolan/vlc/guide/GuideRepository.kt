package org.videolan.vlc.guide

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.videolan.vlc.database.MediaDatabase
import org.videolan.vlc.mediadb.models.CustomGuide
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/** The channels of a guide and, when it has an XMLTV listing, their programmes. */
class GuideData(
        val channels: List<GuideChannel>,
        private val xmltv: XmltvResult?
) {
    /** The categories of the channels, sorted */
    val groups: List<String> = channels.mapNotNull { it.group }.distinct().sortedBy { it.lowercase() }

    val hasProgrammes: Boolean get() = xmltv != null && xmltv.programmes.isNotEmpty()

    /** The programmes of a channel, sorted by start time. The XMLTV id is tried first, then the name of the channel. */
    fun programmes(channel: GuideChannel): List<Programme> {
        val listing = xmltv ?: return emptyList()
        val tvgId = channel.tvgId?.lowercase()
        val id = if (tvgId != null && listing.programmes.containsKey(tvgId)) tvgId
        else listing.idByName[normalizeName(channel.name)] ?: channel.tvgName?.let { listing.idByName[normalizeName(it)] }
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
 * A downloaded file is used for 12 hours, a failed download falls back on the previous copy.
 */
object GuideRepository {

    private const val TAG = "VLC/GuideRepository"
    private const val MAX_FILE_AGE = 12 * 60 * 60_000L
    private const val MAX_MEMORY_AGE = 30 * 60_000L

    /** The programmes kept from the XMLTV listing: from 3 hours ago to 2 days ahead */
    private const val PAST = 3 * 60 * 60_000L
    private const val FUTURE = 48 * 60 * 60_000L

    private class Parsed(val key: String, val at: Long, val data: GuideData)

    private val memory = HashMap<Long, Parsed>()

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

    /** Forgets what was downloaded and read for a guide: the next [load] starts from scratch. */
    fun forget(context: Context, guideId: Long) {
        synchronized(memory) { memory.remove(guideId) }
        for (extension in arrayOf("m3u", "xml")) cacheFile(context.applicationContext, guideId, extension).delete()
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

        val m3uFile = cacheFile(app, guide.id, "m3u")
        var downloaded = fetch(app, guide.m3uUrl, m3uFile, refresh)
        val channels = m3uFile.inputStream().use { M3uParser.parse(sniff(it)) }

        var xmltv: XmltvResult? = null
        val xmltvUrl = guide.xmltvUrl?.trim()
        if (!xmltvUrl.isNullOrEmpty()) {
            try {
                val xmlFile = cacheFile(app, guide.id, "xml")
                if (fetch(app, xmltvUrl, xmlFile, refresh)) downloaded = true
                val ids = HashSet<String>()
                val names = HashSet<String>()
                for (channel in channels) {
                    channel.tvgId?.lowercase()?.let { ids.add(it) }
                    names.add(normalizeName(channel.name))
                    channel.tvgName?.let { names.add(normalizeName(it)) }
                }
                names.remove("")
                xmltv = xmlFile.inputStream().use { XmltvParser.parse(sniff(it), ids, names, now - PAST, now + FUTURE) }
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
        val data = GuideData(channels, xmltv)
        synchronized(memory) { memory[guide.id] = Parsed(key, now, data) }
        data
    }

    /** @return true when a new copy of the file was stored */
    @Throws(IOException::class)
    private fun fetch(context: Context, location: String, target: File, force: Boolean): Boolean {
        val url = location.trim()
        val scheme = Uri.parse(url).scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            // A file on the device: it is read again each time, copying it is cheap
            try {
                val input = context.contentResolver.openInputStream(Uri.parse(url)) ?: throw IOException("Cannot open $url")
                input.use { store(it, target) }
            } catch (e: SecurityException) {
                throw IOException("No access to $url", e)
            }
            return true
        }

        if (!force && target.exists() && System.currentTimeMillis() - target.lastModified() < MAX_FILE_AGE) return false
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            throw IOException("Not a valid address: $url", e)
        }
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val body = response.body ?: throw IOException("Empty response")
                body.byteStream().use { store(it, target) }
            }
            true
        } catch (e: IOException) {
            // Keep working with the copy that was downloaded earlier
            if (!target.exists()) throw e
            Log.w(TAG, "Could not refresh $url, using the previous copy", e)
            false
        }
    }

    /** Writes [input] to a temporary file first so that a failed download never damages the previous copy. */
    private fun store(input: InputStream, target: File) {
        val part = File(target.parentFile, target.name + ".part")
        try {
            part.outputStream().use { input.copyTo(it) }
            if (!part.renameTo(target)) {
                target.delete()
                if (!part.renameTo(target)) throw IOException("Could not store ${target.name}")
            }
        } finally {
            part.delete()
        }
    }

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
