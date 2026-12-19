package org.videolan.vlc.addons.kodi

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Where the API and the site are: the real addresses, or (in the unit tests) a server on their own machine */
class KodiGithubEndpoints(
    val api: String = "https://api.github.com",
    val web: String = "https://github.com"
)

/** What GitHub does not have */
enum class KodiGithubMissing {
    /** No such repository (or it is private: GitHub says the same) */
    REPOSITORY,

    /** The repository is there, a branch or tag of this name is not */
    REF,

    /** The repository is there, a release or tag of this name is not */
    RELEASE,

    /** The release is there, a file of this name is not */
    FILE
}

/** Why the import from GitHub did not go on. None of the texts has anything of the token or of a header. */
sealed class KodiGithubError {
    class NotFound(val what: KodiGithubMissing) : KodiGithubError()

    /** GitHub says that too many requests were made. [resetAtMillis] is when it answers again (-1: it did not say). */
    class RateLimited(val resetAtMillis: Long, val withToken: Boolean) : KodiGithubError() {
        /** In about how many minutes GitHub answers again, as the screen says it: from 1 to 120; -1 when it did not say when */
        fun minutesLeft(now: Long): Int {
            if (resetAtMillis < 0) return -1
            val left = (resetAtMillis - now).coerceAtLeast(0L)
            // a started minute counts as a whole one (no addition that could overflow for a time very far away)
            val minutes = left / 60_000L + (if (left % 60_000L == 0L) 0L else 1L)
            return minutes.coerceIn(1L, 120L).toInt()
        }
    }

    /** The rules (see [KodiGithubPolicy]) or GitHub itself refused. [host] is the host that the rules refused, if it was one. */
    class Refused(val reason: String, val host: String? = null) : KodiGithubError()

    /** A network problem or an answer that could not be used; [reason] is a short text */
    class Failed(val reason: String) : KodiGithubError()

    object Cancelled : KodiGithubError()
}

/** The release that a file or the source code belongs to */
class KodiGithubRelease(val tag: String, val name: String?, val prerelease: Boolean)

/** One thing that can be downloaded: a file of a release, or the source code of a tag or branch */
class KodiGithubSource(
    val owner: String,
    val repo: String,
    /** The tag or branch (null: the default branch) */
    val ref: String?,
    /** The name of the file of a release; null when it is the source code of [ref] */
    val asset: String?,
    /** The first address of the download; every redirect is followed and checked when it is downloaded */
    val url: String,
    /** The size, when GitHub told it; otherwise -1 */
    val sizeBytes: Long
) {
    val isAsset: Boolean get() = asset != null
    val slug: String get() = "$owner/$repo"
}

/** What a repository, a release or a file of the address means for the download */
sealed class KodiGithubPlan {
    /** One thing to download: the user is asked once before it is */
    class One(val source: KodiGithubSource, val release: KodiGithubRelease?) : KodiGithubPlan()

    /** Several files could be it: the user picks one (the source code of the release is the last, when it is offered) */
    class Choose(val sources: List<KodiGithubSource>, val release: KodiGithubRelease?) : KodiGithubPlan()

    /** The file is bigger than [limitBytes], the most that is taken */
    class TooBig(val limitBytes: Long) : KodiGithubPlan()

    class Problem(val error: KodiGithubError) : KodiGithubPlan()
}

/** A download that is open: [input] is the body; [length] is what the server said (or the source said), -1 when not known */
class KodiGithubDownload(
    val source: KodiGithubSource,
    val input: InputStream,
    val length: Long,
    private val reply: KodiHttpReply
) : Closeable {
    override fun close() = reply.close()
}

sealed class KodiGithubOpen {
    class Ok(val download: KodiGithubDownload) : KodiGithubOpen()
    class Problem(val error: KodiGithubError) : KodiGithubOpen()
}

sealed class KodiGithubImport {
    /** The bytes came; [result] is what [KodiImporter] made of them */
    class Imported(val result: KodiImportResult) : KodiGithubImport()

    class Problem(val error: KodiGithubError) : KodiGithubImport()
}

/**
 * A token as GitHub writes them (letters, digits and "_"): this is the one thing that may go into a header, so nothing else does.
 */
object KodiGithubToken {
    private const val MIN_LENGTH = 20
    private const val MAX_LENGTH = 255

    /** The token as it may be sent (the text trimmed), or null when it cannot be one */
    fun clean(text: String?): String? {
        val token = text?.trim() ?: return null
        if (token.length < MIN_LENGTH || token.length > MAX_LENGTH) return null
        if (!token.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' }) return null
        return token
    }
}

/**
 * Finds out what a GitHub address means (a release file, or the source code), and downloads it. Only the user's tap starts it;
 * nothing here runs on its own. The rules: every address, the first and each redirect, goes through [KodiGithubPolicy]; the token
 * (if there is one) goes only to the host of the API, never to a redirect target; no answer is trusted for its size (the copy
 * into the staging area counts the real bytes: see [KodiAddonHandler.stageCopy]); a download is never written anywhere but the
 * staging area of the Kodi folder. Nothing is logged.
 *
 * One fetcher serves one job: [abort] makes the request that is waiting for GitHub fail at once (the Cancel button).
 */
class KodiGithubFetcher(
    private val client: KodiHttpClient,
    private val policy: KodiGithubPolicy = KodiGithubPolicy.GITHUB,
    private val endpoints: KodiGithubEndpoints = KodiGithubEndpoints(),
    token: String? = null,
    private val limits: KodiLimits = KodiLimits.DEFAULT,
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    private val token: String? = KodiGithubToken.clean(token)

    @Volatile
    private var inFlight: KodiHttpReply? = null

    /**
     * Makes the request that waits for an answer, or for more data, fail, and keeps the next one from starting: the connection that is
     * being opened ([KodiHttpClient.abort]) and the answer that is being read. Called by another thread; harmless when nothing waits.
     */
    fun abort() {
        inFlight?.abort()
        client.abort()
    }

    // ---- what to download -----------------------------------------------------------------------------------------------

    /** Asks GitHub (one to three requests) what [ref] stands for. Blocking: not for the main thread. */
    fun plan(ref: KodiGithubRef, control: KodiControl = KodiControl.NONE): KodiGithubPlan {
        return when (ref.kind) {
            KodiGithubKind.LATEST -> when (val latest = apiJson("/repos/${ref.slug}/releases/latest", control)) {
                is Api.Json -> releasePlan(ref, latest.value)
                // no release: the source code of the default branch is what there is (and the check says if the repository is there at all)
                Api.Missing -> sourcePlan(ref, null, control, KodiGithubMissing.REPOSITORY)
                is Api.Error -> KodiGithubPlan.Problem(latest.error)
            }
            KodiGithubKind.RELEASE_TAG -> {
                val tag = ref.ref ?: return KodiGithubPlan.Problem(KodiGithubError.NotFound(KodiGithubMissing.RELEASE))
                when (val release = apiJson("/repos/${ref.slug}/releases/tags/${path(tag)}", control)) {
                    is Api.Json -> releasePlan(ref, release.value)
                    // a tag without a release page is still a tag
                    Api.Missing -> sourcePlan(ref, tag, control, KodiGithubMissing.RELEASE)
                    is Api.Error -> KodiGithubPlan.Problem(release.error)
                }
            }
            KodiGithubKind.SOURCE_REF -> sourcePlan(ref, ref.ref, control, KodiGithubMissing.REF)
            KodiGithubKind.RELEASE_FILE -> {
                val tag = ref.ref ?: return KodiGithubPlan.Problem(KodiGithubError.NotFound(KodiGithubMissing.RELEASE))
                when (val release = apiJson("/repos/${ref.slug}/releases/tags/${path(tag)}", control)) {
                    is Api.Json -> releasePlan(ref, release.value)
                    Api.Missing -> KodiGithubPlan.Problem(KodiGithubError.NotFound(KodiGithubMissing.RELEASE))
                    is Api.Error -> KodiGithubPlan.Problem(release.error)
                }
            }
        }
    }

    /** True when [source] is more than the most that is taken (known before the download for the files of a release) */
    fun isTooBig(source: KodiGithubSource): Boolean = source.sizeBytes > limits.maxArchiveBytes

    private fun releasePlan(ref: KodiGithubRef, json: Any?): KodiGithubPlan {
        val map = json as? Map<*, *> ?: return unreadable()
        val tag = (map["tag_name"] as? String)?.takeIf { KodiGithubRefParser.goodRef(it) }
            ?: return KodiGithubPlan.Problem(KodiGithubError.Failed("the release has a name that is not usable"))
        val release = KodiGithubRelease(tag, clean(map["name"] as? String), map["prerelease"] == true)
        val assets = ArrayList<Asset>()
        val list = map["assets"] as? List<*>
        if (list != null) {
            for (item in list) {
                val asset = asset(item) ?: continue
                assets.add(asset)
            }
        }
        val owner = ref.owner
        val repo = ref.repo
        val sourceCode = makeSource(owner, repo, tag, null, zipballUrl(ref, tag), -1L)
        fun of(asset: Asset) = makeSource(owner, repo, tag, asset.name, asset.url, asset.size)

        if (ref.kind == KodiGithubKind.RELEASE_FILE) {
            val wanted = assets.firstOrNull { it.name == ref.file }
                ?: return KodiGithubPlan.Problem(KodiGithubError.NotFound(KodiGithubMissing.FILE))
            return one(of(wanted), release)
        }
        val kodi = assets.filter { it.name.endsWith(".kodi", ignoreCase = true) }
        val zips = if (kodi.isEmpty()) assets.filter { it.name.endsWith(".zip", ignoreCase = true) } else emptyList()
        return when {
            kodi.size == 1 -> one(of(kodi[0]), release)
            kodi.size > 1 -> KodiGithubPlan.Choose(kodi.map { of(it) }, release)
            zips.isNotEmpty() -> KodiGithubPlan.Choose(zips.map { of(it) } + sourceCode, release)
            else -> one(sourceCode, release)
        }
    }

    private fun one(source: KodiGithubSource, release: KodiGithubRelease?): KodiGithubPlan =
        if (isTooBig(source)) KodiGithubPlan.TooBig(limits.maxArchiveBytes) else KodiGithubPlan.One(source, release)

    /**
     * The source code of [tag] (null: the default branch). Asks GitHub once whether it is there, so that a name with a typo is
     * told before anything is shown or downloaded. [missing] is what to say when it is not; "repository" is checked.
     */
    private fun sourcePlan(ref: KodiGithubRef, tag: String?, control: KodiControl, missing: KodiGithubMissing): KodiGithubPlan {
        val url = zipballUrl(ref, tag)
        when (val found = fetch(url, control, probe = true)) {
            is Fetched.Error -> return KodiGithubPlan.Problem(found.error)
            is Fetched.Missing -> {
                // is the repository there at all?
                val what = if (apiJson("/repos/${ref.slug}", control) is Api.Missing) KodiGithubMissing.REPOSITORY else missing
                return KodiGithubPlan.Problem(KodiGithubError.NotFound(what))
            }
            is Fetched.Ok -> found.reply.close()
        }
        inFlight = null
        val release = if (tag != null && ref.kind == KodiGithubKind.RELEASE_TAG) KodiGithubRelease(tag, null, false) else null
        return KodiGithubPlan.One(makeSource(ref.owner, ref.repo, tag, null, url, -1L), release)
    }

    private fun makeSource(owner: String, repo: String, ref: String?, asset: String?, url: String, size: Long) =
        KodiGithubSource(owner, repo, ref, asset, url, size)

    private fun zipballUrl(ref: KodiGithubRef, tag: String?): String =
        endpoints.api + "/repos/${ref.slug}/zipball" + (if (tag != null) "/" + path(tag) else "")

    private fun path(ref: String) = KodiGithubRefParser.pathEncode(ref, keepSlash = true)

    private class Asset(val name: String, val size: Long, val url: String)

    private fun asset(item: Any?): Asset? {
        val map = item as? Map<*, *> ?: return null
        val name = map["name"] as? String ?: return null
        val url = map["browser_download_url"] as? String ?: return null
        val state = map["state"] as? String
        if (state != null && state != "uploaded") return null
        if (name.isEmpty() || name.length > 200 || name.any { it.code < 32 || it.code == 127 }) return null
        // the file must be one of the site's own, never an address that the answer made up
        if (!url.startsWith(endpoints.web + "/")) return null
        val size = (map["size"] as? Long) ?: -1L
        return Asset(name, size, url)
    }

    private fun clean(text: String?): String? {
        if (text == null) return null
        val shown = text.filter { it.code >= 32 && it.code != 127 }.trim()
        return if (shown.isEmpty()) null else shown.take(120)
    }

    private fun unreadable() = KodiGithubPlan.Problem(KodiGithubError.Failed("GitHub's answer could not be read"))

    // ---- the download ---------------------------------------------------------------------------------------------------

    /** Opens the download of [source]: the bytes are read from [KodiGithubDownload.input], which the caller closes. Blocking. */
    fun open(source: KodiGithubSource, control: KodiControl = KodiControl.NONE): KodiGithubOpen {
        return when (val found = fetch(source.url, control)) {
            is Fetched.Error -> KodiGithubOpen.Problem(found.error)
            is Fetched.Missing -> KodiGithubOpen.Problem(KodiGithubError.NotFound(if (source.isAsset) KodiGithubMissing.FILE else KodiGithubMissing.REF))
            is Fetched.Ok -> {
                val body = found.reply.body()
                if (body == null) {
                    found.reply.close()
                    KodiGithubOpen.Problem(KodiGithubError.Failed("the answer has no content"))
                } else {
                    val said = found.reply.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
                    KodiGithubOpen.Ok(KodiGithubDownload(source, body, said ?: source.sizeBytes, found.reply))
                }
            }
        }
    }

    /**
     * The whole way of [source] up to the question "install it?": the download goes into the staging area of [handler] and is
     * read and unpacked like a file from the phone ([KodiImporter]). Cancel (the control, or [abort]) ends it with
     * [KodiImportResult.Cancelled] and nothing left behind. Blocking.
     */
    fun download(source: KodiGithubSource, handler: KodiAddonHandler, control: KodiControl = KodiControl.NONE): KodiGithubImport {
        return when (val opened = open(source, control)) {
            is KodiGithubOpen.Problem -> KodiGithubImport.Problem(opened.error)
            is KodiGithubOpen.Ok -> {
                try {
                    opened.download.use { download ->
                        val origin = KodiOrigin.GitHub(source.owner, source.repo, source.ref, source.asset)
                        val result = KodiImporter.fromStream(handler, download.input, download.length, origin, control)
                        // an aborted read fails the copy: it was the user's stop, not a problem of the network
                        if (result is KodiImportResult.Failed && control.isCancelled()) {
                            KodiGithubImport.Imported(KodiImportResult.Cancelled)
                        } else {
                            KodiGithubImport.Imported(result)
                        }
                    }
                } finally {
                    inFlight = null
                }
            }
        }
    }

    // ---- requests -------------------------------------------------------------------------------------------------------

    private sealed class Api {
        class Json(val value: Any?) : Api()
        object Missing : Api()
        class Error(val error: KodiGithubError) : Api()
    }

    private sealed class Fetched {
        /** A good answer; the caller reads and closes it */
        class Ok(val reply: KodiHttpReply) : Fetched()
        object Missing : Fetched()
        class Error(val error: KodiGithubError) : Fetched()
    }

    private fun apiJson(path: String, control: KodiControl): Api {
        return when (val found = fetch(endpoints.api + path, control)) {
            is Fetched.Error -> Api.Error(found.error)
            is Fetched.Missing -> Api.Missing
            is Fetched.Ok -> try {
                val text = readText(found.reply.body())
                    ?: return Api.Error(KodiGithubError.Failed("GitHub's answer was too long"))
                Api.Json(KodiJson.parse(text))
            } catch (e: KodiJson.JsonException) {
                Api.Error(KodiGithubError.Failed("GitHub's answer could not be read"))
            } catch (e: IOException) {
                Api.Error(if (control.isCancelled()) KodiGithubError.Cancelled else failed(e))
            } finally {
                found.reply.close()
                inFlight = null
            }
        }
    }

    /** At most [MAX_JSON_BYTES] of the body as text; null when there is more */
    private fun readText(input: InputStream?): String? {
        if (input == null) return ""
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (out.size() + n > MAX_JSON_BYTES) return null
            out.write(buffer, 0, n)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /**
     * One GET with the redirects followed by hand: every address goes through the policy, the token goes only to the API host,
     * and at most [KodiGithubPolicy.maxRedirects] redirects are followed. With [probe] the first redirect means "it is there"
     * and is not followed (the check of a name costs one request, and no download starts).
     */
    private fun fetch(first: String, control: KodiControl, probe: Boolean = false): Fetched {
        var next = first
        var redirects = 0
        while (true) {
            if (control.isCancelled()) return Fetched.Error(KodiGithubError.Cancelled)
            val url = try {
                policy.check(next)
            } catch (e: KodiGithubDenied) {
                return Fetched.Error(KodiGithubError.Refused(e.message ?: "refused", e.host))
            } catch (e: IOException) {
                return Fetched.Error(if (control.isCancelled()) KodiGithubError.Cancelled else failed(e))
            }
            val api = policy.isApi(url)
            val headers = LinkedHashMap<String, String>()
            headers["Accept"] = if (api) "application/vnd.github+json" else "application/octet-stream"
            if (api) headers["X-GitHub-Api-Version"] = "2022-11-28"
            val withToken = api && token != null
            if (withToken) headers["Authorization"] = "Bearer $token"
            val reply = try {
                client.get(url, headers)
            } catch (e: IOException) {
                return Fetched.Error(if (control.isCancelled()) KodiGithubError.Cancelled else failed(e))
            }
            inFlight = reply
            val status = reply.status
            if (status in 200..299) {
                return Fetched.Ok(reply)
            }
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                val location = reply.header("Location")
                reply.close()
                inFlight = null
                if (probe) return if (location != null) Fetched.Ok(EmptyReply) else Fetched.Error(KodiGithubError.Failed("a redirect without an address"))
                if (location == null) return Fetched.Error(KodiGithubError.Failed("a redirect without an address"))
                redirects++
                if (redirects > policy.maxRedirects) return Fetched.Error(KodiGithubError.Failed("too many redirects"))
                next = try {
                    URL(url, location).toString()
                } catch (e: IOException) {
                    return Fetched.Error(KodiGithubError.Failed("a redirect to an address that is not valid"))
                }
                continue
            }
            val error = when {
                status == 404 || status == 410 -> null
                status == 401 || status == 403 || status == 429 -> refusal(reply, status, withToken)
                else -> KodiGithubError.Failed("GitHub answered $status")
            }
            reply.close()
            inFlight = null
            return if (error == null) Fetched.Missing else Fetched.Error(error)
        }
    }

    private fun refusal(reply: KodiHttpReply, status: Int, withToken: Boolean): KodiGithubError {
        val remaining = reply.header("x-ratelimit-remaining")?.trim()?.toLongOrNull()
        val reset = reply.header("x-ratelimit-reset")?.trim()?.toLongOrNull()
        val retryAfter = reply.header("retry-after")?.trim()?.toLongOrNull()
        val limited = status == 429 || (status == 403 && (remaining == 0L || retryAfter != null))
        if (limited) {
            val at = when {
                retryAfter != null -> now() + retryAfter.coerceIn(0L, 86_400L) * 1000L
                reset != null -> reset.coerceIn(0L, 4_000_000_000L) * 1000L
                else -> -1L
            }
            return KodiGithubError.RateLimited(at, withToken)
        }
        return if (status == 401 && withToken) {
            KodiGithubError.Refused("GitHub did not accept the token")
        } else {
            KodiGithubError.Refused("GitHub refused the request ($status)")
        }
    }

    private fun failed(e: IOException): KodiGithubError = KodiGithubError.Failed(
        when (e) {
            is SocketTimeoutException -> "no answer in time"
            is UnknownHostException -> "no connection to the internet"
            is SSLException -> "the secure connection failed"
            else -> "the connection failed"
        }
    )

    /** The answer of a probe that found the name: there is nothing in it to read */
    private object EmptyReply : KodiHttpReply {
        override val status: Int = 302
        override fun header(name: String): String? = null
        override fun body(): InputStream? = null
        override fun abort() {}
        override fun close() {}
    }

    companion object {
        const val MAX_JSON_BYTES = 2 * 1024 * 1024
    }
}
