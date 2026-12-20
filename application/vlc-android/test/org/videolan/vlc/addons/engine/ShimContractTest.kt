package org.videolan.vlc.addons.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EVLC: add-on engine, the two sides tested against each other. The Python side (the Kodi shim in application/engine-app) made every
 * message in [ShimSamples] from small add-ons; the Kotlin side ([AddonIr], the validator the app uses) has to accept all of them
 * without cutting anything, and has to read out of them what the shim put in. A name or a field that one side changes alone fails here.
 */
class ShimContractTest {
    private fun sample(name: String): ShimSample =
        ShimSamples.all.firstOrNull { it.name == name } ?: throw AssertionError("no sample '$name': run make_ir_samples.py")

    private fun ok(name: String): IrResult.Ok {
        val r = AddonIr.parse(sample(name).json.toByteArray(Charsets.UTF_8))
        return r as? IrResult.Ok ?: throw AssertionError("'$name' was rejected: " + (r as IrResult.Rejected).reason)
    }

    private fun listing(name: String) = ok(name).message as IrListing
    private fun resolve(name: String) = ok(name).message as IrResolve
    private fun dialog(name: String) = ok(name).message as IrDialog
    private fun error(name: String) = ok(name).message as IrError

    @Test
    fun everySampleIsAcceptedWithoutCuttingAnything() {
        assertTrue(ShimSamples.all.size > 40)
        for (s in ShimSamples.all) {
            val r = ok(s.name)
            assertEquals("'${s.name}' was cut: ${r.notes}", emptyList<String>(), r.notes)
        }
    }

    @Test
    fun theKindOfEachSampleIsTheOneItsNameSays() {
        for (s in ShimSamples.all) {
            val expected = when {
                s.name.startsWith("listing_") -> IrListing::class
                s.name.startsWith("resolve_") -> IrResolve::class
                s.name.startsWith("dialog_") -> IrDialog::class
                s.name.startsWith("error_") || s.name == "nothing" -> IrError::class
                else -> throw AssertionError("sample '${s.name}' has no expected kind")
            }
            assertEquals(s.name, expected, ok(s.name).message::class)
        }
    }

    @Test
    fun theNamesTheShimSendsAreNamesTheAppKnows() {
        assertEquals(AddonIr.CONTENT_TYPES, ShimSamples.contentTypes.toSet())
        assertEquals(AddonIr.ART_KEYS, ShimSamples.artKeys.toSet())
        val unknownSorts = ShimSamples.sortNames - AddonIr.SORT_METHODS
        assertTrue("sort names the app does not know: $unknownSorts", unknownSorts.isEmpty())
        val unknownMedia = ShimSamples.mediaTypes - AddonIr.MEDIA_TYPES
        assertTrue("media types the app does not know: $unknownMedia", unknownMedia.isEmpty())
    }

    @Test
    fun aFullListingKeepsEveryField() {
        val l = listing("listing_full")
        assertEquals("tvshows", l.content)
        assertEquals(listOf("label", "date"), l.sortMethods)
        assertTrue(l.succeeded)
        assertFalse(l.cacheToDisc)
        assertEquals(3, l.items.size)

        val a = l.items[0]
        assertTrue(a.isFolder)
        assertFalse(a.isPlayable)
        assertEquals("Show one", a.label)
        assertEquals("2020", a.label2)
        assertEquals("plugin://plugin.video.test/?action=list&id=1", a.path)
        assertEquals(
            mapOf("thumb" to "http://example.com/t.png", "fanart" to "addon://plugin.video.test/fanart.jpg", "poster" to "https://example.com/p.png"),
            a.art
        )
        assertEquals(
            IrInfo(
                title = "Show one", plot = "Line one\nLine two", year = 2020, durationSeconds = 1500, genre = "Drama, Comedy", mediaType = "episode",
                season = 2, episode = 5, rating = 7.5, premiered = "2020-01-31", showTitle = "Show"
            ),
            a.info
        )
        assertEquals(listOf(IrContextEntry("Info", "plugin://plugin.video.test/?action=info")), a.contextMenu)
        assertEquals(mapOf("Foo" to "bar"), a.properties)

        val p = l.items[1]
        assertTrue(p.isPlayable)
        assertFalse(p.isFolder)
        assertEquals("plugin://plugin.video.test/?action=play", p.path)

        val n = l.items[2]
        assertFalse(n.isPlayable)
        assertFalse(n.isFolder)
    }

    @Test
    fun everyKindOfArtComesThrough() {
        val art = listing("listing_art_keys").items.single().art
        assertEquals(ShimSamples.artKeys.toSet(), art.keys)
        assertTrue(art.values.any { it.startsWith("addon://plugin.video.test/") })
        assertTrue(art.values.any { it.startsWith("https://") })
    }

    @Test
    fun everyMediaTypeComesThrough() {
        val items = listing("listing_mediatypes").items
        assertEquals(ShimSamples.mediaTypes, items.map { it.label })
        for (i in items) assertEquals(i.label, i.info.mediaType)
    }

    @Test
    fun everySortMethodComesThrough() {
        assertEquals(ShimSamples.sortNames.toSet(), listing("listing_sorts").sortMethods.toSet())
    }

    @Test
    fun everyContentTypeComesThrough() {
        for (c in ShimSamples.contentTypes) assertEquals(c, listing("listing_content_$c").content)
        assertEquals("files", listing("listing_content_unknown").content)
    }

    @Test
    fun aFailedListingIsKept() {
        val l = listing("listing_failed")
        assertFalse(l.succeeded)
        assertTrue(l.items.isEmpty())
    }

    @Test
    fun textThatCouldFakeAFileNameOrBreakTheReaderIsHandled() {
        val labels = listing("listing_special_text").items.map { it.label }
        assertEquals(5, labels.size)
        assertEquals("Caf\u00e9 \u2013 \u65e5\u672c\u8a9e", labels[0])
        assertEquals("Smile \uD83D\uDE00 here", labels[1])
        assertFalse("a right-to-left override must not reach the screen", labels[2].contains('\u202e'))
        for (l in labels) assertEquals("'$l' holds a broken character", l, String(l.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
    }

    @Test
    fun streamsComeThroughWithTheirHeadersAndSubtitles() {
        val a = resolve("resolve_plain")
        assertTrue(a.succeeded)
        assertEquals("https://example.com/video.mp4", a.url)
        assertTrue(a.headers.isEmpty())
        assertTrue(a.flags.isEmpty())

        val b = resolve("resolve_headers_subtitles")
        assertEquals("https://cdn.example.com/a.m3u8", b.url)
        assertEquals(mapOf("User-Agent" to "Mozilla/5.0", "Referer" to "https://example.com/"), b.headers)
        assertEquals(listOf("https://example.com/s.srt", "addon://plugin.video.test/sub.vtt"), b.subtitles)
        assertEquals("Episode 1", b.title)

        val c = resolve("resolve_failed")
        assertFalse(c.succeeded)
        assertNull(c.url)
        assertEquals("The add-on could not find a stream to play.", c.message)

        assertEquals(setOf(IrFlag.LAN_PLAYBACK), resolve("resolve_lan").flags)
        assertEquals("rtsp://example.com/live", resolve("resolve_rtsp").url)
        assertEquals("https://example.com/p.mp4", resolve("resolve_player").url)
    }

    @Test
    fun errorsKeepTheirMessageAndATraceWithoutPaths() {
        val e = error("error_exception")
        assertEquals("The add-on stopped because of an error (ValueError).", e.message)
        assertTrue(e.detail.contains("ValueError: boom"))
        assertTrue(e.detail.contains("<plugin.video.test>/default.py"))
        assertTrue("the trace keeps its lines", e.detail.lines().size > 3)
        assertFalse(e.detail.contains("/home/"))
        assertEquals("This add-on needs something that EVLC does not have yet: a window drawn by the add-on.", error("error_unsupported").message)
        assertEquals("The add-on did not return anything.", error("nothing").message)
    }

    @Test
    fun everyKindOfDialogComesThrough() {
        val ok = dialog("dialog_ok")
        assertEquals("ok", ok.type)
        assertEquals("Head", ok.heading)
        assertTrue(ok.text.contains("Line one") && ok.text.contains("Line two"))

        val yn = dialog("dialog_yesno")
        assertEquals("yesno", yn.type)
        assertEquals("Question?", yn.text)
        assertEquals(listOf("Nope", "Yep"), yn.options)

        val custom = dialog("dialog_yesnocustom")
        assertEquals("select", custom.type)
        assertEquals(listOf("No", "Yes", "Custom"), custom.options)

        val sel = dialog("dialog_select")
        assertEquals("select", sel.type)
        assertEquals("Pick one", sel.heading)
        assertEquals(listOf("a", "b", "c"), sel.options)
        assertEquals("1", sel.defaultValue)

        val multi = dialog("dialog_multiselect")
        assertEquals("multiselect", multi.type)
        assertEquals(listOf("x", "y", "z"), multi.options)

        val name = dialog("dialog_input_alphanum")
        assertEquals("input", name.type)
        assertEquals("alphanum", name.inputType)
        assertEquals("default", name.defaultValue)
        assertFalse(name.hidden)

        val secret = dialog("dialog_input_password")
        assertEquals("password", secret.inputType)
        assertTrue(secret.hidden)

        for (kind in listOf("numeric", "date", "time", "ip")) {
            val d = dialog("dialog_input_$kind")
            assertEquals("input", d.type)
            assertEquals(kind, d.inputType)
        }

        for (n in listOf("dialog_notification" to "Message", "dialog_notification_builtin" to "Built in")) {
            val d = dialog(n.first)
            assertEquals("notification", d.type)
            assertEquals("Head", d.heading)
            assertEquals(n.second, d.text)
        }

        val k = dialog("dialog_keyboard")
        assertEquals("input", k.type)
        assertEquals("Heading", k.heading)
        assertEquals("typed", k.defaultValue)
        assertFalse(k.hidden)

        val kh = dialog("dialog_keyboard_hidden")
        assertTrue(kh.hidden)
        assertEquals("password", kh.inputType)

        val tv = dialog("dialog_textviewer")
        assertEquals("ok", tv.type)
        assertEquals("Some long text", tv.text)
    }
}
