package org.videolan.mobile.app.spike

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import org.videolan.vlc.addons.engine.AddonIr
import org.videolan.vlc.addons.engine.IrDialog
import org.videolan.vlc.addons.engine.IrError
import org.videolan.vlc.addons.engine.IrFlag
import org.videolan.vlc.addons.engine.IrHostBuiltin
import org.videolan.vlc.addons.engine.IrHostDialog
import org.videolan.vlc.addons.engine.IrHostOpenSettings
import org.videolan.vlc.addons.engine.IrHostProgress
import org.videolan.vlc.addons.engine.IrHostResult
import org.videolan.vlc.addons.engine.IrHostSetting
import org.videolan.vlc.addons.engine.IrItem
import org.videolan.vlc.addons.engine.IrListing
import org.videolan.vlc.addons.engine.IrResolve
import org.videolan.vlc.addons.engine.IrResult

/**
 * EVLC: add-on engine test (branch py-spike). A small browser for the demo add-on that runs in the engine app: EVLC sends the address,
 * the engine runs the add-on (Python) and answers with plain data, EVLC checks it (AddonIr) and shows it. A tap on a folder runs the next
 * address; the add-on's questions (yes/no, choice, text, progress bar) come to this screen as real dialogs. Nothing from the engine is
 * used before AddonIr has checked it, and a question is only answered when it comes from the add-on that was asked to run.
 */
class EngineBrowserActivity : Activity() {
    companion object {
        const val DEMO_ID = "plugin.video.evlc.demo"
        const val CALL_LIMIT_MS = 20000
        const val MAX_LOG_CHARS = 20000
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var client: EngineClient
    private lateinit var titleView: TextView
    private lateinit var status: TextView
    private lateinit var list: ListView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private val logText = StringBuilder()
    private val history = ArrayList<String>()
    private var current: IrListing? = null
    private var currentUrl = ""
    private var busy = false
    private var busySince = 0L
    private var progress = ""

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        client = EngineClient(this) { line -> addLog(line) }
        client.onHostCall = { runId, callId, op, args -> onHostCall(runId, callId, op, args) }

        val page = LinearLayout(this)
        page.orientation = LinearLayout.VERTICAL
        page.setPadding(32, 48, 32, 32)
        page.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(32 + insets.systemWindowInsetLeft, 48 + insets.systemWindowInsetTop,
                32 + insets.systemWindowInsetRight, 32 + insets.systemWindowInsetBottom)
            insets
        }

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        val back = Button(this)
        back.text = "Back"
        back.setOnClickListener { goBack() }
        val start = Button(this)
        start.text = "Start again"
        start.setOnClickListener {
            history.clear()
            currentUrl = ""
            open("plugin://$DEMO_ID/", false)
        }
        bar.addView(back)
        bar.addView(start)
        page.addView(bar)

        titleView = TextView(this)
        titleView.textSize = 14f
        page.addView(titleView)
        status = TextView(this)
        page.addView(status)

        list = ListView(this)
        list.setOnItemClickListener { _, _, position, _ -> onItem(position) }
        page.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 2f))

        logView = TextView(this)
        logView.textSize = 11f
        logView.setTextIsSelectable(true)
        logScroll = ScrollView(this)
        logScroll.addView(logView)
        page.addView(logScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(page)

        open("plugin://$DEMO_ID/", false)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        client.close()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (history.isEmpty()) super.onBackPressed() else goBack()
    }

    private fun goBack() {
        if (busy) return
        if (history.isEmpty()) {
            finish()
            return
        }
        open(history.removeAt(history.size - 1), false)
    }

    /** EVLC asks for the address: the request is a few facts about the add-on (the engine adds where its files are). */
    private fun requestFor(url: String): String {
        val addon = JSONObject()
            .put("name", "EVLC demo add-on")
            .put("version", "1.0.0")
            .put("entry", "default.py")
            .put("settings", JSONObject())
            .put("strings", JSONObject())
            .put("info", JSONObject().put("author", "EVLC"))
        return JSONObject()
            .put("url", url)
            .put("handle", 1)
            .put("addon", DEMO_ID)
            .put("addons", JSONObject().put(DEMO_ID, addon))
            .toString()
    }

    private fun open(url: String, push: Boolean) {
        if (busy) {
            addLog("(still busy: wait for it)")
            return
        }
        busy = true
        busySince = SystemClock.elapsedRealtime()
        progress = ""
        val previous = currentUrl
        addLog("")
        addLog("== run $url")
        tick()
        val extras = Bundle()
        extras.putString(EngineClient.KEY_REQUEST, requestFor(url))
        client.request(EngineClient.WHAT_RUN, CALL_LIMIT_MS, extras) { answer -> onAnswer(url, previous, push, answer) }
    }

    private fun onAnswer(url: String, previous: String, push: Boolean, answer: String) {
        busy = false
        status.text = "Ready."
        val ms = SystemClock.elapsedRealtime() - busySince
        if (answer.startsWith("FAILED") || answer.startsWith("ENGINE STOPPED") || answer.startsWith("REFUSED")) {
            addLog(answer)
            addLog("(after $ms ms)")
            showText("The engine did not answer", answer)
            return
        }
        val run = AddonIr.parseRun(answer.toByteArray(Charsets.UTF_8))
        for (l in run.log) addLog("add-on log " + l.level + ": " + l.text)
        when (val r = run.result) {
            is IrResult.Rejected -> {
                addLog("REFUSED by the checker of the app: " + r.reason)
                showText("The answer was refused", r.reason)
            }
            is IrResult.Ok -> {
                for (n in r.notes) addLog("checker note: $n")
                when (val m = r.message) {
                    is IrListing -> showListing(url, previous, push, m)
                    is IrResolve -> showResolve(m)
                    // EVLC: the message is the body of the dialog (as the title it was cut short: "...drawn by th..."), the detail follows it
                    is IrError -> showText("The add-on reported a problem", m.message + (if (m.detail.isNotEmpty()) "\n\n" + m.detail else ""))
                    is IrDialog -> showText("A dialog came as the result", m.text)
                }
            }
        }
        addLog("(answer after $ms ms, including the start of the engine)")
    }

    private fun showListing(url: String, previous: String, push: Boolean, l: IrListing) {
        if (push && previous.isNotEmpty()) history.add(previous)
        currentUrl = url
        current = l
        val sb = StringBuilder(url).append("\n").append(l.items.size).append(" items, content: ").append(l.content)
        if (l.sortMethods.isNotEmpty()) sb.append(", sort: ").append(l.sortMethods.joinToString())
        if (!l.succeeded) sb.append("\nthe add-on said it did not succeed")
        titleView.text = sb.toString()
        val rows = ArrayList<String>()
        for (i in l.items) rows.add(row(i))
        list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, rows)
    }

    private fun row(i: IrItem): String {
        val sb = StringBuilder(if (i.isFolder) "[folder] " else if (i.isPlayable) "[play] " else "[info] ")
        sb.append(i.label)
        if (i.label2.isNotEmpty()) sb.append("  -  ").append(i.label2)
        val bits = ArrayList<String>()
        i.info.year?.let { bits.add(it.toString()) }
        i.info.durationSeconds?.let { bits.add((it / 60).toString() + " min") }
        i.info.rating?.let { bits.add("rating $it") }
        if (i.art.isNotEmpty()) bits.add(i.art.size.toString() + " pictures")
        if (bits.isNotEmpty()) sb.append("\n").append(bits.joinToString(", "))
        return sb.toString()
    }

    private fun onItem(position: Int) {
        val item = current?.items?.getOrNull(position) ?: return
        if (item.isFolder) {
            open(item.path, true)
        } else if (item.isPlayable) {
            open(item.path, false)
        } else {
            Toast.makeText(this, item.label + (if (item.label2.isNotEmpty()) ": " + item.label2 else ""), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showResolve(m: IrResolve) {
        val sb = StringBuilder()
        if (!m.succeeded) {
            sb.append("The add-on found nothing to play.\n").append(m.message)
        } else {
            sb.append("EVLC would play this address (nothing is played in this test):\n").append(m.url)
            if (m.headers.isNotEmpty()) sb.append("\n\nrequest headers: ").append(m.headers.entries.joinToString { it.key + "=" + it.value })
            if (m.subtitles.isNotEmpty()) sb.append("\n\nsubtitles: ").append(m.subtitles.joinToString())
            if (m.flags.contains(IrFlag.LAN_PLAYBACK)) sb.append("\n\nThis address is on a local network: the app would ask you first.")
        }
        showText(m.title ?: "A stream", sb.toString())
    }

    private fun showText(heading: String, text: String) {
        if (isFinishing) return
        val dialog = AlertDialog.Builder(this).setTitle(heading).setMessage(text).setPositiveButton("OK", null).show()
        // EVLC: the text can be selected, to copy it into a message
        dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }

    // ---- the questions of the add-on
    private fun onHostCall(runId: Int, callId: Int, op: String, args: String) {
        val answered = BooleanArray(1)
        val answer = { json: String ->
            if (!answered[0]) {
                answered[0] = true
                client.answerHostCall(runId, callId, json)
            }
        }
        if (!busy || isFinishing) {
            answer("null")
            return
        }
        when (val r = AddonIr.parseHostCall(op, args.toByteArray(Charsets.UTF_8))) {
            is IrHostResult.Rejected -> {
                addLog("question refused ($op): " + r.reason)
                answer("null")
            }
            is IrHostResult.Ok -> {
                for (n in r.notes) addLog("checker note: $n")
                val call = r.call
                if (call.addon != DEMO_ID) {
                    addLog("question refused: it is from " + call.addon + ", but " + DEMO_ID + " was asked to run")
                    answer("null")
                    return
                }
                when (call) {
                    is IrHostDialog -> askPerson(call.dialog, answer)
                    is IrHostProgress -> {
                        progress = if (call.action == "close") "" else call.heading + " " + call.percent + "% " + call.text
                        addLog("progress: " + call.action + " " + call.percent + "% " + call.text)
                        answer("{\"canceled\":false}")
                    }
                    is IrHostSetting -> {
                        addLog("the add-on keeps the setting " + call.key + " = " + call.value)
                        answer("null")
                    }
                    is IrHostOpenSettings -> {
                        addLog("the add-on wants its settings screen")
                        answer("null")
                    }
                    is IrHostBuiltin -> {
                        addLog("the add-on asks for the built-in command " + call.name + "(" + call.arg + ")")
                        answer("null")
                    }
                }
            }
        }
    }

    /** One real dialog for one question; the answer goes back exactly once. */
    private fun askPerson(d: IrDialog, answer: (String) -> Unit) {
        val cancelled = "{\"result\":null}"
        if (d.type == "notification") {
            Toast.makeText(this, d.heading + ": " + d.text, Toast.LENGTH_LONG).show()
            answer("{\"result\":true}")
            return
        }
        val builder = AlertDialog.Builder(this)
        builder.setTitle(if (d.text.isEmpty() || d.options.isNotEmpty()) d.heading.ifEmpty { "The add-on asks" } else d.heading)
        builder.setOnCancelListener { answer(cancelled) }
        when (d.type) {
            "ok" -> {
                builder.setMessage(d.text)
                builder.setPositiveButton("OK") { _, _ -> answer("{\"result\":true}") }
            }
            "yesno" -> {
                builder.setMessage(d.text)
                builder.setPositiveButton(d.options.getOrNull(1) ?: "Yes") { _, _ -> answer("{\"result\":true}") }
                builder.setNegativeButton(d.options.getOrNull(0) ?: "No") { _, _ -> answer("{\"result\":false}") }
            }
            "select" -> {
                if (d.text.isNotEmpty()) builder.setTitle(d.heading + "\n" + d.text)
                builder.setItems(d.options.toTypedArray()) { _, which -> answer("{\"result\":$which}") }
            }
            "multiselect" -> {
                val checked = BooleanArray(d.options.size)
                builder.setMultiChoiceItems(d.options.toTypedArray(), checked) { _, which, isChecked -> checked[which] = isChecked }
                builder.setPositiveButton("OK") { _, _ ->
                    val picked = checked.indices.filter { checked[it] }
                    answer("{\"result\":[" + picked.joinToString(",") + "]}")
                }
                builder.setNegativeButton("Cancel") { _, _ -> answer(cancelled) }
            }
            "input" -> {
                val input = EditText(this)
                input.setText(d.defaultValue)
                input.inputType = when {
                    d.hidden || d.inputType == "password" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    d.inputType == "numeric" -> InputType.TYPE_CLASS_NUMBER
                    else -> InputType.TYPE_CLASS_TEXT
                }
                if (d.text.isNotEmpty()) builder.setMessage(d.text)
                builder.setView(input)
                builder.setPositiveButton("OK") { _, _ -> answer("{\"result\":" + JSONObject.quote(input.text.toString()) + "}") }
                builder.setNegativeButton("Cancel") { _, _ -> answer(cancelled) }
            }
            else -> {
                answer(cancelled)
                return
            }
        }
        builder.show()
    }

    private fun tick() {
        if (!busy) return
        status.text = "Working... " + (SystemClock.elapsedRealtime() - busySince) / 1000 + " s" + (if (progress.isNotEmpty()) "   " + progress else "")
        ui.postDelayed({ tick() }, 500)
    }

    private fun addLog(line: String) {
        logText.append(line).append('\n')
        if (logText.length > MAX_LOG_CHARS) logText.delete(0, logText.length - MAX_LOG_CHARS)
        logView.text = logText.toString()
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }
}
