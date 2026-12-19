package org.videolan.vlc.addons.kodi

import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.util.Locale

/** The rules refused an address; [host] is the name of the host that was refused (null when the address has none) */
class KodiGithubDenied(val host: String?, message: String) : Exception(message)

/**
 * Which addresses the import from GitHub may talk to, checked for the first address and again for every redirect. Defaults are
 * the real rules: https only, the standard port, no user name, and one of a short list of GitHub's own host names (never a
 * pattern, never a sub-domain that is not in the list). A host whose name points to the phone itself or to a private network is
 * refused too ([KodiNet.isPublicIp], the same rules as for the add-ons of E-VLC, kept here so that the two areas do not depend on each other). The unit tests build a looser policy for a server on
 * their own machine; the app never does.
 *
 * Known limit: the check of the addresses and the connection ask the name server separately, so a name server that changes its
 * answer in between (DNS rebinding) is not caught. The list of host names is the main protection; this check is a second one.
 */
class KodiGithubPolicy(
    /** Hosts that may be reached, in lower case */
    val hosts: Set<String> = DEFAULT_HOSTS,
    /** The host of the API: the only one that may receive a token */
    val apiHost: String = API_HOST,
    val requireHttps: Boolean = true,
    /** The only port that may be used; an address without a port uses the default of its scheme */
    val port: Int = 443,
    val publicOnly: Boolean = true,
    val maxRedirects: Int = 4,
    private val resolve: (String) -> List<ByteArray> = { host -> InetAddress.getAllByName(host).map { it.address } }
) {
    /** The address as a URL when the rules allow it, otherwise [KodiGithubDenied]. A name that cannot be found is an [java.io.IOException]. */
    fun check(raw: String): URL {
        if (raw.length > MAX_URL_LENGTH) throw KodiGithubDenied(null, "the address is too long")
        if (raw.any { it.code < 32 || it.code == 127 || it == ' ' || it == '\\' }) throw KodiGithubDenied(null, "the address has characters that it may not have")
        val uri = try {
            URI(raw)
        } catch (e: URISyntaxException) {
            throw KodiGithubDenied(null, "not a valid address")
        }
        val scheme = uri.scheme?.lowercase(Locale.ENGLISH)
        if (scheme != "https" && !(scheme == "http" && !requireHttps)) throw KodiGithubDenied(uri.host, "only https addresses are allowed")
        if (uri.rawUserInfo != null) throw KodiGithubDenied(uri.host, "addresses with a user name are not allowed")
        val host = uri.host?.lowercase(Locale.ENGLISH) ?: throw KodiGithubDenied(null, "the address has no host")
        val usedPort = if (uri.port != -1) uri.port else if (scheme == "https") 443 else 80
        if (usedPort != port) throw KodiGithubDenied(host, "only the standard port is allowed")
        if (host !in hosts) throw KodiGithubDenied(host, "the host $host is not one of GitHub's")
        if (publicOnly) {
            val addresses = resolve(host)
            if (addresses.isEmpty()) throw java.net.UnknownHostException(host)
            for (address in addresses) {
                if (!KodiNet.isPublicIp(address)) throw KodiGithubDenied(host, "the host $host points to this phone or to a private network")
            }
        }
        return URL(uri.toASCIIString())
    }

    /** True when [url] is on the host of the API (the only one that may get the token) */
    fun isApi(url: URL): Boolean = url.host.equals(apiHost, ignoreCase = true)

    companion object {
        const val API_HOST = "api.github.com"
        const val MAX_URL_LENGTH = 2000

        /**
         * The hosts of a download from GitHub: the site (release downloads and source archives start there), the API, the
         * host that the source archives come from, and the hosts that release files come from.
         */
        val DEFAULT_HOSTS: Set<String> = setOf(
            "github.com",
            API_HOST,
            "codeload.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com"
        )

        val GITHUB = KodiGithubPolicy()
    }
}

/** Network rules that do not need a network */
object KodiNet {
    /** True for an address on the internet, false for one that belongs to the phone or to a private network (IPv4: 4 bytes, IPv6: 16 bytes) */
    fun isPublicIp(address: ByteArray): Boolean {
        val b = IntArray(address.size) { address[it].toInt() and 0xFF }
        if (b.size == 4) return isPublicV4(b[0], b[1], b[2])
        if (b.size != 16) return false
        val firstTenZero = (0 until 10).all { b[it] == 0 }
        val mapped = firstTenZero && b[10] == 0xFF && b[11] == 0xFF
        val compatible = (0 until 12).all { b[it] == 0 }
        val nat64 = b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xFF && b[3] == 0x9B && (4 until 12).all { b[it] == 0 }
        if (mapped || compatible || nat64) return isPublicV4(b[12], b[13], b[14])
        if ((b[0] and 0xFE) == 0xFC) return false // fc00::/7, the private range
        if (b[0] == 0xFE && (b[1] and 0x80) == 0x80) return false // fe80::/10 (link-local) and fec0::/10 (site-local)
        if (b[0] == 0xFF) return false // multicast
        return true
    }

    private fun isPublicV4(b0: Int, b1: Int, b2: Int): Boolean {
        if (b0 == 0 || b0 == 10 || b0 == 127) return false
        if (b0 == 100 && b1 in 64..127) return false // shared address space of the carriers
        if (b0 == 169 && b1 == 254) return false
        if (b0 == 172 && b1 in 16..31) return false
        if (b0 == 192 && b1 == 168) return false
        if (b0 == 192 && b1 == 0 && b2 == 0) return false
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return false
        if (b0 >= 224) return false // multicast and reserved
        return true
    }
}
