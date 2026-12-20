package org.videolan.vlc.addons.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** EVLC: tests for the two readers of what the engine sends while an add-on runs: the result of a run, and the add-on's questions to EVLC. */
class AddonIrRunTest {
    private val err = """{"v":1,"kind":"error","message":"m","detail":""}"""

    private fun run(json: String) = AddonIr.parseRun(json.toByteArray(Charsets.UTF_8))
    private fun call(op: String, json: String) = AddonIr.parseHostCall(op, json.toByteArray(Charsets.UTF_8))
    private fun okCall(op: String, json: String): IrHostResult.Ok =
        call(op, json) as? IrHostResult.Ok ?: throw AssertionError("rejected: " + (call(op, json) as IrHostResult.Rejected).reason)

    private fun rejectedCall(op: String, json: String): String =
        (call(op, json) as? IrHostResult.Rejected ?: throw AssertionError("should have been rejected: $op $json")).reason

    // ---- the result of a run
    @Test
    fun aRunHasAMessageAndALog() {
        val r = run("""{"ir":$err,"log":[[1,"hello"],[3,"bad thing"]]}""")
        assertTrue(r.result is IrResult.Ok)
        assertEquals(IrError("m", ""), (r.result as IrResult.Ok).message)
        assertEquals(listOf(IrLogLine(1, "hello"), IrLogLine(3, "bad thing")), r.log)
    }

    @Test
    fun aRunWithoutAMessageIsRejected() {
        assertTrue(run("""{"log":[]}""").result is IrResult.Rejected)
        assertTrue(run("""{"ir":null,"log":[]}""").result is IrResult.Rejected)
        assertTrue(run("""{"ir":{"v":2,"kind":"error"},"log":[]}""").result is IrResult.Rejected)
    }

    @Test
    fun aRunThatIsNotAnObjectOrNotJsonIsRejected() {
        assertTrue(run("[]").result is IrResult.Rejected)
        assertTrue(run("not json").result is IrResult.Rejected)
        assertTrue(run("""{"ir":$err,"ir":$err}""").result is IrResult.Rejected) // the same key twice
        assertTrue(run("").result is IrResult.Rejected)
    }

    @Test
    fun badLogLinesAreLeftOutAndTheRestIsKept() {
        val r = run("""{"ir":$err,"log":[[1],"x",[1,2],["a","b"],[7,"high"],[-3,"low"],[2,"ok\u0007bell"],null]}""")
        assertTrue(r.result is IrResult.Ok)
        assertEquals(listOf(IrLogLine(6, "high"), IrLogLine(0, "low"), IrLogLine(2, "okbell")), r.log)
        assertTrue(run("""{"ir":$err,"log":"not a list"}""").log.isEmpty())
        assertTrue(run("""{"ir":$err}""").log.isEmpty())
    }

    @Test
    fun theLogIsCut() {
        val many = (1..500).joinToString(",") { "[1,\"line $it\"]" }
        val r = run("""{"ir":$err,"log":[$many]}""")
        assertEquals(AddonIr.MAX_LOG_LINES, r.log.size)
        assertEquals("line 1", r.log.first().text)
        val long = "x".repeat(2000)
        assertEquals(500, run("""{"ir":$err,"log":[[1,"$long"]]}""").log.single().text.length)
    }

    // ---- the questions of the add-on
    @Test
    fun aDialogCall() {
        val r = okCall("dialog", """{"addon":"plugin.video.x","message":{"v":1,"kind":"dialog","type":"yesno","heading":"H","text":"T","options":["No","Yes"]}}""")
        val c = r.call as IrHostDialog
        assertEquals("plugin.video.x", c.addon)
        assertEquals("yesno", c.dialog.type)
        assertEquals(listOf("No", "Yes"), c.dialog.options)
        assertEquals(emptyList<String>(), r.notes)
    }

    @Test
    fun aDialogCallThatIsNotADialogIsRejected() {
        rejectedCall("dialog", """{"addon":"a","message":{"v":1,"kind":"listing","items":[]}}""")
        rejectedCall("dialog", """{"addon":"a","message":{"v":2,"kind":"dialog","type":"ok"}}""")
        rejectedCall("dialog", """{"addon":"a","message":{"v":1,"kind":"dialog","type":"launch missiles"}}""")
        rejectedCall("dialog", """{"addon":"a"}""")
        rejectedCall("dialog", """{"addon":"a","message":"text"}""")
    }

    @Test
    fun aProgressCall() {
        val c = okCall("progress", """{"addon":"a.b","action":"update","heading":"H","percent":40,"text":"Step 2"}""").call as IrHostProgress
        assertEquals(IrHostProgress("a.b", "update", "H", 40, "Step 2"), c)
        assertEquals(100, (okCall("progress", """{"addon":"a","action":"update","percent":150}""").call as IrHostProgress).percent)
        assertEquals(0, (okCall("progress", """{"addon":"a","action":"create","percent":-5}""").call as IrHostProgress).percent)
        val silly = okCall("progress", """{"addon":"a","action":"update","percent":99999999999}""")
        assertEquals(0, (silly.call as IrHostProgress).percent)
        assertTrue(silly.notes.isNotEmpty())
        rejectedCall("progress", """{"addon":"a","action":"explode"}""")
        rejectedCall("progress", """{"addon":"a"}""")
    }

    @Test
    fun aSettingCall() {
        assertEquals(IrHostSetting("a", "quality.max", "1080p"), okCall("setting_set", """{"addon":"a","key":"quality.max","value":"1080p"}""").call)
        assertEquals(IrHostSetting("a", "k", ""), okCall("setting_set", """{"addon":"a","key":"k"}""").call)
        rejectedCall("setting_set", """{"addon":"a","key":"has space","value":"x"}""")
        rejectedCall("setting_set", """{"addon":"a","key":"","value":"x"}""")
        rejectedCall("setting_set", """{"addon":"a","key":"../../x","value":"x"}""".replace("/", "/"))
        rejectedCall("setting_set", """{"addon":"a","value":"x"}""")
    }

    @Test
    fun aSettingsAndABuiltinCall() {
        assertEquals(IrHostOpenSettings("a"), okCall("open_settings", """{"addon":"a"}""").call)
        assertEquals(IrHostBuiltin("a", "container.refresh", ""), okCall("builtin", """{"addon":"a","name":"Container.Refresh","arg":""}""").call)
        assertEquals(IrHostBuiltin("a", "runplugin", "plugin://b/?x=1"), okCall("builtin", """{"addon":"a","name":"runplugin","arg":"plugin://b/?x=1"}""").call)
        rejectedCall("builtin", """{"addon":"a","name":"Run Plugin"}""")
        rejectedCall("builtin", """{"addon":"a","name":""}""")
        rejectedCall("builtin", """{"addon":"a","name":"1abc"}""")
        rejectedCall("builtin", """{"addon":"a"}""")
    }

    @Test
    fun theAddonNameIsAPlainId() {
        for (bad in listOf("", "../x", "a/b", "a b", ".hidden", "x".repeat(129), "a\\u0000b")) {
            rejectedCall("open_settings", """{"addon":"$bad"}""")
        }
        rejectedCall("open_settings", """{"addon":5}""")
        rejectedCall("open_settings", """{}""")
    }

    @Test
    fun aNameWithHiddenCharactersIsRefusedNotCleanedIntoAnotherName() {
        rejectedCall("setting_set", """{"addon":"a","key":"qua\u0000lity","value":"x"}""")
        rejectedCall("builtin", """{"addon":"a","name":"con\u200btainer.refresh"}""")
        rejectedCall("open_settings", """{"addon":"plugin.video.x\u202e"}""")
    }

    @Test
    fun anUnknownCallOrBrokenArgumentsAreRejected() {
        rejectedCall("format_phone", """{"addon":"a"}""")
        rejectedCall("", """{"addon":"a"}""")
        rejectedCall("dialog", "[]")
        rejectedCall("dialog", "not json")
        rejectedCall("open_settings", """{"addon":"a","addon":"b"}""")
        val extra = okCall("open_settings", """{"addon":"a","surprise":1}""")
        assertEquals(IrHostOpenSettings("a"), extra.call)
        assertTrue(extra.notes.single().contains("unknown fields"))
    }
}
