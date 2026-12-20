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

    /** a sample whose name starts with run_ is a whole run result (message and log), any other is one message */
    private fun result(name: String): IrResult {
        val bytes = sample(name).json.toByteArray(Charsets.UTF_8)
        return if (name.startsWith("run_")) AddonIr.parseRun(bytes).result else AddonIr.parse(bytes)
    }

    private fun run(name: String): IrRun = AddonIr.parseRun(sample(name).json.toByteArray(Charsets.UTF_8))

    private fun ok(name: String): IrResult.Ok {
        val r = result(name)
        return r as? IrResult.Ok ?: throw AssertionError("'$name' was rejected: " + (r as IrResult.Rejected).reason)
    }

    private fun listing(name: String) = ok(name).message as IrListing
    private fun resolve(name: String) = ok(name).message as IrResolve
    private fun dialog(name: String) = ok(name).message as IrDialog
    private fun error(name: String) = ok(name).message as IrError

    @Test
    fun everySampleIsAcceptedWithoutCuttingAnything() {
        assertTrue(ShimSamples.all.size > 50)
        for (s in ShimSamples.all) {
            val r = ok(s.name)
            assertEquals("'${s.name}' was cut: ${r.notes}", emptyList<String>(), r.notes)
        }
    }

    @Test
    fun theKindOfEachSampleIsTheOneItsNameSays() {
        for (s in ShimSamples.all) {
            val expected = when {
                s.name == "run_demo_play" -> IrResolve::class
                s.name in setOf("run_error_exception", "run_demo_error", "run_demo_window") -> IrError::class
                s.name.startsWith("run_") -> IrListing::class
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
        assertEquals("This add-on needs something that EVLC does not have yet: a window that waits for the person (the app cannot show windows here).", error("error_unsupported").message)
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

    @Test
    fun theLogOfARunComesThrough() {
        val levels = listOf(IrLogLine(0, "level 0"), IrLogLine(1, "level 1"), IrLogLine(2, "level 2"), IrLogLine(3, "level 3"), IrLogLine(4, "level 4"))
        assertEquals(levels, run("run_log_levels").log)
        assertEquals(listOf(IrLogLine(1, "first"), IrLogLine(3, "second")), run("run_listing_full").log)
        assertEquals(IrLogLine(1, "EVLC demo add-on: action root"), run("run_demo_root").log.first())
        assertTrue(run("run_error_exception").log.any { it.level == 3 && it.text.contains("ValueError") })
    }

    @Test
    fun theDemoAddonRunsThroughTheValidator() {
        val root = ok("run_demo_root").message as IrListing
        assertEquals(8, root.items.size)
        assertEquals(listOf(true, true, false, true, true, true, true, true), root.items.map { it.isFolder })
        assertTrue(root.items[2].isPlayable)
        assertTrue(root.items.all { it.path.startsWith("plugin://plugin.video.evlc.demo/?action=") })

        val list = ok("run_demo_list").message as IrListing
        assertEquals("movies", list.content)
        assertEquals(listOf("title", "video_year"), list.sortMethods)
        assertEquals((2001..2008).toList(), list.items.map { it.info.year })
        assertEquals("addon://plugin.video.evlc.demo/fanart.jpg", list.items[0].art["fanart"])
        assertTrue(list.items.all { it.isPlayable })

        val ask = ok("run_demo_ask").message as IrListing
        assertEquals(listOf("You answered: yes", "You picked: Green", "You typed: word"), ask.items.map { it.label })

        val play = ok("run_demo_play").message as IrResolve
        assertEquals("https://example.com/media/test-2.mp4", play.url)
        assertEquals(mapOf("Referer" to "https://example.com/", "User-Agent" to "EVLC-demo"), play.headers)
        assertEquals(listOf("https://example.com/media/test-2.srt"), play.subtitles)

        assertEquals("The progress bar counted to 5", (ok("run_demo_progress").message as IrListing).items.single().label)
        assertTrue((ok("run_demo_error").message as IrError).message.contains("ZeroDivisionError"))
        assertTrue((ok("run_demo_window").message as IrError).message.contains("does not have yet"))
        assertFalse((ok("run_demo_unknown").message as IrListing).succeeded)
    }

    @Test
    fun everyQuestionOfAnAddonIsAcceptedWithoutCuttingAnything() {
        assertTrue(ShimSamples.hostCalls.size > 30)
        for (c in ShimSamples.hostCalls) {
            val r = AddonIr.parseHostCall(c.op, c.args.toByteArray(Charsets.UTF_8))
            val ok = r as? IrHostResult.Ok ?: throw AssertionError("'${c.name}' was rejected: " + (r as IrHostResult.Rejected).reason)
            assertEquals("'${c.name}' was cut: ${ok.notes}", emptyList<String>(), ok.notes)
            val expected = when (c.op) {
                "dialog" -> IrHostDialog::class
                "progress" -> IrHostProgress::class
                "window" -> IrHostWindow::class
                "setting_set" -> IrHostSetting::class
                "open_settings" -> IrHostOpenSettings::class
                "builtin" -> IrHostBuiltin::class
                else -> throw AssertionError("'${c.name}': the shim sends a call (${c.op}) that the app does not know")
            }
            assertEquals(c.name, expected, ok.call::class)
        }
        assertEquals(setOf("dialog", "progress", "window", "setting_set", "open_settings", "builtin"), ShimSamples.hostCalls.map { it.op }.toSet())
    }

    @Test
    fun theQuestionsMeanWhatTheyShould() {
        fun call(name: String): IrHostCall {
            val c = ShimSamples.hostCalls.first { it.name == name }
            return (AddonIr.parseHostCall(c.op, c.args.toByteArray(Charsets.UTF_8)) as IrHostResult.Ok).call
        }
        assertEquals("yesno", (call("host_dialog_yesno") as IrHostDialog).dialog.type)
        assertEquals(listOf("Red", "Green", "Blue"), (call("host_demo_ask_01_dialog") as IrHostDialog).dialog.options)
        assertEquals(IrHostProgress("plugin.video.test", "update", "", 50, "Half"), call("host_misc_01_progress"))
        assertEquals(IrHostSetting("plugin.video.test", "quality.max", "1080p"), call("host_misc_06_setting_set"))
        assertEquals(IrHostOpenSettings("plugin.video.test"), call("host_misc_07_open_settings"))
        assertEquals(IrHostBuiltin("plugin.video.test", "container.refresh", ""), call("host_misc_08_builtin"))
        assertEquals(IrHostBuiltin("plugin.video.test", "runplugin", "plugin://plugin.video.test/?a=1"), call("host_misc_09_builtin"))
        // the window of an add-on: what the shim says about it arrives complete
        val windowCalls = ShimSamples.hostCalls.filter { it.name.startsWith("host_window_") }.map { c -> (call(c.name) as IrHostWindow) }
        assertEquals(listOf("open", "sync", "sync", "close"), windowCalls.map { it.action })
        val shown = windowCalls[1].state!!
        assertEquals("Resolver", shown.title)
        assertEquals(mapOf("release_title" to "Title red"), shown.props)
        assertEquals(1000, shown.focus)
        assertEquals(listOf("list", "label", "textbox", "progress", "button", "toggle"), shown.controls.map { it.type })
        val list = shown.controls.first { it.type == "list" }
        assertEquals(listOf("Source one", "Source two"), list.items.map { it.label })
        assertEquals(mapOf("provider" to "nyaa", "quality" to "1080", "seeders" to "12"), list.items[0].props)
        assertEquals(0, list.position)
        assertEquals(1, windowCalls[2].state!!.controls.first { it.type == "list" }.position)
        assertEquals(40, shown.controls.first { it.type == "progress" }.percent)
        assertEquals("Auto next", shown.controls.first { it.type == "toggle" }.label)
        val steps = ShimSamples.hostCalls.filter { it.name.startsWith("host_demo_progress_") }.map { call(it.name) as IrHostProgress }
        assertEquals(listOf("create", "update", "update", "update", "update", "update", "close"), steps.map { it.action })
        assertEquals(listOf(20, 40, 60, 80, 100), steps.filter { it.action == "update" }.map { it.percent })
    }
}
