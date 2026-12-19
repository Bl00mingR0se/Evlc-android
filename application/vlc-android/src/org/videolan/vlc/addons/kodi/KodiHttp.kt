package org.videolan.vlc.addons.kodi

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * One answer of a server, as it came: nothing was followed or read yet. The caller reads [body] (to the end, or not), and closes
 * the reply. [abort] is the one call that another thread may make: it makes a read that waits for data fail at once.
 */
interface KodiHttpReply : Closeable {
    val status: Int

    /** The first header with this name (any case), or null */
    fun header(name: String): String?

    /** The body (the text of the error for a status of 400 or more); null when there is none */
    fun body(): InputStream?

    fun abort()
}

/**
 * One GET request, with no redirect followed: the caller looks at the status and decides (see [KodiGithubFetcher]).
 * One client serves one job: after [abort] it makes no more requests.
 */
fun interface KodiHttpClient {
    @Throws(IOException::class)
    fun get(url: URL, headers: Map<String, String>): KodiHttpReply

    /**
     * Makes the request that is being opened (the connection, the wait for the first answer) fail at once, and every later one too.
     * The one call that another thread may make, as [KodiHttpReply.abort] is for a reply that is open. Does nothing by default.
     */
    fun abort() {}
}

/**
 * The real client, on the HttpURLConnection that the app uses elsewhere: no redirects, no cache, no compression (a download is
 * counted in bytes as they come), time limits for connecting and for each wait for data. A stuck download ends with an
 * [java.net.SocketTimeoutException] after [readTimeoutMs].
 */
class KodiUrlConnectionClient(
    private val userAgent: String = "E-VLC-Kodi",
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000
) : KodiHttpClient {

    @Volatile
    private var aborted = false

    /** The connection that is being opened (null when none is) */
    @Volatile
    private var opening: HttpURLConnection? = null

    override fun get(url: URL, headers: Map<String, String>): KodiHttpReply {
        if (aborted) throw IOException("stopped")
        val connection = url.openConnection() as HttpURLConnection
        opening = connection
        try {
            // abort() sets its flag and then looks for the connection: one of the two sees the other, whatever the order
            if (aborted) throw IOException("stopped")
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Accept-Encoding", "identity")
            for ((name, value) in headers) connection.setRequestProperty(name, value)
            val status = connection.responseCode
            if (aborted) throw IOException("stopped")
            return Reply(connection, status)
        } catch (e: IOException) {
            connection.disconnect()
            throw e
        } catch (e: RuntimeException) {
            connection.disconnect()
            throw e
        } finally {
            if (opening === connection) opening = null
        }
    }

    /** See [KodiHttpClient.abort]. The disconnect is made by a thread of its own, for the reason that [Reply.abort] gives. */
    override fun abort() {
        aborted = true
        val connection = opening ?: return
        val thread = Thread({ connection.disconnect() }, "kodi-abort")
        thread.isDaemon = true
        thread.start()
    }

    private class Reply(private val connection: HttpURLConnection, override val status: Int) : KodiHttpReply {
        @Volatile
        private var stream: InputStream? = null

        override fun header(name: String): String? = connection.getHeaderField(name)

        override fun body(): InputStream? {
            val existing = stream
            if (existing != null) return existing
            val opened = try {
                if (status >= 400) connection.errorStream else connection.inputStream
            } catch (e: IOException) {
                null
            }
            stream = opened
            return opened
        }

        /**
         * On Android disconnect() closes the socket at once, so a read that waits for data fails with an IOException. The JDK on a
         * computer waits for that read to end first, so the call is made from a thread of its own: whoever calls abort() (the button
         * Cancel, on the main thread) is never held up by it.
         */
        override fun abort() {
            val thread = Thread({ connection.disconnect() }, "kodi-abort")
            thread.isDaemon = true
            thread.start()
        }

        override fun close() {
            try {
                stream?.close()
            } catch (e: IOException) {
                // nothing more to do with it
            }
            connection.disconnect()
        }
    }
}
