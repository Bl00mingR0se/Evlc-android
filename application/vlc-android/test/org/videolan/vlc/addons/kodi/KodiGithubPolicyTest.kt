package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.UnknownHostException

class KodiGithubPolicyTest {
    private val publicIp = byteArrayOf(140.toByte(), 82, 112, 3)

    private fun policy(resolve: (String) -> List<ByteArray> = { listOf(publicIp) }) = KodiGithubPolicy(resolve = resolve)

    private fun denied(policy: KodiGithubPolicy, address: String): KodiGithubDenied {
        try {
            policy.check(address)
        } catch (e: KodiGithubDenied) {
            return e
        }
        fail("$address should have been refused")
        throw IllegalStateException()
    }

    @Test
    fun theHostsOfGithubAreAllowedOverHttps() {
        val p = policy()
        for (host in listOf("github.com", "api.github.com", "codeload.github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")) {
            assertEquals(host, p.check("https://$host/x/y?z=1").host)
        }
        assertEquals("api.github.com", p.check("HTTPS://API.GITHUB.COM/repos").host.lowercase())
        assertEquals("api.github.com", p.check("https://api.github.com:443/repos").host)
    }

    @Test
    fun anythingElseIsRefusedAndTheHostIsNamed() {
        val p = policy()
        assertEquals("evil.example.com", denied(p, "https://evil.example.com/x").host)
        assertEquals("github.com.evil.example.com", denied(p, "https://github.com.evil.example.com/x").host)
        assertEquals("raw.githubusercontent.com", denied(p, "https://raw.githubusercontent.com/o/r/main/x").host)
        assertEquals("gist.github.com", denied(p, "https://gist.github.com/x").host)
        assertEquals("127.0.0.1", denied(p, "https://127.0.0.1/x").host)
        assertEquals("localhost", denied(p, "https://localhost/x").host)
    }

    @Test
    fun onlyHttpsOnlyTheStandardPortNoUserName() {
        val p = policy()
        assertEquals("github.com", denied(p, "http://github.com/x").host)
        assertEquals("github.com", denied(p, "https://github.com:8443/x").host)
        assertEquals("github.com", denied(p, "https://github.com:80/x").host)
        assertEquals("github.com", denied(p, "https://user@github.com/x").host)
        assertEquals("github.com", denied(p, "https://user:pw@github.com/x").host)
        denied(p, "ftp://github.com/x")
        // the port of https with another scheme: only the scheme can refuse these
        assertEquals("github.com", denied(p, "http://github.com:443/x").host)
        assertEquals("github.com", denied(p, "ftp://github.com:443/x").host)
        denied(p, "file:///etc/passwd")
        denied(p, "//github.com/x")
        denied(p, "https:///x")
    }

    @Test
    fun oddCharactersAndLongAddressesAreRefused() {
        val p = policy()
        denied(p, "https://github.com/a b")
        denied(p, "https://github.com/a\nb")
        denied(p, "https://github.com/a\\b")
        denied(p, "https://github.com/a\u0000b")
        denied(p, "https://github.com/" + "a".repeat(2000))
        denied(p, "https://github.com/[")
    }

    @Test
    fun aGithubNameThatPointsToThePhoneOrToAPrivateNetworkIsRefused() {
        for (address in listOf(
            byteArrayOf(127, 0, 0, 1), byteArrayOf(10, 1, 2, 3), byteArrayOf(192.toByte(), 168.toByte(), 1, 1),
            byteArrayOf(172.toByte(), 16, 0, 1), byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()), ByteArray(4)
        )) {
            val p = policy { listOf(address) }
            assertEquals("github.com", denied(p, "https://github.com/x").host)
        }
        // one bad address among good ones is enough
        val mixed = policy { listOf(publicIp, byteArrayOf(10, 0, 0, 1)) }
        denied(mixed, "https://github.com/x")
    }

    @Test
    fun aNameThatCannotBeFoundIsANetworkProblemNotARefusal() {
        val p = policy { throw UnknownHostException(it) }
        try {
            p.check("https://github.com/x")
            fail("should not be found")
        } catch (e: UnknownHostException) {
            // the caller tells the user that there is no connection
        }
        val empty = policy { emptyList() }
        try {
            empty.check("https://github.com/x")
            fail("should not be found")
        } catch (e: UnknownHostException) {
            // the same
        }
    }

    @Test
    fun theApiHostIsTheOneThatMayGetTheToken() {
        val p = policy()
        assertTrue(p.isApi(p.check("https://api.github.com/x")))
        assertFalse(p.isApi(p.check("https://github.com/x")))
        assertFalse(p.isApi(p.check("https://codeload.github.com/x")))
        assertFalse(p.isApi(p.check("https://objects.githubusercontent.com/x")))
    }

    @Test
    fun aLooseOnePolicyForAServerOnTheTestMachineOnlyAllowsThatServer() {
        val local = KodiGithubPolicy(hosts = setOf("127.0.0.1"), apiHost = "127.0.0.1", requireHttps = false, port = 4567, publicOnly = false)
        assertEquals("127.0.0.1", local.check("http://127.0.0.1:4567/x").host)
        denied(local, "http://127.0.0.1:4568/x")
        denied(local, "http://127.0.0.1/x")
        denied(local, "http://github.com:4567/x")
    }

    @Test
    fun publicAndPrivateAddresses() {
        fun v4(a: Int, b: Int, c: Int, d: Int) = byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())
        for (public in listOf(v4(8, 8, 8, 8), v4(140, 82, 112, 3), v4(172, 32, 0, 1), v4(100, 63, 0, 1), v4(198, 20, 0, 1), v4(192, 0, 2, 1))) {
            assertTrue(public.joinToString("."), KodiNet.isPublicIp(public))
        }
        for (private in listOf(
            v4(0, 0, 0, 0), v4(10, 0, 0, 1), v4(127, 0, 0, 1), v4(100, 64, 0, 1), v4(100, 127, 0, 1), v4(169, 254, 0, 1), v4(172, 16, 0, 1),
            v4(172, 31, 255, 255), v4(192, 168, 0, 1), v4(192, 0, 0, 8), v4(198, 18, 0, 1), v4(198, 19, 255, 255), v4(224, 0, 0, 1), v4(255, 255, 255, 255)
        )) {
            assertFalse(private.joinToString("."), KodiNet.isPublicIp(private))
        }
        fun v6(vararg head: Int): ByteArray {
            val out = ByteArray(16)
            head.forEachIndexed { i, v -> out[i] = v.toByte() }
            return out
        }
        assertFalse(KodiNet.isPublicIp(v6(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1))) // ::1
        assertFalse(KodiNet.isPublicIp(v6(0xFE, 0x80)))
        assertFalse(KodiNet.isPublicIp(v6(0xFC, 0x00)))
        assertFalse(KodiNet.isPublicIp(v6(0xFD, 0x12)))
        assertFalse(KodiNet.isPublicIp(v6(0xFF, 0x02)))
        assertTrue(KodiNet.isPublicIp(v6(0x26, 0x06, 0x47, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0x11, 0x11, 0x11, 0x11)))
        // an IPv4 address in the form of IPv6 counts as the IPv4 address
        assertFalse(KodiNet.isPublicIp(v6(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF, 0xFF, 127, 0, 0, 1)))
        assertTrue(KodiNet.isPublicIp(v6(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF, 0xFF, 8, 8, 8, 8)))
        // not an address at all
        assertFalse(KodiNet.isPublicIp(ByteArray(3)))
        assertFalse(KodiNet.isPublicIp(ByteArray(5)))
    }
}
