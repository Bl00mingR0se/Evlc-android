package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class KodiGithubFetcherTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val root: File get() = File(temp.root, "kodi")
    private val staging: File get() = File(root, "staging")

    private val api = "https://api.github.com"
    private val token = "ghp_" + "Zz9Yy8Xx7W".repeat(3)
    private val policy = KodiGithubPolicy(resolve = { listOf(byteArrayOf(140.toByte(), 82, 112, 3)) })

    private fun fetcher(
        http: FakeHttp,
        token: String? = null,
        limits: KodiLimits = KodiLimits.DEFAULT,
        now: () -> Long = { 1_000_000L },
        policy: KodiGithubPolicy = this.policy
    ) = KodiGithubFetcher(http, policy, KodiGithubEndpoints(), token, limits, now)

    private fun handler(limits: KodiLimits = TestSupport.smallLimits()) = KodiAddonHandler(root, { _, _ -> }, limits, TestSupport.PLENTY)

    private fun ref(kind: KodiGithubKind = KodiGithubKind.LATEST, ref: String? = null, file: String? = null) = KodiGithubRef("o", "r", kind, ref, file)

    private fun assetUrl(tag: String, name: String) = "https://github.com/o/r/releases/download/$tag/$name"

    private class Asset(val name: String, val size: Long, val url: String? = null, val state: String = "uploaded")

    private fun release(tag: String, assets: List<Asset>, prerelease: Boolean = false, name: String? = "Release $tag"): String {
        val list = assets.map { asset ->
            mapOf(
                "name" to asset.name, "size" to asset.size, "state" to asset.state,
                "browser_download_url" to (asset.url ?: assetUrl(tag, asset.name))
            )
        }
        return KodiJson.render(mapOf("tag_name" to tag, "name" to name, "prerelease" to prerelease, "assets" to list))
    }

    private fun zipBytes(id: String = "plugin.video.test", version: String = "1.0.0", requires: List<String> = emptyList()): ByteArray =
        TestSupport.zip(File(temp.root, "made-$id.zip"), TestSupport.addonEntries(id, version, requires)).readBytes()

    private fun one(plan: KodiGithubPlan): KodiGithubPlan.One {
        assertTrue("expected one source, was $plan", plan is KodiGithubPlan.One)
        return plan as KodiGithubPlan.One
    }

    private fun problem(plan: KodiGithubPlan): KodiGithubError {
        assertTrue("expected a problem, was $plan", plan is KodiGithubPlan.Problem)
        return (plan as KodiGithubPlan.Problem).error
    }

    private fun nothingLeft() = assertTrue("left in staging: ${staging.list()?.toList()}", staging.list().isNullOrEmpty())

    // ---- the plan ---------------------------------------------------------------------------------------------------------

    @Test
    fun theNewestReleaseWithOneKodiFileIsThatFile() {
        val http = FakeHttp()
        http.json("$api/repos/o/r/releases/latest", release("v1.2.3", listOf(Asset("notes.txt", 10), Asset("plugin.video.x-1.2.3.kodi", 5000))))
        val plan = one(fetcher(http).plan(ref()))
        assertEquals("plugin.video.x-1.2.3.kodi", plan.source.asset)
        assertEquals(5000L, plan.source.sizeBytes)
        assertEquals("v1.2.3", plan.source.ref)
        assertEquals(assetUrl("v1.2.3", "plugin.video.x-1.2.3.kodi"), plan.source.url)
        assertEquals("v1.2.3", plan.release?.tag)
        assertEquals("Release v1.2.3", plan.release?.name)
        assertFalse(plan.release!!.prerelease)
        assertEquals(1, http.calls.size)
        // GitHub is told what is wanted and who asks, and gets no token that there is none of
        val headers = http.calls[0].headers
        assertEquals("application/vnd.github+json", headers["Accept"])
        assertEquals("2022-11-28", headers["X-GitHub-Api-Version"])
        assertFalse(headers.containsKey("Authorization"))
        assertTrue(http.replies.all { it.closed })
    }

    @Test
    fun severalKodiFilesAreAChoice() {
        val http = FakeHttp()
        http.json("$api/repos/o/r/releases/latest", release("v2", listOf(Asset("a.kodi", 1), Asset("b.KODI", 2), Asset("c.zip", 3))))
        val plan = fetcher(http).plan(ref())
        assertTrue(plan is KodiGithubPlan.Choose)
        val sources = (plan as KodiGithubPlan.Choose).sources
        assertEquals(listOf("a.kodi", "b.KODI"), sources.map { it.asset })
        assertEquals(listOf(1L, 2L), sources.map { it.sizeBytes })
    }

    @Test
    fun withoutKodiFilesTheZipFilesAreOfferedWithTheSourceCodeLast() {
        val http = FakeHttp()
        http.json("$api/repos/o/r/releases/latest", release("v3", listOf(Asset("addon-1.0.zip", 100), Asset("app.apk", 5), Asset("other.ZIP", 200))))
        val plan = fetcher(http).plan(ref())
        val sources = (plan as KodiGithubPlan.Choose).sources
        assertEquals(listOf("addon-1.0.zip", "other.ZIP", null), sources.map { it.asset })
        assertEquals("$api/repos/o/r/zipball/v3", sources.last().url)
        assertEquals("v3", sources.last().ref)
        assertEquals(-1L, sources.last().sizeBytes)
    }

    @Test
    fun aReleaseWithoutFilesIsItsSourceCode() {
        val http = FakeHttp()
        http.json("$api/repos/o/r/releases/latest", release("v1.0+b", listOf(Asset("app.apk", 5))))
        val plan = one(fetcher(http).plan(ref()))
        assertNull(plan.source.asset)
        assertEquals("$api/repos/o/r/zipball/v1.0%2Bb", plan.source.url)
    }

    @Test
    fun withoutAnyReleaseTheMainBranchIsTaken_andTheCheckDoesNotDownloadIt() {
        val http = FakeHttp()
        http.status("$api/repos/o/r/releases/latest", 404)
        http.redirect("$api/repos/o/r/zipball", "https://codeload.github.com/o/r/legacy.zip/refs/heads/main")
        val plan = one(fetcher(http).plan(ref()))
        assertNull(plan.source.asset)
        assertNull(plan.source.ref)
        assertNull(plan.release)
        assertEquals("$api/repos/o/r/zipball", plan.source.url)
        assertEquals(2, http.calls.size)
        assertFalse(http.requested("https://codeload.github.com/o/r/legacy.zip/refs/heads/main"))
    }

    @Test
    fun aRepositoryThatIsNotThereIsToldAsSuch() {
        val http = FakeHttp()
        http.status("$api/repos/o/r/releases/latest", 404)
        http.status("$api/repos/o/r/zipball", 404)
        http.status("$api/repos/o/r", 404)
        val error = problem(fetcher(http).plan(ref())) as KodiGithubError.NotFound
        assertEquals(KodiGithubMissing.REPOSITORY, error.what)
    }

    @Test
    fun aBranchWithATypoIsToldBeforeAnythingIsShown() {
        val http = FakeHttp()
        http.status("$api/repos/o/r/zipball/mian", 404)
        http.json("$api/repos/o/r", "{\"name\":\"r\"}")
        val error = problem(fetcher(http).plan(ref(KodiGithubKind.SOURCE_REF, "mian"))) as KodiGithubError.NotFound
        assertEquals(KodiGithubMissing.REF, error.what)
    }

    @Test
    fun aBranchOrATagOfARepositoryThatIsNotThereIsToldAsSuch() {
        for (kind in listOf(KodiGithubKind.SOURCE_REF, KodiGithubKind.RELEASE_TAG)) {
            val http = FakeHttp()
            http.status("$api/repos/o/r/releases/tags/v1", 404)
            http.status("$api/repos/o/r/zipball/v1", 404)
            http.status("$api/repos/o/r", 404)
            val error = problem(fetcher(http).plan(ref(kind, "v1"))) as KodiGithubError.NotFound
            assertEquals(kind.name, KodiGithubMissing.REPOSITORY, error.what)
        }
    }

    @Test
    fun aBranchThatIsThereIsItsSourceCode() {
        val http = FakeHttp()
        http.redirect("$api/repos/o/r/zipball/feature/x", "https://codeload.github.com/o/r/legacy.zip/refs/heads/feature/x")
        val plan = one(fetcher(http).plan(ref(KodiGithubKind.SOURCE_REF, "feature/x")))
        assertEquals("feature/x", plan.source.ref)
        assertEquals("$api/repos/o/r/zipball/feature/x", plan.source.url)
        assertEquals(1, http.calls.size)
    }

    @Test
    fun aReleaseByItsTag() {
        val http = FakeHttp()
        http.json("$api/repos/o/r/releases/tags/v1", release("v1", listOf(Asset("x.kodi", 77)), prerelease = true))
        val plan = one(fetcher(http).plan(ref(KodiGithubKind.RELEASE_TAG, "v1")))
        assertEquals("x.kodi", plan.source.asset)
        assertTrue(plan.release!!.prerelease)
    }

    @Test
    fun aTagWithoutAReleasePageIsStillATag() {
        val http = FakeHttp()
        http.status("$api/repos/o/r/releases/tags/v9", 404)
        http.redirect("$api/repos/o/r/zipball/v9", "https://codeload.github.com/o/r/legacy.zip/refs/tags/v9")
        val plan = one(fetcher(http).plan(ref(KodiGithubKind.RELEASE_TAG, "v9")))
        assertEquals("v9", plan.source.ref)
        assertNull(plan.source.asset)
        assertEquals("v9", plan.release?.tag)
    }

    @Test
    fun aReleaseThatIsNotThereIsTold() {
        val http = FakeHttp()
        http.status("$api/repos/o/r/releases/tags/v9", 404)
        http.status("$api/repos/o/r/zipball/v9", 404)
        http.json("$api/repos/o/r", "{}")
        val error = problem(fetcher(http).plan(ref(KodiGithubKind.RELEASE_TAG, "v9"))) as KodiGithubError.NotFound
        assertEquals(KodiGithubMissing.RELEASE, error.what)
    }

    @Test
    fun oneFileOfAReleaseByItsName() {
        val http = FakeHttp()
        http.json("$api/repos/o/r/releases/tags/v1", release("v1", listOf(Asset("a.kodi", 1), Asset("b.kodi", 2))))
        val plan = one(fetcher(http).plan(ref(KodiGithubKind.RELEASE_FILE, "v1", "b.kodi")))
        assertEquals("b.kodi", plan.source.asset)
        assertEquals(2L, plan.source.sizeBytes)

        val missing = problem(fetcher(http).plan(ref(KodiGithubKind.RELEASE_FILE, "v1", "c.kodi"))) as KodiGithubError.NotFound
        assertEquals(KodiGithubMissing.FILE, missing.what)

        http.status("$api/repos/o/r/releases/tags/v2", 404)
        val noRelease = problem(fetcher(http).plan(ref(KodiGithubKind.RELEASE_FILE, "v2", "a.kodi"))) as KodiGithubError.NotFound
        assertEquals(KodiGithubMissing.RELEASE, noRelease.what)
    }

    @Test
    fun aFileOverTheLimitIsToldBeforeTheDownload() {
        val limit = KodiLimits.DEFAULT.maxArchiveBytes
        val http = FakeHttp()
        http.json("$api/repos/o/r/releases/latest", release("v1", listOf(Asset("big.kodi", limit + 1))))
        val plan = fetcher(http).plan(ref())
        assertTrue(plan is KodiGithubPlan.TooBig)
        assertEquals(limit, (plan as KodiGithubPlan.TooBig).limitBytes)

        http.json("$api/repos/o/r/releases/tags/v2", release("v2", listOf(Asset("exact.kodi", limit))))
        val exact = one(fetcher(http).plan(ref(KodiGithubKind.RELEASE_TAG, "v2")))
        assertEquals(limit, exact.source.sizeBytes)
        assertFalse(fetcher(http).isTooBig(exact.source))
        assertTrue(fetcher(http).isTooBig(KodiGithubSource("o", "r", null, "x", "u", limit + 1)))
    }

    @Test
    fun answersThatCannotBeUsedAreNotUsed() {
        val http = FakeHttp()
        http.json("$api/repos/o/r/releases/latest", "[]")
        assertEquals("GitHub's answer could not be read", (problem(fetcher(http).plan(ref())) as KodiGithubError.Failed).reason)

        http.json("$api/repos/o/r/releases/latest", "{\"tag_name\": ")
        assertTrue(problem(fetcher(http).plan(ref())) is KodiGithubError.Failed)

        http.json("$api/repos/o/r/releases/latest", "not json at all")
        assertTrue(problem(fetcher(http).plan(ref())) is KodiGithubError.Failed)

        http.json("$api/repos/o/r/releases/latest", "{\"tag_name\": \"v1 beta\"}")
        assertTrue(problem(fetcher(http).plan(ref())) is KodiGithubError.Failed)

        http.json("$api/repos/o/r/releases/latest", "{\"tag_name\": \"../x\"}")
        assertTrue(problem(fetcher(http).plan(ref())) is KodiGithubError.Failed)

        val huge = ByteArray(KodiGithubFetcher.MAX_JSON_BYTES + 10) { ' '.code.toByte() }
        http.on("$api/repos/o/r/releases/latest") { FakeReply(200, emptyMap(), ByteArrayInputStream(huge)) }
        assertEquals("GitHub's answer was too long", (problem(fetcher(http).plan(ref())) as KodiGithubError.Failed).reason)
    }

    @Test
    fun aFileWhoseAddressIsNotOnGithubIsNotOffered() {
        val http = FakeHttp()
        http.json(
            "$api/repos/o/r/releases/latest",
            release(
                "v1",
                listOf(
                    Asset("evil.kodi", 5, url = "https://evil.example.com/o/r/releases/download/v1/evil.kodi"),
                    Asset("half.kodi", 5, state = "starter"),
                    Asset("bad\nname.kodi", 5)
                )
            )
        )
        val plan = one(fetcher(http).plan(ref()))
        assertNull(plan.source.asset)
    }

    // ---- what is asked of GitHub ------------------------------------------------------------------------------------------

    @Test
    fun theTokenGoesToTheApiAndNowhereElse() {
        val http = FakeHttp()
        val assetAddress = assetUrl("v1", "x.kodi")
        http.json("$api/repos/o/r/releases/latest", release("v1", listOf(Asset("x.kodi", 3))))
        val f = fetcher(http, token = token)
        val plan = one(f.plan(ref()))
        assertEquals("Bearer $token", http.calls[0].headers["Authorization"])

        // the file comes from github.com and then from a host of the files: neither gets the token
        http.redirect(assetAddress, "https://objects.githubusercontent.com/abc/x.kodi?sig=1")
        http.bytes("https://objects.githubusercontent.com/abc/x.kodi?sig=1", byteArrayOf(1, 2, 3), mapOf("Content-Length" to "3"))
        val opened = f.open(plan.source)
        assertTrue(opened is KodiGithubOpen.Ok)
        (opened as KodiGithubOpen.Ok).download.close()
        assertFalse(http.callsTo(assetAddress).single().headers.containsKey("Authorization"))
        assertFalse(http.callsTo("https://objects.githubusercontent.com/abc/x.kodi?sig=1").single().headers.containsKey("Authorization"))
        assertEquals("application/octet-stream", http.callsTo(assetAddress).single().headers["Accept"])
    }

    @Test
    fun theTokenOfASourceDownloadStopsAtTheRedirectToTheOtherHost() {
        val http = FakeHttp()
        http.redirect("$api/repos/o/r/zipball/v1", "https://codeload.github.com/o/r/legacy.zip/refs/tags/v1")
        http.bytes("https://codeload.github.com/o/r/legacy.zip/refs/tags/v1", byteArrayOf(1, 2, 3))
        val source = KodiGithubSource("o", "r", "v1", null, "$api/repos/o/r/zipball/v1", -1L)
        val opened = fetcher(http, token = token).open(source)
        (opened as KodiGithubOpen.Ok).download.close()
        assertEquals("Bearer $token", http.calls[0].headers["Authorization"])
        assertFalse(http.calls[1].headers.containsKey("Authorization"))
        assertFalse(http.calls[1].headers.containsKey("X-GitHub-Api-Version"))
    }

    @Test
    fun aTextThatIsNotATokenIsNeverSent() {
        val http = FakeHttp()
        http.json("$api/repos/o/r/releases/latest", release("v1", emptyList()))
        for (bad in listOf("ghp_short", "ghp_" + "a".repeat(30) + "\r\nX-Evil: 1", " ", "has space in the middle of a long text")) {
            http.calls.clear()
            fetcher(http, token = bad).plan(ref())
            assertFalse(bad, http.calls[0].headers.containsKey("Authorization"))
        }
    }

    @Test
    fun aRedirectToAHostOutsideTheListIsRefusedAndNotFollowed() {
        for (target in listOf(
            "https://evil.example.com/x",
            "http://objects.githubusercontent.com/x",
            "http://objects.githubusercontent.com:443/x",
            "https://objects.githubusercontent.com:8443/x",
            "https://user:pw@codeload.github.com/x",
            "https://127.0.0.1/x",
            "https://github.com.evil.example.com/x",
            "https://raw.githubusercontent.com/x",
            "file:///etc/passwd"
        )) {
            val http = FakeHttp()
            http.redirect(assetUrl("v1", "x.kodi"), target)
            http.bytes(target, byteArrayOf(1))
            val source = KodiGithubSource("o", "r", "v1", "x.kodi", assetUrl("v1", "x.kodi"), -1L)
            val opened = fetcher(http).open(source)
            assertTrue("$target: $opened", opened is KodiGithubOpen.Problem)
            val error = (opened as KodiGithubOpen.Problem).error
            assertTrue(target, error is KodiGithubError.Refused)
            assertEquals(target, 1, http.calls.size)
        }
    }

    @Test
    fun theRefusalNamesTheHost() {
        val http = FakeHttp()
        http.redirect(assetUrl("v1", "x.kodi"), "https://evil.example.com/x")
        val source = KodiGithubSource("o", "r", "v1", "x.kodi", assetUrl("v1", "x.kodi"), -1L)
        val error = (fetcher(http).open(source) as KodiGithubOpen.Problem).error as KodiGithubError.Refused
        assertEquals("evil.example.com", error.host)
    }

    @Test
    fun aHostOfGithubThatPointsToAPrivateAddressIsRefused() {
        val private = KodiGithubPolicy(resolve = { host -> listOf(if (host == "objects.githubusercontent.com") byteArrayOf(10, 0, 0, 5) else byteArrayOf(140.toByte(), 82, 112, 3)) })
        val http = FakeHttp()
        http.redirect(assetUrl("v1", "x.kodi"), "https://objects.githubusercontent.com/x")
        http.bytes("https://objects.githubusercontent.com/x", byteArrayOf(1))
        val source = KodiGithubSource("o", "r", "v1", "x.kodi", assetUrl("v1", "x.kodi"), -1L)
        val error = (fetcher(http, policy = private).open(source) as KodiGithubOpen.Problem).error
        assertTrue(error is KodiGithubError.Refused)
        assertFalse(http.requested("https://objects.githubusercontent.com/x"))
    }

    @Test
    fun redirectsAreFollowedUpToTheLimit() {
        val http = FakeHttp()
        val hosts = listOf("github.com", "codeload.github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")
        // 4 redirects are followed
        var from = "https://github.com/o/r/releases/download/v1/x.kodi"
        for (i in 1..4) {
            val to = "https://${hosts[i % hosts.size]}/step$i"
            http.redirect(from, to)
            from = to
        }
        http.bytes(from, byteArrayOf(1, 2))
        val source = KodiGithubSource("o", "r", "v1", "x.kodi", "https://github.com/o/r/releases/download/v1/x.kodi", -1L)
        val ok = fetcher(http).open(source)
        assertTrue(ok is KodiGithubOpen.Ok)
        (ok as KodiGithubOpen.Ok).download.close()

        // a fifth is one too many
        val long = FakeHttp()
        var next = source.url
        for (i in 1..5) {
            val to = "https://${hosts[i % hosts.size]}/step$i"
            long.redirect(next, to)
            next = to
        }
        long.bytes(next, byteArrayOf(1))
        val error = (fetcher(long).open(source) as KodiGithubOpen.Problem).error as KodiGithubError.Failed
        assertEquals("too many redirects", error.reason)
        assertFalse(long.requested(next))
    }

    @Test
    fun aRelativeRedirectStaysOnTheSameHost() {
        val http = FakeHttp()
        http.redirect("https://github.com/o/r/releases/download/v1/x.kodi", "/o/r/files/x.kodi")
        http.bytes("https://github.com/o/r/files/x.kodi", byteArrayOf(5, 6, 7), mapOf("Content-Length" to "3"))
        val source = KodiGithubSource("o", "r", "v1", "x.kodi", "https://github.com/o/r/releases/download/v1/x.kodi", -1L)
        val opened = fetcher(http).open(source) as KodiGithubOpen.Ok
        assertEquals(3L, opened.download.length)
        opened.download.close()
    }

    @Test
    fun aRedirectWithoutAnAddressIsAProblem() {
        val http = FakeHttp()
        http.on("https://github.com/o/r/releases/download/v1/x.kodi") { FakeReply(302) }
        val source = KodiGithubSource("o", "r", "v1", "x.kodi", "https://github.com/o/r/releases/download/v1/x.kodi", -1L)
        assertTrue((fetcher(http).open(source) as KodiGithubOpen.Problem).error is KodiGithubError.Failed)
    }

    // ---- when GitHub says no ----------------------------------------------------------------------------------------------

    @Test
    fun tooManyRequestsAreToldWithTheTimeWhenItWorksAgain() {
        val http = FakeHttp()
        http.status("$api/repos/o/r/releases/latest", 403, mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "1893456000"))
        val error = problem(fetcher(http).plan(ref())) as KodiGithubError.RateLimited
        assertEquals(1_893_456_000_000L, error.resetAtMillis)
        assertFalse(error.withToken)

        val withToken = problem(fetcher(http, token = token).plan(ref())) as KodiGithubError.RateLimited
        assertTrue(withToken.withToken)

        http.status("$api/repos/o/r/releases/latest", 429, mapOf("Retry-After" to "120"))
        val retry = problem(fetcher(http, now = { 5_000L }).plan(ref())) as KodiGithubError.RateLimited
        assertEquals(5_000L + 120_000L, retry.resetAtMillis)

        http.status("$api/repos/o/r/releases/latest", 403, mapOf("retry-after" to "60"))
        assertEquals(1_000_000L + 60_000L, (problem(fetcher(http).plan(ref())) as KodiGithubError.RateLimited).resetAtMillis)

        http.status("$api/repos/o/r/releases/latest", 429)
        assertEquals(-1L, (problem(fetcher(http).plan(ref())) as KodiGithubError.RateLimited).resetAtMillis)
    }

    @Test
    fun abortReachesTheClientThatIsOpeningAConnection() {
        val http = FakeHttp()
        val f = fetcher(http)
        f.abort()
        assertEquals(1, http.aborts.get())
    }

    @Test
    fun theMinutesToWaitAreRoundedUpAndKeptInRange() {
        val now = 1_000_000L
        fun minutes(reset: Long) = KodiGithubError.RateLimited(reset, false).minutesLeft(now)
        assertEquals(-1, minutes(-1L))
        // already over, or less than a minute: one minute, never zero
        assertEquals(1, minutes(now - 5_000L))
        assertEquals(1, minutes(now))
        assertEquals(1, minutes(now + 1L))
        assertEquals(1, minutes(now + 60_000L))
        // a started minute counts as a whole one
        assertEquals(2, minutes(now + 60_001L))
        assertEquals(30, minutes(now + 30 * 60_000L))
        assertEquals(31, minutes(now + 30 * 60_000L + 1L))
        // a time far away (or a wrong clock) does not say more than two hours
        assertEquals(120, minutes(now + 120 * 60_000L))
        assertEquals(120, minutes(now + 10_000L * 60_000L))
        assertEquals(120, minutes(Long.MAX_VALUE))
    }

    @Test
    fun otherRefusalsAndServerErrors() {
        val http = FakeHttp()
        http.status("$api/repos/o/r/releases/latest", 403)
        assertTrue(problem(fetcher(http).plan(ref())) is KodiGithubError.Refused)

        http.status("$api/repos/o/r/releases/latest", 401)
        assertEquals("GitHub refused the request (401)", (problem(fetcher(http).plan(ref())) as KodiGithubError.Refused).reason)
        assertEquals("GitHub did not accept the token", (problem(fetcher(http, token = token).plan(ref())) as KodiGithubError.Refused).reason)

        http.status("$api/repos/o/r/releases/latest", 502)
        assertEquals("GitHub answered 502", (problem(fetcher(http).plan(ref())) as KodiGithubError.Failed).reason)
        assertTrue(http.replies.all { it.closed })
    }

    @Test
    fun noReasonEverHasTheTokenInIt() {
        val http = FakeHttp()
        val statuses = listOf(401, 403, 404, 429, 500, 502)
        for (status in statuses) {
            http.status("$api/repos/o/r/releases/latest", status)
            http.status("$api/repos/o/r/zipball", status)
            http.status("$api/repos/o/r", status)
            val error = problem(fetcher(http, token = token).plan(ref()))
            val text = when (error) {
                is KodiGithubError.Refused -> error.reason
                is KodiGithubError.Failed -> error.reason
                else -> ""
            }
            assertFalse(text, text.contains(token))
            assertFalse(text, text.contains("Bearer"))
        }
    }

    @Test
    fun networkProblemsAreToldInPlainWords() {
        val http = FakeHttp()
        http.failWith = SocketTimeoutException("timed out")
        assertEquals("no answer in time", (problem(fetcher(http).plan(ref())) as KodiGithubError.Failed).reason)
        http.failWith = UnknownHostException("api.github.com")
        assertEquals("no connection to the internet", (problem(fetcher(http).plan(ref())) as KodiGithubError.Failed).reason)
        http.failWith = IOException("boom")
        assertEquals("the connection failed", (problem(fetcher(http).plan(ref())) as KodiGithubError.Failed).reason)

        val noName = KodiGithubPolicy(resolve = { throw UnknownHostException(it) })
        assertEquals("no connection to the internet", (problem(fetcher(FakeHttp(), policy = noName).plan(ref())) as KodiGithubError.Failed).reason)
    }

    @Test
    fun aCancelledJobAsksNothing() {
        val http = FakeHttp()
        val control = TestSupport.RecordingControl(cancelAfterCalls = 0)
        assertTrue(problem(fetcher(http).plan(ref(), control)) is KodiGithubError.Cancelled)
        assertEquals(0, http.calls.size)
    }

    // ---- the download -----------------------------------------------------------------------------------------------------

    @Test
    fun aDownloadIsReadUnpackedAndInstalledWithItsOrigin() {
        val http = FakeHttp()
        http.redirect("$api/repos/o/r/zipball/v1", "https://codeload.github.com/o/r/legacy.zip/refs/tags/v1")
        val data = zipBytes("plugin.video.test", "2.0.0", listOf("script.module.m"))
        http.bytes("https://codeload.github.com/o/r/legacy.zip/refs/tags/v1", data)
        val source = KodiGithubSource("o", "r", "v1", null, "$api/repos/o/r/zipball/v1", -1L)
        val h = handler()
        val control = TestSupport.RecordingControl()

        val done = fetcher(http).download(source, h, control)
        val ready = ((done as KodiGithubImport.Imported).result) as KodiImportResult.Ready
        assertEquals("plugin.video.test", ready.pending.candidates.single().manifest.id)
        // the size of a source archive is not told: the bar has no total
        assertTrue(control.of(KodiPhase.COPYING).isNotEmpty())
        assertTrue(control.of(KodiPhase.COPYING).all { it.third == -1L })

        assertTrue(h.commit(ready.pending) is KodiInstallResult.Ok)
        val record = h.list().single()
        assertEquals("github:o/r", record.origin)
        assertTrue(record.isGitHub)
        assertEquals("v1", record.ref)
        assertNull(record.asset)
        assertNotNull(record.sha256)
        nothingLeft()
        assertTrue(http.replies.all { it.closed })
    }

    @Test
    fun aReleaseFileKeepsItsNameAndItsSizeIsTheBarTotal() {
        val http = FakeHttp()
        val data = zipBytes()
        val url = assetUrl("v1", "plugin.video.test.kodi")
        http.redirect(url, "https://objects.githubusercontent.com/abc")
        http.bytes("https://objects.githubusercontent.com/abc", data, mapOf("Content-Length" to data.size.toString()))
        val source = KodiGithubSource("o", "r", "v1", "plugin.video.test.kodi", url, data.size.toLong())
        val h = handler()
        val control = TestSupport.RecordingControl()
        val ready = (fetcher(http).download(source, h, control) as KodiGithubImport.Imported).result as KodiImportResult.Ready
        assertTrue(control.of(KodiPhase.COPYING).all { it.third == data.size.toLong() })
        h.commit(ready.pending)
        assertEquals("plugin.video.test.kodi", h.list().single().asset)
    }

    @Test
    fun aHeaderThatSaysItIsTooBigStopsBeforeTheFirstByte() {
        val http = FakeHttp()
        var read = false
        http.on("https://github.com/o/r/releases/download/v1/x.kodi") {
            FakeReply(200, mapOf("Content-Length" to "5000000"), object : java.io.InputStream() {
                override fun read(): Int {
                    read = true
                    return -1
                }
            })
        }
        val source = KodiGithubSource("o", "r", "v1", "x.kodi", "https://github.com/o/r/releases/download/v1/x.kodi", -1L)
        val result = (fetcher(http).download(source, handler()) as KodiGithubImport.Imported).result
        assertTrue(result is KodiImportResult.TooBig)
        assertFalse(read)
        nothingLeft()
    }

    @Test
    fun aServerThatTellsLessThanItSendsIsStoppedAtTheLimit() {
        val http = FakeHttp()
        val big = ByteArray(1_200_000) { (it % 251).toByte() }
        http.bytes("https://github.com/o/r/releases/download/v1/x.kodi", big, mapOf("Content-Length" to "1000"))
        val source = KodiGithubSource("o", "r", "v1", "x.kodi", "https://github.com/o/r/releases/download/v1/x.kodi", -1L)
        val result = (fetcher(http).download(source, handler()) as KodiGithubImport.Imported).result
        assertTrue(result is KodiImportResult.TooBig)
        nothingLeft()
    }

    @Test
    fun somethingThatIsNotAnAddonIsInvalidAndLeavesNothing() {
        val http = FakeHttp()
        http.bytes("https://github.com/o/r/releases/download/v1/x.kodi", "this is not a zip file".toByteArray())
        val source = KodiGithubSource("o", "r", "v1", "x.kodi", "https://github.com/o/r/releases/download/v1/x.kodi", -1L)
        val result = (fetcher(http).download(source, handler()) as KodiGithubImport.Imported).result
        assertTrue("was $result", result is KodiImportResult.Invalid)
        nothingLeft()
    }

    @Test
    fun aFileThatIsNotThereIsNotFound() {
        val http = FakeHttp()
        http.status("https://github.com/o/r/releases/download/v1/x.kodi", 404)
        http.status("$api/repos/o/r/zipball/v1", 404)
        val asset = KodiGithubSource("o", "r", "v1", "x.kodi", "https://github.com/o/r/releases/download/v1/x.kodi", -1L)
        val a = (fetcher(http).download(asset, handler()) as KodiGithubImport.Problem).error as KodiGithubError.NotFound
        assertEquals(KodiGithubMissing.FILE, a.what)
        val code = KodiGithubSource("o", "r", "v1", null, "$api/repos/o/r/zipball/v1", -1L)
        val c = (fetcher(http).download(code, handler()) as KodiGithubImport.Problem).error as KodiGithubError.NotFound
        assertEquals(KodiGithubMissing.REF, c.what)
        nothingLeft()
    }

    @Test
    fun aStopDuringTheDownloadLeavesNothing() {
        val http = FakeHttp()
        val data = zipBytes("plugin.video.pad")
        http.bytes("https://github.com/o/r/releases/download/v1/x.kodi", data)
        val source = KodiGithubSource("o", "r", "v1", "x.kodi", "https://github.com/o/r/releases/download/v1/x.kodi", -1L)
        // the first calls are the check before the request and before the copy; the stop comes while the copy runs
        val control = TestSupport.RecordingControl(cancelAfterCalls = 3)
        val result = (fetcher(http).download(source, handler(), control) as KodiGithubImport.Imported).result
        assertTrue("was $result", result is KodiImportResult.Cancelled)
        nothingLeft()
    }

    @Test
    fun aStopMakesAStalledDownloadEndAtOnce() {
        val http = FakeHttp()
        val stalled = StalledStream(ByteArray(10) { 1 })
        http.on("https://github.com/o/r/releases/download/v1/x.kodi") { FakeReply(200, emptyMap(), stalled) }
        val source = KodiGithubSource("o", "r", "v1", "x.kodi", "https://github.com/o/r/releases/download/v1/x.kodi", -1L)
        val flag = AtomicBoolean(false)
        val control = object : KodiControl {
            override fun isCancelled() = flag.get()
            override fun onProgress(phase: KodiPhase, done: Long, total: Long) {}
        }
        val f = fetcher(http)
        var outcome: KodiGithubImport? = null
        val worker = thread { outcome = f.download(source, handler(), control) }
        assertTrue("the download never waited", stalled.entered.await(10, TimeUnit.SECONDS))
        flag.set(true)
        f.abort()
        worker.join(10_000)
        assertFalse("the job did not end", worker.isAlive)
        val result = (outcome as KodiGithubImport.Imported).result
        assertTrue("was $result", result is KodiImportResult.Cancelled)
        assertTrue(http.replies.single().aborted)
        assertTrue(http.replies.single().closed)
        assertEquals("the client was not told to abort", 1, http.aborts.get())
        nothingLeft()
    }

    @Test
    fun aBrokenConnectionIsAFailureNotAStop() {
        val http = FakeHttp()
        val broken = object : java.io.InputStream() {
            var sent = false
            override fun read(): Int = throw IOException("connection reset")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!sent) {
                    sent = true
                    b[off] = 1
                    return 1
                }
                throw IOException("connection reset")
            }
        }
        http.on("https://github.com/o/r/releases/download/v1/x.kodi") { FakeReply(200, emptyMap(), broken) }
        val source = KodiGithubSource("o", "r", "v1", "x.kodi", "https://github.com/o/r/releases/download/v1/x.kodi", -1L)
        val result = (fetcher(http).download(source, handler()) as KodiGithubImport.Imported).result
        assertTrue("was $result", result is KodiImportResult.Failed)
        nothingLeft()
    }

    @Test
    fun abortWithNothingInFlightDoesNothing() {
        fetcher(FakeHttp()).abort()
    }
}
