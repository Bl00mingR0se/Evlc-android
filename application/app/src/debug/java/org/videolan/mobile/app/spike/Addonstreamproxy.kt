package org.videolan.mobile.app.spike

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern
import org.videolan.vlc.BuildConfig

/**
 * EVLC: Loopback-only HTTP stream proxy for add-on playback.
 *
 * Sits between EngineBrowserActivity and AddonPlayback/VideoPlayerActivity so libvlc fetches
 * plain http://127.0.0.1:<port>/<token>/... instead of hitting Cloudflare-protected hosts
 * directly with GnuTLS. Forwards all captured add-on headers (User-Agent, Referer, Origin,
 * Cookie, etc.), passes Range/206 through for seeking, and rewrites HLS .m3u8 playlists so
 * child playlists, keys, maps, and segments all route back through this proxy.
 *
 * EVLC: this is not the default way any more. EngineBrowserActivity plays a stream directly in the player, and uses this proxy when the
 * add-on asks for headers that the player cannot send, or when the person has switched it on.
 */
object AddonStreamProxy {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5

    // EVLC: what this app says it is to the host of a stream when the add-on sent no User-Agent of its own: the app, its version and the
    // system. Without it Android sends its generic default, which names the device model and build. A User-Agent (or any other header)
    // that the add-on does send goes through unchanged: the proxy never invents or swaps those.
    private val APP_USER_AGENT = "EVLC/" + BuildConfig.VLC_VERSION_NAME + " (Android)"

    private fun hasUserAgent(headers: List<Pair<String, String>>): Boolean =
        headers.any { it.first.equals("User-Agent", ignoreCase = true) }
    private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024
    private const val COPY_BUF_SIZE = 64 * 1024

    private val HOP_HEADERS = setOf(
        "host", "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
        "te", "trailer", "transfer-encoding", "upgrade", "accept-encoding", "content-length"
    )
    private val URI_ATTR_PATTERN = Pattern.compile("URI=\"([^\"]+)\"")

    private class Session(
        val token: String,
        val baseHeaders: List<Pair<String, String>>,
        val log: (String) -> Unit
    ) {
        val urlToId = ConcurrentHashMap<String, String>()
        val idToUrl = ConcurrentHashMap<String, String>()
        val nextId = AtomicInteger(1)

        fun register(rawUrl: String, hintName: String = "seg"): String {
            urlToId[rawUrl]?.let { return it }
            val ext = guessExtension(rawUrl)
            val id = "${hintName}_${nextId.getAndIncrement()}$ext"
            val existing = urlToId.putIfAbsent(rawUrl, id)
            if (existing != null) return existing
            idToUrl[id] = rawUrl
            return id
        }

        private fun guessExtension(rawUrl: String): String {
            val clean = rawUrl.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            return when {
                clean.endsWith(".m3u8") -> ".m3u8"
                clean.endsWith(".m3u") -> ".m3u8"
                clean.endsWith(".mp4") -> ".mp4"
                clean.endsWith(".m4s") -> ".m4s"
                clean.endsWith(".ts") -> ".ts"
                clean.endsWith(".key") -> ".key"
                clean.endsWith(".vtt") -> ".vtt"
                clean.endsWith(".srt") -> ".srt"
                else -> ""
            }
        }
    }

    private val lock = Any()
    private val rng = SecureRandom()
    private var serverSocket: ServerSocket? = null
    private var port: Int = 0
    private var activeSession: Session? = null
    private var executor = newPool()

    private fun newPool() = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "evlc-addon-proxy").apply { isDaemon = true }
    }

    /**
     * Starts (or replaces) the active loopback proxy session for [upstreamUrl] and returns the
     * local URL to hand to AddonPlayback / VideoPlayerActivity.
     */
    fun start(
        upstreamUrl: String,
        rawHeaders: List<Pair<String, String>>,
        log: (String) -> Unit
    ): String {
        val filtered = ArrayList<Pair<String, String>>()
        val headerNames = ArrayList<String>()
        for ((name, value) in rawHeaders) {
            val k = name.trim()
            val v = value.trim()
            if (k.isEmpty() || v.isEmpty()) continue
            if (k.lowercase(Locale.ROOT) in HOP_HEADERS) continue
            filtered.add(k to v)
            headerNames.add(k)
        }

        val tokenBytes = ByteArray(16)
        rng.nextBytes(tokenBytes)
        val token = tokenBytes.joinToString("") { "%02x".format(it) }

        val localUrl: String
        synchronized(lock) {
            if (serverSocket == null || serverSocket!!.isClosed) {
                val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                val ss = ServerSocket(0, 16, loopback)
                serverSocket = ss
                port = ss.localPort
                if (executor.isShutdown) executor = newPool()
                Thread({ acceptLoop(ss) }, "evlc-addon-proxy-accept").apply {
                    isDaemon = true
                    start()
                }
            }
            val session = Session(token, filtered, log)
            val entryId = session.register(upstreamUrl, "master")
            activeSession = session
            localUrl = "http://127.0.0.1:$port/$token/$entryId"
        }

        val host = try { UriHost.of(upstreamUrl) } catch (_: Exception) { "?" }
        val keysLabel = if (headerNames.isEmpty()) "none" else headerNames.distinct().joinToString(",")
        // EVLC: tell in the log when the User-Agent is the one of the app and not the one of the add-on
        val uaNote = if (headerNames.any { it.equals("User-Agent", ignoreCase = true) }) "" else " user-agent=$APP_USER_AGENT"
        log("proxy: 127.0.0.1:$port upstream=$host headers=$keysLabel$uaNote")
        return localUrl
    }

    /** Convenience overload if IrResolve.headers is a Map<String, String>. */
    fun start(
        upstreamUrl: String,
        rawHeaders: Map<String, String>,
        log: (String) -> Unit
    ): String = start(upstreamUrl, rawHeaders.entries.map { it.key to it.value }, log)

    /** Stops the proxy server and clears any active session token. */
    fun stop() {
        synchronized(lock) {
            activeSession = null
            try { serverSocket?.close() } catch (_: Exception) {}
            serverSocket = null
            port = 0
            executor.shutdownNow()
            executor = newPool()
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val client = try { ss.accept() } catch (_: Exception) { break }
            try {
                executor.execute { handleClient(client) }
            } catch (_: Exception) {
                try { client.close() } catch (_: Exception) {}
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = READ_TIMEOUT_MS
            val reader = BufferedReader(InputStreamReader(BufferedInputStream(s.getInputStream()), Charsets.ISO_8859_1))
            val out = BufferedOutputStream(s.getOutputStream())

            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                sendSimple(out, 400, "Bad Request", "Bad request")
                return
            }
            val method = parts[0].uppercase(Locale.ROOT)
            val rawPath = parts[1].substringBefore('?')
            if (method != "GET" && method != "HEAD") {
                sendSimple(out, 405, "Method Not Allowed", "Method not allowed")
                return
            }

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    if (key == "range") rangeHeader = line.substring(colon + 1).trim()
                }
            }

            val trimmed = rawPath.removePrefix("/")
            val slash = trimmed.indexOf('/')
            if (slash <= 0) {
                sendSimple(out, 403, "Forbidden", "Forbidden")
                return
            }
            val reqToken = trimmed.substring(0, slash)
            val itemId = trimmed.substring(slash + 1)

            val session = synchronized(lock) { activeSession }
            if (session == null || !MessageDigest.isEqual(
                    reqToken.toByteArray(Charsets.UTF_8),
                    session.token.toByteArray(Charsets.UTF_8)
                )
            ) {
                sendSimple(out, 403, "Forbidden", "Forbidden")
                return
            }

            val targetUrl = session.idToUrl[itemId]
            if (targetUrl == null) {
                sendSimple(out, 404, "Not Found", "Not found")
                return
            }

            proxyRequest(out, method, session, targetUrl, rangeHeader)
        }
    }

    private fun proxyRequest(
        out: OutputStream,
        method: String,
        session: Session,
        startUrl: String,
        rangeHeader: String?
    ) {
        var conn: HttpURLConnection? = null
        try {
            val pair = openFollowingRedirects(startUrl, method, session.baseHeaders, rangeHeader)
            conn = pair.first
            val finalUrl = pair.second
            val code = conn.responseCode
            val contentType = conn.contentType ?: "application/octet-stream"
            val isOk = code in 200..299
            var stream = if (code >= 400) conn.errorStream else conn.inputStream

            val looksLikeM3u8 = isOk && (
                finalUrl.substringBefore('?').lowercase(Locale.ROOT).endsWith(".m3u8") ||
                    contentType.lowercase(Locale.ROOT).contains("mpegurl")
                )

            if (method == "HEAD") {
                val len = conn.contentLengthLong
                val headers = LinkedHashMap<String, String>()
                headers["Content-Type"] = contentType
                conn.getHeaderField("Content-Range")?.let { headers["Content-Range"] = it }
                conn.getHeaderField("Accept-Ranges")?.let { headers["Accept-Ranges"] = it }
                if (len >= 0L) headers["Content-Length"] = len.toString()
                writeResponseHeaders(out, code, conn.responseMessage ?: "OK", headers)
                out.flush()
                return
            }

            if (looksLikeM3u8 && stream != null) {
                val rawBytes = readCapped(stream, MAX_PLAYLIST_BYTES)
                val body = rawBytes.toString(Charsets.UTF_8)
                if (body.trimStart().startsWith("#EXTM3U")) {
                    val rewritten = rewriteM3u8(body, finalUrl, session).toByteArray(Charsets.UTF_8)
                    val headers = LinkedHashMap<String, String>()
                    headers["Content-Type"] = "application/vnd.apple.mpegurl"
                    headers["Content-Length"] = rewritten.size.toString()
                    headers["Cache-Control"] = "no-store"
                    writeResponseHeaders(out, code, conn.responseMessage ?: "OK", headers)
                    out.write(rewritten)
                    out.flush()
                    session.log("proxy: m3u8 $code bytes=${rewritten.size}")
                    return
                } else {
                    val preview = body.take(120).replace('\n', ' ').replace('\r', ' ')
                    session.log("proxy: non-EXTM3U $code type=$contentType preview=$preview")
                    val headers = LinkedHashMap<String, String>()
                    headers["Content-Type"] = contentType
                    headers["Content-Length"] = rawBytes.size.toString()
                    writeResponseHeaders(out, code, conn.responseMessage ?: "OK", headers)
                    out.write(rawBytes)
                    out.flush()
                    return
                }
            }

            if (!isOk) {
                // EVLC: what the host answered, so that a block (a challenge page, a refused header, an address that ran out) can be told from a
                // broken link: who answered, whether it says it is a challenge, which header names were sent (names only), and the first bytes of
                // the page. The page still goes on to the player unchanged.
                val facts = ArrayList<String>()
                for (name in arrayOf("Server", "Cf-Ray", "Cf-Mitigated", "Content-Type", "Retry-After", "Location")) {
                    conn.getHeaderField(name)?.let { facts.add("$name=${it.take(80)}") }
                }
                val sentNames = session.baseHeaders.map { it.first }.toMutableList()
                if (!hasUserAgent(session.baseHeaders)) sentNames.add("User-Agent(EVLC)")
                facts.add("sent=" + sentNames.joinToString(","))
                session.log("proxy: upstream HTTP $code host=${UriHost.of(finalUrl)} ${facts.joinToString(" ")}")
                val body = stream
                if (body != null) {
                    val peek = BufferedInputStream(body, 4096)
                    peek.mark(512)
                    val head = ByteArray(160)
                    var got = 0
                    while (got < head.size) {
                        val n = peek.read(head, got, head.size - got)
                        if (n < 0) break
                        got += n
                    }
                    peek.reset()
                    stream = peek
                    val text = String(head, 0, got, Charsets.ISO_8859_1).map { if (it.code in 32..126) it else ' ' }.joinToString("").trim()
                    session.log("proxy: upstream page starts: $text")
                }
            }

            val headers = LinkedHashMap<String, String>()
            headers["Content-Type"] = contentType
            conn.getHeaderField("Content-Range")?.let { headers["Content-Range"] = it }
            conn.getHeaderField("Accept-Ranges")?.let { headers["Accept-Ranges"] = it }
            val len = conn.contentLengthLong
            if (len >= 0L) headers["Content-Length"] = len.toString()
            writeResponseHeaders(out, code, conn.responseMessage ?: "OK", headers)

            if (stream != null) {
                val buf = ByteArray(COPY_BUF_SIZE)
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
            out.flush()
        } catch (e: Exception) {
            session.log("proxy: error ${e.javaClass.simpleName}: ${e.message}")
            try { sendSimple(out, 502, "Bad Gateway", "Upstream fetch failed") } catch (_: Exception) {}
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun openFollowingRedirects(
        startUrl: String,
        method: String,
        baseHeaders: List<Pair<String, String>>,
        rangeHeader: String?
    ): Pair<HttpURLConnection, String> {
        var current = startUrl
        for (hop in 0..MAX_REDIRECTS) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                for ((k, v) in baseHeaders) {
                    setRequestProperty(k, v)
                }
                // EVLC: no User-Agent from the add-on: say plainly that this is EVLC (APP_USER_AGENT)
                if (!hasUserAgent(baseHeaders)) setRequestProperty("User-Agent", APP_USER_AGENT)
                if (rangeHeader != null) setRequestProperty("Range", rangeHeader)
            }
            val code = conn.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Redirect missing Location")
                current = resolveUrl(current, loc.trim())
                continue
            }
            return conn to current
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun rewriteM3u8(body: String, baseUrl: String, session: Session): String {
        val sb = StringBuilder(body.length + 256)
        val lines = body.split('\n')
        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                sb.append('\n')
                continue
            }
            if (trimmed.startsWith("#")) {
                val matcher = URI_ATTR_PATTERN.matcher(line)
                val outLine = StringBuffer()
                while (matcher.find()) {
                    val ref = matcher.group(1) ?: ""
                    val abs = resolveUrl(baseUrl, ref)
                    val id = session.register(abs, "res")
                    val proxied = "http://127.0.0.1:$port/${session.token}/$id"
                    matcher.appendReplacement(outLine, java.util.regex.Matcher.quoteReplacement("URI=\"$proxied\""))
                }
                matcher.appendTail(outLine)
                sb.append(outLine.toString()).append('\n')
            } else {
                val abs = resolveUrl(baseUrl, trimmed)
                val id = session.register(abs, "seg")
                sb.append("http://127.0.0.1:").append(port).append('/').append(session.token).append('/').append(id).append('\n')
            }
        }
        return sb.toString()
    }

    private fun resolveUrl(baseUrl: String, ref: String): String {
        return try {
            URI(baseUrl).resolve(ref).toString()
        } catch (_: Exception) {
            ref
        }
    }

    private fun readCapped(stream: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            if (out.size() + n > maxBytes) throw IllegalStateException("Playlist too large")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun writeResponseHeaders(
        out: OutputStream,
        code: Int,
        reason: String,
        headers: Map<String, String>
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        for ((k, v) in headers) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun sendSimple(out: OutputStream, code: Int, reason: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        writeResponseHeaders(
            out,
            code,
            reason,
            mapOf("Content-Type" to "text/plain; charset=utf-8", "Content-Length" to bytes.size.toString())
        )
        out.write(bytes)
        out.flush()
    }

    private object UriHost {
        fun of(rawUrl: String): String {
            return try {
                URL(rawUrl).host.ifEmpty { "?" }
            } catch (_: Exception) {
                "?"
            }
        }
    }
}