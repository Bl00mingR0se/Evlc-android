package org.videolan.vlc.addons.kodi

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** The real client (HttpURLConnection) and the whole GitHub import against a server on this machine that plays GitHub */
class KodiUrlConnectionClientTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: HttpServer
    private lateinit var pool: ExecutorService
    private val requested = CopyOnWriteArrayList<String>()
    private val headersSeen = CopyOnWriteArrayList<Map<String, String>>()

    private val port: Int get() = server.address.port
    private val base: String get() = "http://127.0.0.1:$port"

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        pool = Executors.newCachedThreadPool()
        server.executor = pool
        server.start()
    }

    @After
    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }

    private fun serve(path: String, handler: (HttpExchange) -> Unit) {
        server.createContext(path) { exchange ->
            requested.add(exchange.requestURI.path)
            headersSeen.add(exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") })
            try {
                handler(exchange)
            } finally {
                exchange.close()
            }
        }
    }

    private fun HttpExchange.reply(status: Int, body: ByteArray, headers: Map<String, String> = emptyMap(), chunked: Boolean = false) {
        for ((name, value) in headers) responseHeaders.add(name, value)
        sendResponseHeaders(status, if (chunked) 0L else if (body.isEmpty()) -1L else body.size.toLong())
        if (body.isNotEmpty()) responseBody.use { it.write(body) }
    }

    private fun client(readTimeoutMs: Int = 5_000) = KodiUrlConnectionClient("E-VLC-Kodi-Test", 2_000, readTimeoutMs)

    private fun url(path: String) = URL("$base$path")

    private fun text(reply: KodiHttpReply) = reply.body()!!.readBytes().toString(Charsets.UTF_8)

    @Test
    fun itSendsItsHeadersAndReadsTheAnswer() {
        serve("/hello") { it.reply(200, "hello".toByteArray(), mapOf("X-Test" to "yes")) }
        client().get(url("/hello"), mapOf("Authorization" to "Bearer abc", "Accept" to "application/vnd.github+json")).use { reply ->
            assertEquals(200, reply.status)
            assertEquals("yes", reply.header("x-test"))
            assertEquals("hello", text(reply))
        }
        val seen = headersSeen.single()
        assertEquals("E-VLC-Kodi-Test", seen["user-agent"])
        assertEquals("identity", seen["accept-encoding"])
        assertEquals("Bearer abc", seen["authorization"])
        assertEquals("application/vnd.github+json", seen["accept"])
    }

    @Test
    fun itDoesNotFollowARedirect() {
        serve("/old") { it.reply(302, ByteArray(0), mapOf("Location" to "/new")) }
        serve("/new") { it.reply(200, "new".toByteArray()) }
        client().get(url("/old"), emptyMap()).use { reply ->
            assertEquals(302, reply.status)
            assertEquals("/new", reply.header("Location"))
        }
        assertEquals(listOf("/old"), requested.toList())
    }

    @Test
    fun theTextOfAnErrorCanBeRead() {
        serve("/missing") { it.reply(404, "nope".toByteArray()) }
        client().get(url("/missing"), emptyMap()).use { reply ->
            assertEquals(404, reply.status)
            assertEquals("nope", text(reply))
        }
    }

    @Test
    fun anAnswerWithoutABodyHasNone() {
        serve("/empty") { it.reply(204, ByteArray(0)) }
        client().get(url("/empty"), emptyMap()).use { reply ->
            assertEquals(204, reply.status)
            val body = reply.body()
            assertTrue(body == null || body.read() == -1)
        }
    }

    @Test
    fun aBigBodyComesThroughIntactWithAndWithoutALength() {
        val data = ByteArray(3 * 1024 * 1024 + 17).also { Random(7).nextBytes(it) }
        serve("/big") { it.reply(200, data) }
        serve("/chunked") { it.reply(200, data, chunked = true) }
        val expected = MessageDigest.getInstance("SHA-256").digest(data).toList()
        for (path in listOf("/big", "/chunked")) {
            client().get(url(path), emptyMap()).use { reply ->
                val got = reply.body()!!.readBytes()
                assertEquals(path, data.size, got.size)
                assertEquals(path, expected, MessageDigest.getInstance("SHA-256").digest(got).toList())
                if (path == "/big") assertEquals(data.size.toString(), reply.header("Content-Length"))
                else assertNull(reply.header("Content-Length"))
            }
        }
    }

    @Test
    fun aServerThatDoesNotAnswerEndsWithATimeout() {
        serve("/slow") {
            Thread.sleep(3_000)
            it.reply(200, "late".toByteArray())
        }
        val started = System.currentTimeMillis()
        try {
            client(readTimeoutMs = 300).get(url("/slow"), emptyMap())
            fail("should have timed out")
        } catch (e: SocketTimeoutException) {
            assertTrue(System.currentTimeMillis() - started < 2_500)
        }
    }

    @Test
    fun aBodyThatStopsComingEndsWithATimeout() {
        serve("/stall") {
            it.sendResponseHeaders(200, 1_000L)
            it.responseBody.write(ByteArray(10))
            it.responseBody.flush()
            Thread.sleep(3_000)
        }
        client(readTimeoutMs = 300).get(url("/stall"), emptyMap()).use { reply ->
            val body = reply.body()!!
            val buffer = ByteArray(100)
            var got = 0
            try {
                while (true) {
                    val n = body.read(buffer)
                    if (n < 0) break
                    got += n
                }
                fail("should have timed out")
            } catch (e: SocketTimeoutException) {
                assertEquals(10, got)
            }
        }
    }

    @Test
    fun abortNeverHoldsUpTheCaller() {
        // On Android the read that waits fails at once; the JDK of this computer lets it end with the connection (here: when the
        // server gives up after 2 seconds). Either way the caller of abort() is free at once, and the read does end.
        serve("/hang") {
            it.sendResponseHeaders(200, 1_000L)
            it.responseBody.write(ByteArray(10))
            it.responseBody.flush()
            Thread.sleep(2_000)
        }
        val reply = client(readTimeoutMs = 30_000).get(url("/hang"), emptyMap())
        val reading = thread {
            try {
                val body = reply.body()!!
                val buffer = ByteArray(100)
                while (body.read(buffer) >= 0) {
                    // keeps reading until nothing comes
                }
            } catch (e: IOException) {
                // the connection was aborted, or closed by the server
            }
        }
        Thread.sleep(300)
        assertTrue("the read ended before the abort", reading.isAlive)
        val started = System.currentTimeMillis()
        reply.abort()
        assertTrue("abort held the caller up", System.currentTimeMillis() - started < 1_000)
        reading.join(8_000)
        assertFalse("the read did not end", reading.isAlive)
        reply.close()
    }

    @Test
    fun anAbortedClientMakesNoMoreRequests() {
        serve("/x") { it.reply(200, "x".toByteArray()) }
        val client = client()
        client.get(url("/x"), emptyMap()).use { assertEquals(200, it.status) }
        client.abort()
        try {
            client.get(url("/x"), emptyMap())
            fail("a request was made after the abort")
        } catch (e: IOException) {
            // as expected
        }
        assertEquals("the second request reached the server", listOf("/x"), requested.toList())
        // a client that was never aborted is not affected by the abort of another one
        client().get(url("/x"), emptyMap()).use { assertEquals(200, it.status) }
    }

    @Test
    fun abortNeverHoldsUpTheCallerWhileTheConnectionIsOpening() {
        // the server takes 2 seconds to answer: the request is waiting for its first answer when the abort comes
        serve("/slow") {
            Thread.sleep(2_000)
            it.reply(200, "late".toByteArray())
        }
        val client = client()
        val outcome = AtomicReference<String>()
        val waiting = thread {
            try {
                client.get(url("/slow"), emptyMap()).use { outcome.set("answered " + it.status) }
            } catch (e: IOException) {
                outcome.set("failed")
            }
        }
        Thread.sleep(300)
        assertTrue("the request was not waiting yet", waiting.isAlive)
        val started = System.currentTimeMillis()
        client.abort()
        assertTrue("abort held the caller up", System.currentTimeMillis() - started < 1_000)
        // On Android the request fails at once; the JDK of this computer lets it end with the answer. Either way it ends.
        waiting.join(8_000)
        assertFalse("the request did not end", waiting.isAlive)
        assertTrue(outcome.get() != null)
    }

    @Test
    fun aServerThatIsNotThereIsAnIoProblem() {
        val closed = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val freePort = closed.address.port
        closed.stop(0)
        try {
            client().get(URL("http://127.0.0.1:$freePort/x"), emptyMap())
            fail("should not connect")
        } catch (e: IOException) {
            // as expected
        }
    }

    // ---- the whole way, against a server that plays GitHub ------------------------------------------------------------------

    private fun loose() = KodiGithubPolicy(hosts = setOf("127.0.0.1"), apiHost = "127.0.0.1", requireHttps = false, port = port, publicOnly = false)

    private fun fetcher(token: String? = null) =
        KodiGithubFetcher(client(), loose(), KodiGithubEndpoints(api = base, web = base), token)

    private fun handler() = KodiAddonHandler(File(temp.root, "kodi"), { _, _ -> }, TestSupport.smallLimits(), TestSupport.PLENTY)

    private fun archive(id: String, version: String = "1.0.0") =
        TestSupport.zip(File(temp.root, "$id.zip"), TestSupport.addonEntries(id, version)).readBytes()

    @Test
    fun aReleaseFileIsFoundDownloadedAndInstalled() {
        val data = archive("plugin.video.test", "3.1.4")
        serve("/repos/o/r/releases/latest") {
            val json = KodiJson.render(
                mapOf(
                    "tag_name" to "v3.1.4", "name" to "Three", "prerelease" to false,
                    "assets" to listOf(
                        mapOf(
                            "name" to "plugin.video.test.kodi", "size" to data.size.toLong(), "state" to "uploaded",
                            "browser_download_url" to "$base/o/r/releases/download/v3.1.4/plugin.video.test.kodi"
                        )
                    )
                )
            )
            it.reply(200, json.toByteArray(), mapOf("Content-Type" to "application/json"))
        }
        serve("/o/r/releases/download/v3.1.4/plugin.video.test.kodi") { it.reply(302, ByteArray(0), mapOf("Location" to "/objects/abc123?sig=1")) }
        serve("/objects/abc123") { it.reply(200, data, mapOf("Content-Type" to "application/octet-stream")) }

        val f = fetcher(token = "ghp_" + "Zz9Yy8Xx7W".repeat(3))
        val plan = f.plan(KodiGithubRef("o", "r", KodiGithubKind.LATEST))
        val source = (plan as KodiGithubPlan.One).source
        assertEquals("plugin.video.test.kodi", source.asset)
        assertEquals(data.size.toLong(), source.sizeBytes)

        val h = handler()
        val control = TestSupport.RecordingControl()
        val ready = ((f.download(source, h, control) as KodiGithubImport.Imported).result) as KodiImportResult.Ready
        assertTrue(control.of(KodiPhase.COPYING).all { it.third == data.size.toLong() })
        assertTrue(h.commit(ready.pending) is KodiInstallResult.Ok)
        val record = h.list().single()
        assertEquals("plugin.video.test", record.id)
        assertEquals("3.1.4", record.version)
        assertEquals("github:o/r", record.origin)
        assertEquals("v3.1.4", record.ref)
        assertEquals("plugin.video.test.kodi", record.asset)
        assertEquals(listOf("/repos/o/r/releases/latest", "/o/r/releases/download/v3.1.4/plugin.video.test.kodi", "/objects/abc123"), requested.toList())
        assertTrue(File(temp.root, "kodi/staging").list().isNullOrEmpty())
    }

    @Test
    fun theSourceCodeOfABranchComesAsAStreamWithoutALength() {
        val data = archive("plugin.video.src")
        serve("/repos/o/r/releases/latest") { it.reply(404, "{\"message\":\"Not Found\"}".toByteArray()) }
        serve("/repos/o/r/zipball") { it.reply(302, ByteArray(0), mapOf("Location" to "/codeload/o/r/zip/main")) }
        serve("/codeload/o/r/zip/main") { it.reply(200, data, chunked = true) }

        val f = fetcher()
        val source = (f.plan(KodiGithubRef("o", "r", KodiGithubKind.LATEST)) as KodiGithubPlan.One).source
        assertNull(source.asset)
        // the check of the name asked the API and was sent on, but did not fetch the archive
        assertFalse(requested.contains("/codeload/o/r/zip/main"))

        val h = handler()
        val control = TestSupport.RecordingControl()
        val ready = ((f.download(source, h, control) as KodiGithubImport.Imported).result) as KodiImportResult.Ready
        assertTrue(control.of(KodiPhase.COPYING).all { it.third == -1L })
        assertEquals("plugin.video.src", ready.pending.candidates.single().manifest.id)
        h.discard(ready.pending)
    }

    @Test
    fun theTokenIsSentToTheApiOfTheServerOnly_andARefusedHostIsNotReached() {
        serve("/repos/o/r/releases/latest") {
            it.reply(
                200,
                KodiJson.render(
                    mapOf(
                        "tag_name" to "v1",
                        "assets" to listOf(
                            mapOf("name" to "a.kodi", "size" to 5L, "state" to "uploaded", "browser_download_url" to "$base/o/r/releases/download/v1/a.kodi")
                        )
                    )
                ).toByteArray()
            )
        }
        // the file redirects to a host that is not on the list: it must not be asked
        serve("/o/r/releases/download/v1/a.kodi") { it.reply(302, ByteArray(0), mapOf("Location" to "http://localhost:$port/elsewhere")) }
        serve("/elsewhere") { it.reply(200, "x".toByteArray()) }

        val token = "ghp_" + "Zz9Yy8Xx7W".repeat(3)
        val f = fetcher(token)
        val source = (f.plan(KodiGithubRef("o", "r", KodiGithubKind.LATEST)) as KodiGithubPlan.One).source
        assertEquals("Bearer $token", headersSeen[0]["authorization"])
        val opened = f.open(source)
        assertTrue("was $opened", opened is KodiGithubOpen.Problem)
        val error = (opened as KodiGithubOpen.Problem).error as KodiGithubError.Refused
        assertEquals("localhost", error.host)
        assertFalse(requested.contains("/elsewhere"))
    }

    @Test
    fun rateLimitHeadersOfARealAnswerAreRead() {
        serve("/repos/o/r/releases/latest") {
            it.reply(403, "{\"message\":\"API rate limit exceeded\"}".toByteArray(), mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "1893456000"))
        }
        val plan = fetcher().plan(KodiGithubRef("o", "r", KodiGithubKind.LATEST))
        val error = (plan as KodiGithubPlan.Problem).error as KodiGithubError.RateLimited
        assertEquals(1_893_456_000_000L, error.resetAtMillis)
    }
}
