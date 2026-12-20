package org.videolan.vlc.addons.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** EVLC: tests for what EVLC's player is given for a stream that an add-on found. */
class AddonPlaybackPlanTest {
    private fun resolve(
        url: String? = "https://cdn.example.com/a.m3u8", succeeded: Boolean = true, headers: Map<String, String> = emptyMap(),
        subtitles: List<String> = emptyList(), title: String? = "Episode 1", flags: Set<IrFlag> = emptySet()
    ) = IrResolve(succeeded, url, headers, subtitles, title, "", flags)

    @Test
    fun aStreamIsPlayedWithTheHeadersThePlayerCanSend() {
        val p = AddonPlaybackPlan.of(resolve(headers = linkedMapOf("User-Agent" to "UA/1", "referrer" to "https://site.example/", "Cookie" to "x=1", "Origin" to "https://o")))!!
        assertEquals("https://cdn.example.com/a.m3u8", p.url)
        assertEquals(listOf("User-Agent" to "UA/1", "Referer" to "https://site.example/"), p.headers)
        assertEquals(listOf("Cookie", "Origin"), p.ignoredHeaders)
        assertEquals("Episode 1", p.title)
        assertFalse(p.onLocalNetwork)
        assertNull(p.subtitle)
    }

    @Test
    fun theFirstOfTwoNamesForTheSameHeaderWins() {
        val p = AddonPlaybackPlan.of(resolve(headers = linkedMapOf("Referer" to "https://a/", "referrer" to "https://b/")))!!
        assertEquals(listOf("Referer" to "https://a/"), p.headers)
    }

    @Test
    fun nothingToPlayGivesNoPlan() {
        assertNull(AddonPlaybackPlan.of(resolve(succeeded = false)))
        assertNull(AddonPlaybackPlan.of(resolve(url = null)))
        assertNull(AddonPlaybackPlan.of(resolve(url = "   ")))
    }

    @Test
    fun theTitleHasAFallbackAndTheFirstWebSubtitleIsUsed() {
        val p = AddonPlaybackPlan.of(resolve(title = null, subtitles = listOf("addon://x/sub.srt", "https://subs.example/en.vtt", "http://subs.example/de.vtt")))!!
        assertEquals("Add-on stream", p.title)
        assertEquals("https://subs.example/en.vtt", p.subtitle)
    }

    @Test
    fun anAddressOnALocalNetworkIsMarkedSoThePersonIsAskedFirst() {
        assertTrue(AddonPlaybackPlan.of(resolve(url = "http://192.168.1.20:8096/v.mkv", flags = setOf(IrFlag.LAN_PLAYBACK)))!!.onLocalNetwork)
    }
}
