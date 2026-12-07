package org.videolan.vlc.cloud

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpRetryException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** What a cloud service answered */
class HttpReply(val code: Int, val body: ByteArray, private val headers: Map<String, String>) {
    val ok: Boolean get() = code in 200..299
    val text: String get() = String(body, Charsets.UTF_8)

    /** A header of the answer, the name in any case */
    fun header(name: String): String? = headers[name.lowercase()]
}

/** The body of a form (application/x-www-form-urlencoded), which is what the token calls of Google and Microsoft take */
internal fun formBody(vararg fields: Pair<String, String>): ByteArray =
        fields.joinToString("&") { "${URLEncoder.encode(it.first, "UTF-8")}=${URLEncoder.encode(it.second, "UTF-8")}" }
                .toByteArray(Charsets.UTF_8)

/** The header that goes with [formBody] */
internal val FORM_HEADERS: Map<String, String> = mapOf("Content-Type" to "application/x-www-form-urlencoded")

/**
 * The few HTTP calls the cloud services need, on [HttpURLConnection] so that no library is added for them.
 * Redirects are not followed: the services answer with the address of a file, and the key to that address must not be
 * sent along with the next request (it is not meant for the server that hosts the file).
 * Every function blocks: call it from a background thread.
 */
object CloudHttp {

    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 90_000

    /** @throws CloudException when the service can't be reached */
    fun request(method: String, url: String, headers: Map<String, String> = emptyMap(), body: ByteArray? = null): HttpReply {
        val connection = open(method, url, headers)
        try {
            if (body != null) {
                // No streaming mode for the body: with it, a connection that is answered "401 Unauthorized" throws an
                // exception instead of giving the answer, and the callers need to see that answer. These bodies are small.
                connection.doOutput = true
                connection.outputStream.use { it.write(body) }
            }
            return read(connection)
        } catch (e: IOException) {
            throw CloudException("The cloud service can't be reached: ${e.message}", 0, e)
        } finally {
            connection.disconnect()
        }
    }

    /** Sends [length] bytes of [file], from [offset], as the body of a PUT: one piece of a resumable upload */
    fun putPiece(url: String, headers: Map<String, String>, file: File, offset: Long, length: Int): HttpReply {
        val connection = open("PUT", url, headers)
        try {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(length)
            RandomAccessFile(file, "r").use { source ->
                source.seek(offset)
                val buffer = ByteArray(64 * 1024)
                var left = length
                connection.outputStream.use { out ->
                    while (left > 0) {
                        val count = source.read(buffer, 0, minOf(buffer.size, left))
                        if (count < 0) throw IOException("${file.name} is shorter than expected")
                        out.write(buffer, 0, count)
                        left -= count
                    }
                }
            }
            return read(connection)
        } catch (e: HttpRetryException) {
            // "401" or "407" on a streamed body: Java gives the code, not the answer (and it is not a network problem)
            return HttpReply(e.responseCode(), ByteArray(0), emptyMap())
        } catch (e: IOException) {
            throw CloudException("The upload was interrupted: ${e.message}", 0, e)
        } finally {
            connection.disconnect()
        }
    }

    private fun open(method: String, url: String, headers: Map<String, String>): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = false
        connection.requestMethod = method
        for ((name, value) in headers) connection.setRequestProperty(name, value)
        return connection
    }

    private fun read(connection: HttpURLConnection): HttpReply {
        val code = connection.responseCode
        val stream = if (code >= 400) connection.errorStream else connection.inputStream
        val bytes = if (stream != null) stream.use { it.readBytes() } else ByteArray(0)
        val received = HashMap<String, String>()
        for ((name, values) in connection.headerFields) {
            if (name != null && values.isNotEmpty()) received[name.lowercase()] = values[0]
        }
        return HttpReply(code, bytes, received)
    }
}
