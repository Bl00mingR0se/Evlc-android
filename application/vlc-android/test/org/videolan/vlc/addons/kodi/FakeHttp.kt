package org.videolan.vlc.addons.kodi

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** A stream that can be told to fail at once, as a read that waits for data does when the connection is aborted */
interface Abortable {
    fun abort()
}

/** What a server answered, in memory */
class FakeReply(
    override val status: Int,
    private val headers: Map<String, String> = emptyMap(),
    private val data: InputStream? = null
) : KodiHttpReply {
    @Volatile
    var closed = false

    @Volatile
    var aborted = false

    override fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    override fun body(): InputStream? = data

    override fun abort() {
        aborted = true
        (data as? Abortable)?.abort()
    }

    override fun close() {
        closed = true
        try {
            data?.close()
        } catch (e: IOException) {
            // nothing more to do with it
        }
    }
}

/** Gives [first] and then waits for data that never comes, until it is aborted (then the read fails as a closed socket does) */
class StalledStream(private val first: ByteArray = ByteArray(0)) : InputStream(), Abortable {
    private val release = CountDownLatch(1)

    /** Counted down when a read had to wait */
    val entered = CountDownLatch(1)
    private var position = 0

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (position < first.size) {
            val n = minOf(length, first.size - position)
            System.arraycopy(first, position, buffer, offset, n)
            position += n
            return n
        }
        entered.countDown()
        release.await()
        throw IOException("Socket closed")
    }

    override fun abort() = release.countDown()
}

/** A client with the answers written in advance; it remembers what was asked, and with which headers */
class FakeHttp : KodiHttpClient {
    class Call(val url: String, val headers: Map<String, String>)

    val calls = CopyOnWriteArrayList<Call>()
    val replies = CopyOnWriteArrayList<FakeReply>()
    private val routes = ConcurrentHashMap<String, () -> KodiHttpReply>()

    /** When set, every request fails with it */
    @Volatile
    var failWith: IOException? = null

    /** How many times the client was told to abort */
    val aborts = java.util.concurrent.atomic.AtomicInteger()

    override fun abort() {
        aborts.incrementAndGet()
    }

    fun on(url: String, reply: () -> KodiHttpReply) {
        routes[url] = reply
    }

    fun json(url: String, body: String, status: Int = 200, headers: Map<String, String> = emptyMap()) =
        on(url) { FakeReply(status, headers + ("Content-Type" to "application/json"), ByteArrayInputStream(body.toByteArray())) }

    fun redirect(url: String, to: String, status: Int = 302) = on(url) { FakeReply(status, mapOf("Location" to to)) }

    fun bytes(url: String, data: ByteArray, headers: Map<String, String> = emptyMap()) =
        on(url) { FakeReply(200, headers, ByteArrayInputStream(data)) }

    fun status(url: String, status: Int, headers: Map<String, String> = emptyMap()) =
        on(url) { FakeReply(status, headers, ByteArrayInputStream(ByteArray(0))) }

    override fun get(url: URL, headers: Map<String, String>): KodiHttpReply {
        calls.add(Call(url.toString(), headers.toMap()))
        failWith?.let { throw it }
        val route = routes[url.toString()] ?: throw IOException("no route for $url")
        val reply = route()
        if (reply is FakeReply) replies.add(reply)
        return reply
    }

    fun requested(url: String): Boolean = calls.any { it.url == url }

    fun callsTo(url: String): List<Call> = calls.filter { it.url == url }
}
