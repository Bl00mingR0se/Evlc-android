package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KodiGithubRefTest {
    private fun ok(text: String): KodiGithubRef {
        val result = KodiGithubRefParser.parse(text)
        assertTrue("$text should be taken, was $result", result is KodiGithubRefResult.Ok)
        return (result as KodiGithubRefResult.Ok).ref
    }

    private fun bad(text: String): KodiGithubProblem {
        val result = KodiGithubRefParser.parse(text)
        assertTrue("$text should be refused", result is KodiGithubRefResult.Bad)
        return (result as KodiGithubRefResult.Bad).problem
    }

    @Test
    fun ownerAndRepoIsTheLatestRelease() {
        val ref = ok("Goldenfreddy0703/Otaku")
        assertEquals("Goldenfreddy0703", ref.owner)
        assertEquals("Otaku", ref.repo)
        assertEquals(KodiGithubKind.LATEST, ref.kind)
        assertNull(ref.ref)
        assertEquals("Goldenfreddy0703/Otaku", ref.slug)
    }

    @Test
    fun theUsualWaysToWriteTheAddressOfARepository() {
        for (text in listOf(
            "https://github.com/o/r",
            "https://github.com/o/r/",
            "https://github.com/o/r.git",
            "https://github.com/o/r?tab=readme-ov-file",
            "https://github.com/o/r#readme",
            "https://www.github.com/o/r",
            "HTTPS://GitHub.com/o/r",
            "github.com/o/r",
            "www.github.com/o/r/",
            "  https://github.com/o/r \n",
            "https://github.com/o/r/releases",
            "https://github.com/o/r/releases/latest"
        )) {
            val ref = ok(text)
            assertEquals(text, "o", ref.owner)
            assertEquals(text, "r", ref.repo)
            assertEquals(text, KodiGithubKind.LATEST, ref.kind)
        }
    }

    @Test
    fun aBranchATagAndAReleaseAreTold() {
        val branch = ok("https://github.com/o/r/tree/main")
        assertEquals(KodiGithubKind.SOURCE_REF, branch.kind)
        assertEquals("main", branch.ref)

        val slashed = ok("https://github.com/o/r/tree/feature/matrix-19")
        assertEquals("feature/matrix-19", slashed.ref)

        val plus = ok("https://github.com/o/r/tree/v1.0.0%2Bbeta.2")
        assertEquals("v1.0.0+beta.2", plus.ref)

        val release = ok("https://github.com/o/r/releases/tag/v1.2.3")
        assertEquals(KodiGithubKind.RELEASE_TAG, release.kind)
        assertEquals("v1.2.3", release.ref)

        val file = ok("https://github.com/o/r/releases/download/v1.2.3/plugin.video.x-1.2.3.kodi")
        assertEquals(KodiGithubKind.RELEASE_FILE, file.kind)
        assertEquals("v1.2.3", file.ref)
        assertEquals("plugin.video.x-1.2.3.kodi", file.file)
    }

    @Test
    fun onlyGithubOverHttpsWithoutAnythingHidden() {
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("http://github.com/o/r"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://evil.example.com/o/r"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://github.com.evil.example.com/o/r"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://evilgithub.com/o/r"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://user@github.com/o/r"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://user:secret@github.com/o/r"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://github.com@evil.example.com/o/r"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://github.com:8443/o/r"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("ftp://github.com/o/r"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("file:///etc/passwd"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("javascript:alert(1)"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://raw.githubusercontent.com/o/r/main/addon.xml"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://codeload.github.com/o/r/zip/main"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://github.com"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("justonename"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("a/b/c"))
        assertEquals(KodiGithubProblem.EMPTY, bad("   "))
        assertEquals(KodiGithubProblem.EMPTY, bad(""))
    }

    @Test
    fun otherPagesOfGithubAreNotRepositories() {
        assertEquals(KodiGithubProblem.OTHER_PAGE, bad("https://github.com/o"))
        assertEquals(KodiGithubProblem.OTHER_PAGE, bad("https://github.com/o/r/blob/main/addon.xml"))
        assertEquals(KodiGithubProblem.OTHER_PAGE, bad("https://github.com/o/r/issues/4"))
        assertEquals(KodiGithubProblem.OTHER_PAGE, bad("https://github.com/o/r/pull/9"))
        assertEquals(KodiGithubProblem.OTHER_PAGE, bad("https://github.com/o/r/tree"))
        assertEquals(KodiGithubProblem.OTHER_PAGE, bad("https://github.com/o/r/releases/tag"))
        assertEquals(KodiGithubProblem.OTHER_PAGE, bad("https://github.com/o/r/releases/download/v1"))
        assertEquals(KodiGithubProblem.OTHER_PAGE, bad("https://github.com/o/r/releases/download/v1/a.kodi/extra"))
    }

    @Test
    fun namesThatCouldReachSomewhereElseAreRefused() {
        assertEquals(KodiGithubProblem.BAD_NAME, bad("../r"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("o/.."))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("o/."))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("-o/r"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/tree/../x"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/tree/a%2F..%2Fb"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/tree/%2e%2e"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/tree/main%00"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/tree/%zz"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/tree/%4"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/tree/caf%C3%A9"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/tree/a%5Cb"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/tree/-flag"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/tree/a.lock"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/tree/a@%7Bb%7D"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/releases/download/v1/..%2Fx.kodi"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/releases/download/v1/a..b.kodi"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/releases/download/v1/.hidden"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/" + "o".repeat(40) + "/r"))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/" + "r".repeat(101)))
        assertEquals(KodiGithubProblem.BAD_NAME, bad("https://github.com/o/r/tree/" + "a".repeat(201)))
    }

    @Test
    fun spacesControlCharactersAndLongTextAreRefused() {
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("o/r x"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://github.com/o/r\n/tree/main"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://github.com/o/r\u0000"))
        assertEquals(KodiGithubProblem.NOT_GITHUB, bad("https://github.com/o/r/" + "a".repeat(500)))
    }

    @Test
    fun refsAreCheckedAsTheyGoIntoAPath() {
        for (good in listOf("main", "v1.0.0", "1.2.3+matrix.1", "feature/x", "release-1.2", "plugin.video.x-1.2.3", "a_b", "a@b")) {
            assertTrue(good, KodiGithubRefParser.goodRef(good))
        }
        for (bad in listOf("", "/a", "a/", "a//b", "a/../b", "..", "a..b", "-a", ".a", "a.", "a.lock", "a/.b", "a/b.lock", "@", "a b", "a?b", "a#b", "a\\b", "a%b", "é")) {
            assertFalse(bad, KodiGithubRefParser.goodRef(bad))
        }
    }

    @Test
    fun namesAreWrittenIntoAnAddressWithEscapes() {
        assertEquals("v1.0.0%2Bbeta", KodiGithubRefParser.pathEncode("v1.0.0+beta"))
        assertEquals("feature%2Fx", KodiGithubRefParser.pathEncode("feature/x"))
        assertEquals("feature/x", KodiGithubRefParser.pathEncode("feature/x", keepSlash = true))
        assertEquals("a%40b", KodiGithubRefParser.pathEncode("a@b"))
        assertEquals("caf%C3%A9", KodiGithubRefParser.pathEncode("café"))
        assertEquals("a-b_c.d", KodiGithubRefParser.pathEncode("a-b_c.d"))
    }

    @Test
    fun aTokenIsLettersDigitsAndUnderscoresOnly() {
        val good = "ghp_" + "a1B2c3D4e5".repeat(3)
        assertEquals(good, KodiGithubToken.clean("  $good\n"))
        assertEquals("github_pat_11ABCDEFG0abcdefghijkl_mnopqrstuvwxyz0123456789", KodiGithubToken.clean("github_pat_11ABCDEFG0abcdefghijkl_mnopqrstuvwxyz0123456789"))
        assertNull(KodiGithubToken.clean(null))
        assertNull(KodiGithubToken.clean(""))
        assertNull(KodiGithubToken.clean("short"))
        assertNull(KodiGithubToken.clean(good + "\r\nX-Evil: 1"))
        assertNull(KodiGithubToken.clean("ghp_" + "a".repeat(20) + " b"))
        assertNull(KodiGithubToken.clean("ghp_" + "a".repeat(20) + "-"))
        assertNull(KodiGithubToken.clean("a".repeat(256)))
    }
}
