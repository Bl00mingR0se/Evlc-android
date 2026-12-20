
package org.videolan.vlc.addons.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** EVLC: tests for the validator of the messages the add-on worker sends back. */
class AddonIrTest {
    private fun ok(json: String): IrResult.Ok {
        val r = AddonIr.parse(json.toByteArray())
        return r as? IrResult.Ok ?: throw AssertionError("rejected: " + (r as IrResult.Rejected).reason)
    }

    private fun rejected(json: String): String {
        val r = AddonIr.parse(json.toByteArray()) as? IrResult.Rejected ?: throw AssertionError("should have been rejected: $json")
        return r.reason
    }

    private fun listing(items: String, extra: String = "") = """{"v":1,"kind":"listing"$extra,"items":[$items]}"""

    @Test
    fun goodListing() {
        val r = ok(
            """{"v":1,"kind":"listing","content":"tvshows","sort":["label","date","bogus"],"cache":true,"items":[
            {"label":"Show A","label2":"2020","path":"plugin://plugin.video.x/?a=1","folder":true,
             "art":{"thumb":"https://example.com/t.png","fanart":"addon://plugin.video.x/fanart.jpg"},
             "info":{"title":"Show A","plot":"line1\nline2","year":2020,"duration":1420,"genre":"Anime","mediatype":"tvshow","rating":8.5,"premiered":"2020-01-02","season":1,"episode":3,"showtitle":"S"},
             "context":[{"label":"Add to library","path":"plugin://plugin.video.x/?a=lib"}],"props":{"IsPlayable":"false"}},
            {"label":"Ep 1","path":"plugin://plugin.video.x/?a=play","playable":true}]}"""
        )
        val l = r.message as IrListing
        assertEquals("tvshows", l.content)
        assertEquals(listOf("label", "date"), l.sortMethods)
        assertTrue(l.cacheToDisc)
        assertTrue(l.succeeded)
        assertEquals(2, l.items.size)
        val a = l.items[0]
        assertTrue(a.isFolder)
        assertFalse(a.isPlayable)
        assertEquals("Show A", a.label)
        assertEquals("2020", a.label2)
        assertEquals("plugin://plugin.video.x/?a=1", a.path)
        assertEquals("https://example.com/t.png", a.art["thumb"])
        assertEquals("addon://plugin.video.x/fanart.jpg", a.art["fanart"])
        assertEquals("line1\nline2", a.info.plot)
        assertEquals(2020, a.info.year)
        assertEquals(1420, a.info.durationSeconds)
        assertEquals("tvshow", a.info.mediaType)
        assertEquals(8.5, a.info.rating!!, 0.0)
        assertEquals("2020-01-02", a.info.premiered)
        assertEquals(1, a.info.season)
        assertEquals(3, a.info.episode)
        assertEquals("S", a.info.showTitle)
        assertEquals(listOf(IrContextEntry("Add to library", "plugin://plugin.video.x/?a=lib")), a.contextMenu)
        assertEquals(mapOf("IsPlayable" to "false"), a.properties)
        assertTrue(l.items[1].isPlayable)
        assertEquals(IrInfo.EMPTY, l.items[1].info)
        assertTrue(l.flags.isEmpty())
        assertTrue(r.notes.toString(), r.notes.isEmpty())
    }

    @Test
    fun badItemsAreDroppedAndTheRestIsKept() {
        val r = ok(
            listing(
                """{"label":"ok","path":"plugin://a.b/"},
                {"label":"js","path":"javascript:alert(1)"},
                {"label":"file","path":"file:///etc/passwd"},
                {"label":"folder http","path":"http://example.com/","folder":true},
                {"path":"plugin://a.b/"},
                {"label":" \u202e ","path":"plugin://a.b/"},
                {"label":"both","path":"plugin://a.b/","folder":true,"playable":true},
                "not an object",
                {"label":"x","path":5}"""
            )
        )
        val l = r.message as IrListing
        assertEquals(listOf("ok"), l.items.map { it.label })
        assertEquals(r.notes.toString(), 8, r.notes.count { it.contains("dropped") })
    }

    @Test
    fun pictureRules() {
        val r = ok(
            listing(
                """{"label":"a","path":"plugin://a.b/","art":{
                "thumb":"http://192.168.1.1/x.png","poster":"https://example.com/a.png","fanart":"addon://plugin.video.x/../../x",
                "banner":"addon://plugin.video.x/b.png","icon":"ftp://example.com/i.png","weird":"https://example.com/w.png","clearlogo":5}}"""
            )
        )
        val art = (r.message as IrListing).items[0].art
        assertEquals(listOf("poster", "banner"), art.keys.toList())
        assertTrue(r.notes.any { it.contains("thumb") && it.contains("non-public") })
        assertTrue(r.notes.any { it.contains("weird") })
    }

    @Test
    fun longListingIsCut() {
        val sb = StringBuilder()
        for (i in 0 until 2100) {
            if (i > 0) sb.append(',')
            sb.append("""{"label":"i$i","path":"plugin://a.b/?i=$i"}""")
        }
        val r = ok(listing(sb.toString()))
        assertEquals(2000, (r.message as IrListing).items.size)
        assertTrue(r.notes.any { it.contains("cut to the first 2000") })
    }

    @Test
    fun goodResolve() {
        val r = ok(
            """{"v":1,"kind":"resolve","url":"https://cdn.example.com/v/master.m3u8?t=1","title":"Episode 1",
            "headers":{"User-Agent":"X/1","Referer":"https://example.com/","Host":"evil","Bad Name":"x","X-Inject":"a\r\nSet-Cookie: b","user-agent":"dup"},
            "subtitles":["https://example.com/s.vtt","http://10.0.0.5/s.vtt","addon://plugin.video.x/s.srt"]}"""
        )
        val m = r.message as IrResolve
        assertTrue(m.succeeded)
        assertEquals("https://cdn.example.com/v/master.m3u8?t=1", m.url)
        assertEquals("Episode 1", m.title)
        assertEquals(listOf("User-Agent", "Referer"), m.headers.keys.toList())
        assertEquals(listOf("https://example.com/s.vtt", "addon://plugin.video.x/s.srt"), m.subtitles)
        assertTrue(m.flags.isEmpty())
        assertTrue(r.notes.any { it.contains("'Host'") })
        assertTrue(r.notes.any { it.contains("X-Inject") })
    }

    @Test
    fun streamOnTheHomeNetworkIsFlagged() {
        val m = ok("""{"v":1,"kind":"resolve","url":"http://192.168.1.20:8096/video.mp4"}""").message as IrResolve
        assertEquals(setOf(IrFlag.LAN_PLAYBACK), m.flags)
        val l = ok(listing("""{"label":"a","path":"http://10.0.0.5/a.mp4","playable":true}""")).message as IrListing
        assertEquals(setOf(IrFlag.LAN_PLAYBACK), l.flags)
        val plain = ok(listing("""{"label":"a","path":"https://example.com/a.mp4","playable":true}""")).message as IrListing
        assertTrue(plain.flags.isEmpty())
    }

    @Test
    fun failedResolve() {
        val m = ok("""{"v":1,"kind":"resolve","succeeded":false,"message":"No stream\u0000 found"}""").message as IrResolve
        assertFalse(m.succeeded)
        assertNull(m.url)
        assertEquals("No stream found", m.message)
    }

    @Test
    fun errorAndDialog() {
        val e = ok("""{"v":1,"kind":"error","message":"","detail":"Traceback:\n  line 1\r\n  line 2"}""").message as IrError
        assertEquals("The add-on reported an error.", e.message)
        assertEquals("Traceback:\n  line 1\n  line 2", e.detail)
        val d = ok("""{"v":1,"kind":"dialog","type":"select","heading":"Pick","options":["a","b"],"default":"a","inputType":"bogus","hidden":true}""").message as IrDialog
        assertEquals("select", d.type)
        assertEquals(listOf("a", "b"), d.options)
        assertEquals("alphanum", d.inputType)
        assertTrue(d.hidden)
        assertTrue(rejected("""{"v":1,"kind":"dialog","type":"launch"}""").contains("unknown dialog type"))
        assertTrue(rejected("""{"v":1,"kind":"dialog"}""").contains("'type'"))
    }

    @Test
    fun wrongShapesAreRejected() {
        assertTrue(rejected("[1,2]").contains("object"))
        assertTrue(rejected("""{"kind":"listing","items":[]}""").contains("version"))
        assertTrue(rejected("""{"v":2,"kind":"listing","items":[]}""").contains("version"))
        assertTrue(rejected("""{"v":1.0,"kind":"error"}""").contains("version"))
        assertTrue(rejected("""{"v":1,"items":[]}""").contains("'kind'"))
        assertTrue(rejected("""{"v":1,"kind":"explode"}""").contains("unknown kind"))
        assertTrue(rejected("""{"v":1,"kind":"listing"}""").contains("items"))
        assertTrue(rejected("""{"v":1,"kind":"listing","items":{}}""").contains("items"))
        assertTrue(rejected("""{"v":1,"kind":"resolve"}""").contains("'url'"))
        assertTrue(rejected("""{"v":1,"kind":"resolve","url":"ftp://x.com/a"}""").contains("not allowed"))
        assertTrue(rejected("""{"v":1,"kind":"resolve","url":"https://127.1/a"}""").contains("unusual"))
        assertTrue(rejected("""{"v":1,""").contains("not valid JSON"))
        assertTrue(rejected("").contains("not valid JSON"))
    }

    @Test
    fun textIsCleaned() {
        val r = ok(
            listing(
                """{"label":"Ab\u202ecd\u200bef\u0007g","path":"plugin://a.b/"},
                {"label":"a\nb\tc","path":"plugin://a.b/","info":{"plot":"x\r\ny\u0000z"}},
                {"label":"${"L".repeat(600)}","path":"plugin://a.b/"},
                {"label":"\ud83d\udc68\u200d\ud83d\udc69","path":"plugin://a.b/"}"""
            )
        )
        val items = (r.message as IrListing).items
        assertEquals("Abcdefg", items[0].label)
        assertEquals("a b c", items[1].label)
        assertEquals("x\nyz", items[1].info.plot)
        assertEquals(512, items[2].label.length)
        assertEquals("\uD83D\uDC68\u200D\uD83D\uDC69", items[3].label)
        assertTrue(r.notes.any { it.contains("'label' cut to 512") })
        assertEquals("", IrText.clean(" \u202e\u2066 ", 10))
        assertEquals("ab", IrText.clean("abcd", 2))
    }

    @Test
    fun infoIsLenient() {
        val r = ok(
            listing("""{"label":"a","path":"plugin://a.b/","info":{"year":99999,"mediatype":"banana","rating":11,"premiered":"yesterday","season":"two","title":"T","episode":2.0}}""")
        )
        val i = (r.message as IrListing).items[0].info
        assertEquals("T", i.title)
        assertNull(i.year)
        assertNull(i.mediaType)
        assertNull(i.rating)
        assertNull(i.premiered)
        assertNull(i.season)
        assertEquals(2, i.episode)
        assertEquals(r.notes.toString(), 5, r.notes.count { it.startsWith("info.") })
    }

    @Test
    fun contextMenuAndPropertiesAreLimited() {
        val entries = (0 until 25).joinToString(",") { """{"label":"e$it","path":"plugin://a.b/?e=$it"}""" }
        val props = (0 until 40).joinToString(",") { """"k$it":"v"""" }
        val r = ok(
            listing(
                """{"label":"a","path":"plugin://a.b/","context":[{"label":"web","path":"https://example.com/"},{"path":"plugin://a.b/"},$entries],
                "props":{"bad name":"x","num":5,$props}}"""
            )
        )
        val item = (r.message as IrListing).items[0]
        assertEquals(20, item.contextMenu.size)
        assertEquals("e0", item.contextMenu[0].label)
        assertEquals(32, item.properties.size)
        assertFalse(item.properties.containsKey("bad name"))
        assertFalse(item.properties.containsKey("num"))
        assertTrue(r.notes.any { it.contains("context entry 0 dropped") })
        assertTrue(r.notes.any { it.contains("context menu cut") })
        assertTrue(r.notes.any { it.contains("properties cut") })
    }

    @Test
    fun unknownFieldsAreNotedNotUsed() {
        val r = ok("""{"v":1,"kind":"listing","zzz":1,"items":[]}""")
        assertTrue(r.notes.any { it.contains("unknown fields ignored") && it.contains("zzz") })
        assertTrue((r.message as IrListing).items.isEmpty())
    }
}
