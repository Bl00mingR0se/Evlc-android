
package org.videolan.vlc.addons.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** EVLC: tests for the host and address checks of the add-on engine. */
class IrNetTest {
    private fun cls(h: String) = HostCheck.classify(h)

    private fun refused(raw: String, part: String, schemes: Set<String> = setOf("http", "https")) {
        try {
            IrUrl.check(raw, schemes)
            fail("should have been refused: $raw")
        } catch (e: IrProblem) {
            assertTrue("'${e.message}' should contain '$part'", e.message!!.contains(part))
        }
    }

    @Test
    fun publicAndPrivateHosts() {
        assertEquals(HostClass.PUBLIC_NAME, cls("example.com"))
        assertEquals(HostClass.PUBLIC_NAME, cls("EXAMPLE.COM."))
        assertEquals(HostClass.PUBLIC_NAME, cls("xn--bcher-kva.example"))
        assertEquals(HostClass.PUBLIC_IP, cls("8.8.8.8"))
        assertEquals(HostClass.PUBLIC_IP, cls("172.32.0.1"))
        assertEquals(HostClass.PUBLIC_IP, cls("100.63.255.255"))
        assertEquals(HostClass.LOOPBACK, cls("127.0.0.1"))
        assertEquals(HostClass.LOOPBACK, cls("127.255.0.9"))
        for (h in listOf("10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.1.1", "100.64.0.1", "0.0.0.0", "198.18.0.1", "192.0.2.5")) {
            assertEquals(h, HostClass.PRIVATE_NETWORK, cls(h))
        }
        assertEquals(HostClass.LINK_LOCAL, cls("169.254.169.254"))
        for (h in listOf("localhost", "x.localhost", "printer", "nas.local", "a.b.internal", "router.lan", "box.home.arpa")) {
            assertEquals(h, HostClass.LOCAL_NAME, cls(h))
        }
    }

    @Test
    fun oddAddressSpellingsAreUnusual() {
        for (h in listOf("2130706433", "0x7f.0.0.1", "127.1", "1.2.3", "01.2.3.4", "256.1.1.1", "1.2.3.4.5", "224.0.0.1", "255.255.255.255",
            "-bad.com", "a..b", "exa mple.com", "ex_ample.com", "", "a.-b.com", "[::1")) {
            assertEquals(h, HostClass.UNUSUAL, cls(h))
        }
    }

    @Test
    fun ipv6() {
        assertEquals(HostClass.LOOPBACK, cls("[::1]"))
        assertEquals(HostClass.PRIVATE_NETWORK, cls("[::]"))
        assertEquals(HostClass.LINK_LOCAL, cls("[fe80::1]"))
        assertEquals(HostClass.PRIVATE_NETWORK, cls("[fd00::1]"))
        assertEquals(HostClass.PRIVATE_NETWORK, cls("[2001:db8::1]"))
        assertEquals(HostClass.PUBLIC_IP, cls("[2606:4700:4700::1111]"))
        assertEquals(HostClass.LOOPBACK, cls("[::ffff:127.0.0.1]"))
        assertEquals(HostClass.PRIVATE_NETWORK, cls("[::ffff:10.0.0.1]"))
        assertEquals(HostClass.PUBLIC_IP, cls("[::ffff:8.8.8.8]"))
        assertEquals(HostClass.LOOPBACK, cls("[64:ff9b::7f00:1]"))
        assertEquals(HostClass.LOOPBACK, cls("[2002:7f00:1::]"))
        assertEquals(HostClass.UNUSUAL, cls("[ff02::1]"))
        assertEquals(HostClass.UNUSUAL, cls("[fe80::1%eth0]"))
        assertEquals(HostClass.UNUSUAL, cls("[1:2:3]"))
        assertEquals(HostClass.UNUSUAL, cls("[1::2::3]"))
        assertEquals(HostClass.UNUSUAL, cls("[12345::1]"))
        assertEquals(HostClass.UNUSUAL, cls("[]"))
        assertEquals(HostClass.UNUSUAL, cls("[1:2:3:4:5:6:7:8:9]"))
    }

    @Test
    fun addressIsNormalised() {
        val u = IrUrl.check("HTTPS://Example.COM:8443/a b/\u00fc?x=1#f", setOf("https"))
        assertEquals("https://example.com:8443/a%20b/%C3%BC?x=1#f", u.text)
        assertEquals("https", u.scheme)
        assertEquals("example.com", u.host)
        assertEquals(HostClass.PUBLIC_NAME, u.hostClass)
        assertEquals("http://example.com:80/", IrUrl.check("http://example.com:080/", setOf("http")).text)
        assertEquals("http://[2606:4700::1111]:8080/x", IrUrl.check("http://[2606:4700::1111]:8080/x", setOf("http")).text)
        assertEquals(HostClass.LOOPBACK, IrUrl.check("http://127.0.0.1/", setOf("http")).hostClass)
        assertEquals("https://example.com/", IrUrl.check("  https://example.com/  ", setOf("https")).text)
    }

    @Test
    fun badAddressesAreRefused() {
        refused("https://user:pw@example.com/", "user name")
        refused("https://example.com:0/", "port")
        refused("https://example.com:65536/", "port")
        refused("https://example.com:80a/", "port")
        refused("https://example.com:/", "port")
        refused("ftp://example.com/", "not allowed")
        refused("file:///etc/passwd", "not allowed")
        refused("javascript:alert(1)", "scheme")
        refused("data:text/html,x", "scheme")
        refused("example.com/x", "scheme")
        refused("://x", "scheme")
        refused("https:///path", "no host")
        refused("https://ex\u00e4mple.com/", "non-ASCII")
        refused("https://exa mple.com/", "non-ASCII")
        refused("https://127.1/", "unusual")
        refused("https://0x7f.0.0.1/", "unusual")
        refused("https://2130706433/", "unusual")
        refused("https://example.com/\u0007", "control")
        refused("https://example.com/a\nb", "control")
        refused("https://example.com/" + "a".repeat(9000), "longer")
        refused("", "empty")
        refused("   ", "empty")
        refused("bad scheme://x/", "scheme")
    }

    @Test
    fun pluginAndAddonAddresses() {
        val schemes = setOf("plugin", "addon")
        assertEquals("plugin://plugin.video.otaku/?action=x&y=z%20w", IrUrl.check("plugin://plugin.video.otaku/?action=x&y=z%20w", schemes).text)
        assertNull(IrUrl.check("plugin://plugin.video.otaku/", schemes).hostClass)
        assertEquals("addon://script.module.x/resources/media/icon.png", IrUrl.check("addon://script.module.x/resources/media/icon.png", schemes).text)
        refused("plugin://bad id/", "add-on id", schemes)
        refused("plugin:///x", "add-on id", schemes)
        refused("plugin://", "add-on id", schemes)
        refused("addon://x.y", "file name", schemes)
        refused("addon://x.y/", "file name", schemes)
        refused("addon://x.y/a/../b", "dot segment", schemes)
        refused("addon://x.y/a/./b", "dot segment", schemes)
        refused("addon://x.y/a//b", "dot segment", schemes)
        refused("addon://x.y/a/%2e%2E/b", "encoded", schemes)
        refused("addon://x.y/a%2Fb", "encoded", schemes)
        refused("addon://x.y/a\\b", "backslash", schemes)
        refused("addon://x.y/a?x=1", "query", schemes)
        refused("addon://x.y/a#x", "query", schemes)
        refused("http://example.com/", "not allowed", schemes)
    }
}
