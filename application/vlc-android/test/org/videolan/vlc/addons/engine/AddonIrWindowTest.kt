package org.videolan.vlc.addons.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** EVLC: tests for the window calls of an add-on (the "window" question to EVLC): what a window of an add-on holds is checked before the app shows it. */
class AddonIrWindowTest {
    private fun call(json: String) = AddonIr.parseHostCall("window", json.toByteArray(Charsets.UTF_8))
    private fun ok(json: String): IrHostResult.Ok =
        call(json) as? IrHostResult.Ok ?: throw AssertionError("rejected: " + (call(json) as IrHostResult.Rejected).reason)
    private fun rejected(json: String): String = (call(json) as? IrHostResult.Rejected ?: throw AssertionError("should have been rejected: $json")).reason
    private fun window(json: String): IrHostWindow = ok(json).call as IrHostWindow

    private val state = """{"title":"Resolver","props":{"release_title":"Title"},"focus":1000,"controls":[
        {"id":1000,"type":"list","position":1,"items":[{"label":"A","label2":"1 GB","props":{"quality":"1080"}},{"label":"B","label2":"","props":{}}]},
        {"id":15,"type":"button","label":"Cancel"},
        {"id":3014,"type":"progress","percent":40},
        {"id":2001,"type":"textbox","text":"line one\nline two"},
        {"id":77,"type":"toggle","label":"Auto","on":true},
        {"id":2000,"type":"label","label":"Trying","label2":"1 of 2"}]}"""

    @Test
    fun aWindowThatIsOpenedHoldsWhatTheAddOnSet() {
        val r = ok("""{"addon":"plugin.video.test","action":"open","window":3,"state":$state}""")
        assertEquals(emptyList<String>(), r.notes)
        val w = r.call as IrHostWindow
        assertEquals("open", w.action)
        assertEquals(3, w.window)
        assertEquals("plugin.video.test", w.addon)
        val s = w.state!!
        assertEquals("Resolver", s.title)
        assertEquals(mapOf("release_title" to "Title"), s.props)
        assertEquals(1000, s.focus)
        assertEquals(listOf("list", "button", "progress", "textbox", "toggle", "label"), s.controls.map { it.type })
        val list = s.controls[0]
        assertEquals(listOf(IrWindowItem("A", "1 GB", mapOf("quality" to "1080")), IrWindowItem("B", "", emptyMap())), list.items)
        assertEquals(1, list.position)
        assertEquals("Cancel", s.controls[1].label)
        assertEquals(40, s.controls[2].percent)
        assertEquals("line one\nline two", s.controls[3].text)
        assertTrue(s.controls[4].on)
        assertEquals("1 of 2", s.controls[5].label2)
    }

    @Test
    fun syncAndStateAndCloseAreCalls() {
        assertEquals(250, window("""{"addon":"a","action":"sync","window":1,"wait":250}""").wait)
        assertEquals(null, window("""{"addon":"a","action":"sync","window":1}""").state)
        assertEquals("a window state arrives with a sync", "Resolver", window("""{"addon":"a","action":"sync","window":1,"wait":0,"state":$state}""").state!!.title)
        assertEquals("state", window("""{"addon":"a","action":"state","window":1,"state":$state}""").action)
        assertEquals("close", window("""{"addon":"a","action":"close","window":9}""").action)
    }

    @Test
    fun aLongWaitIsCutToOneSecond() {
        val r = ok("""{"addon":"a","action":"sync","window":1,"wait":600000}""")
        assertEquals(AddonIr.MAX_WINDOW_WAIT_MS, (r.call as IrHostWindow).wait)
        assertTrue(r.notes.any { it.contains("wait") })
    }

    @Test
    fun aCallThatIsNotWellFormedIsRejected() {
        rejected("""{"addon":"a","action":"open","window":1}""")                                // open without a state
        rejected("""{"addon":"a","action":"state","window":1}""")
        rejected("""{"addon":"a","action":"explode","window":1}""")
        rejected("""{"addon":"a","action":"close"}""")                                           // no window
        rejected("""{"addon":"a","action":"close","window":0}""")
        rejected("""{"addon":"a","action":"close","window":-5}""")
        rejected("""{"addon":"a","action":"close","window":"1"}""")
        rejected("""{"addon":"a","action":"close","window":1.5}""")
        rejected("""{"addon":"a/b","action":"close","window":1}""")                              // not an add-on id
        rejected("""{"action":"close","window":1}""")
        rejected("""{"addon":"a","action":"open","window":1,"state":[]}""")
        rejected("""{"addon":"a","action":"open","window":1,"state":"x"}""")
        rejected("""{"addon":"a","action":"close","window":1,"window":2}""")                    // the same key twice
        rejected("""[]""")
    }

    @Test
    fun aControlThatIsNotWellFormedIsDroppedAndTheRestStays() {
        val s = window("""{"addon":"a","action":"state","window":1,"state":{"title":"T","props":{},"focus":0,"controls":[
            {"id":1,"type":"explode"},{"type":"label","label":"no id"},{"id":2,"type":"label","label":"fine"},{"id":2,"type":"label","label":"twice"},
            "text",{"id":-1,"type":"label"},{"id":3,"type":"button","label":5}]}}""").state!!
        assertEquals(listOf(2, 3), s.controls.map { it.id })
        assertEquals("fine", s.controls[0].label)
        assertEquals("", s.controls[1].label)   // a label that is not text is left out, the button stays
    }

    @Test
    fun whatIsTooBigIsCutAndSaid() {
        val items = (1..400).joinToString(",") { """{"label":"i$it","label2":"","props":{}}""" }
        val controls = (1..60).joinToString(",") { """{"id":$it,"type":"label","label":"l$it"}""" }
        val r = ok("""{"addon":"a","action":"open","window":1,"state":{"title":"T","props":{},"focus":0,"controls":[{"id":1000,"type":"list","position":0,"items":[$items]},$controls]}}""")
        val s = (r.call as IrHostWindow).state!!
        assertEquals(AddonIr.MAX_WINDOW_CONTROLS, s.controls.size)
        assertEquals(AddonIr.MAX_WINDOW_ITEMS, s.controls[0].items.size)
        assertTrue(r.notes.any { it.contains("list items cut") })
        assertTrue(r.notes.any { it.contains("controls cut") })
        val props = (1..40).joinToString(",") { "\"p$it\":\"v\"" }
        val itemProps = (1..20).joinToString(",") { "\"q$it\":\"v\"" }
        val s2 = window("""{"addon":"a","action":"open","window":1,"state":{"title":"T","props":{$props},"focus":0,"controls":[
            {"id":1,"type":"list","position":0,"items":[{"label":"x","label2":"","props":{$itemProps}}]}]}}""").state!!
        assertEquals(AddonIr.MAX_WINDOW_PROPS, s2.props.size)
        assertEquals(AddonIr.MAX_WINDOW_ITEM_PROPS, s2.controls[0].items[0].props.size)
    }

    @Test
    fun textIsCleanedBeforeItIsShown() {
        val s = window("""{"addon":"a","action":"open","window":1,"state":{"title":"T\u202e","props":{"k\u0000":"v\u200b!"},"focus":0,"controls":[
            {"id":1,"type":"label","label":"a\u202eb\u0007c","label2":"x"},{"id":2,"type":"progress","percent":999},{"id":3,"type":"progress","percent":-4},
            {"id":4,"type":"list","position":7,"items":[{"label":"only","label2":"","props":{}}]}]}}""").state!!
        assertEquals("T", s.title)
        assertEquals(mapOf("k" to "v!"), s.props)
        assertEquals("abc", s.controls[0].label)
        assertEquals(100, s.controls[1].percent)
        assertEquals(0, s.controls[2].percent)
        assertEquals(-1, s.controls[3].position)   // a position behind the items is no position
    }

    @Test
    fun unknownFieldsAreIgnoredAndSaid() {
        val r = ok("""{"addon":"a","action":"close","window":1,"colour":"red"}""")
        assertTrue(r.notes.any { it.contains("unknown fields") })
    }
}
