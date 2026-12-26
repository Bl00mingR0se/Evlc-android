package org.videolan.mobile.app.spike

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import org.videolan.vlc.addons.AddonPlayback
import org.videolan.vlc.addons.engine.AddonIr
import org.videolan.vlc.addons.engine.AddonPlaybackPlan
import org.videolan.vlc.addons.engine.IrDialog
import org.videolan.vlc.addons.engine.IrError
import org.videolan.vlc.addons.engine.IrFlag
import org.videolan.vlc.addons.engine.IrHostBuiltin
import org.videolan.vlc.addons.engine.IrHostDialog
import org.videolan.vlc.addons.engine.IrHostOpenSettings
import org.videolan.vlc.addons.engine.IrHostProgress
import org.videolan.vlc.addons.engine.IrHostResult
import org.videolan.vlc.addons.engine.IrHostSetting
import org.videolan.vlc.addons.engine.IrHostWindow
import org.videolan.vlc.addons.engine.IrItem
import org.videolan.vlc.addons.engine.IrListing
import org.videolan.vlc.addons.engine.IrResolve
import org.videolan.vlc.addons.engine.IrResult
import org.videolan.vlc.addons.kodi.KodiAddons
import org.videolan.vlc.addons.kodi.KodiEngineRequest
import org.videolan.vlc.addons.kodi.KodiStrings
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

/**
 * EVLC: add-on engine test (branch py-spike). A small browser for an add-on that runs in the engine app (the demo add-on, or an imported
 * Kodi add-on: see EXTRA_ADDON): EVLC sends the address,
 * the engine runs the add-on (Python) and answers with plain data, EVLC checks it (AddonIr) and shows it. A tap on a folder runs the next
 * address; the add-on's questions (yes/no, choice, text, progress bar) come to this screen as real dialogs. Nothing from the engine is
 * used before AddonIr has checked it, and a question is only answered when it comes from the add-on that was asked to run.
 */
class EngineBrowserActivity : Activity() {
    companion object {
        const val DEMO_ID = "plugin.video.evlc.demo"
        const val CALL_LIMIT_MS = 20000
        const val MAX_LOG_CHARS = 20000

        // EVLC: an imported Kodi add-on: its id (default: the demo add-on), the address to open first (default: its start) and the
        // handle of the first call (-1: a RunPlugin, which is no window of the add-on)
        const val EXTRA_ADDON = "addon"
        const val EXTRA_URL = "url"
        const val EXTRA_HANDLE = "handle"

        // EVLC: a real add-on may go this long without a sign of life (a question, an answer, a new connection: a big download over
        // a slow line shows none) and this long in all
        const val IDLE_LIMIT_MS = 180_000
        const val TOTAL_LIMIT_MS = 15L * 60L * 1000L
    }

    // EVLC: what went to the engine: the add-on and the add-ons it needs, with the stamp and the folder of each
    private sealed class Prepared {
        class Failed(val reason: String) : Prepared()
        class Ready(val request: String, val stamps: Map<String, String>, val dirs: Map<String, File>) : Prepared()
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var client: EngineClient
    private lateinit var windows: EngineWindows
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
    private var addonId = DEMO_ID

    // EVLC: the add-ons that went to the engine for this run: a question is answered only when it comes from one of them
    private var allowedIds: Set<String> = setOf(DEMO_ID)
    private var nextHandle = 1
    private var settingsOf: String? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        addonId = intent.getStringExtra(EXTRA_ADDON) ?: DEMO_ID
        allowedIds = setOf(addonId)
        nextHandle = intent.getIntExtra(EXTRA_HANDLE, 1)
        val startUrl = intent.getStringExtra(EXTRA_URL) ?: "plugin://$addonId/"
        client = EngineClient(this) { line -> addLog(line) }
        client.onHostCall = { runId, callId, op, args -> onHostCall(runId, callId, op, args) }
        windows = EngineWindows(this, ui) { line -> addLog(line) }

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
            open("plugin://$addonId/", false)
        }
        bar.addView(back)
        bar.addView(start)
        // EVLC: a stream plays directly in the player; with this box on it goes through the local proxy (AddonStreamProxy) instead
        val viaProxy = CheckBox(this)
        viaProxy.text = "Proxy"
        viaProxy.isChecked = streamProxyOn()
        viaProxy.setOnCheckedChangeListener { _, on ->
            getSharedPreferences("evlc_engine_browser", Context.MODE_PRIVATE).edit().putBoolean("stream_via_proxy", on).apply()
            addLog(if (on) "streams go through the local proxy from now on"
            else "streams play directly in the player from now on (the proxy is still used when the add-on asks for headers that the player cannot send)")
        }
        bar.addView(viaProxy)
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

        open(startUrl, false)
    }

    override fun onDestroy() {
        windows.closeAll()
        ui.removeCallbacksAndMessages(null)
        client.close()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // EVLC: while a run is going the screen can still be left (a real add-on may take minutes)
        if (busy || history.isEmpty()) super.onBackPressed() else goBack()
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
        client.netStats.reset()
        tick()
        if (addonId == DEMO_ID) sendRun(url, previous, push, requestFor(url), CALL_LIMIT_MS, CALL_LIMIT_MS.toLong()) else prepare(url, previous, push)
    }

    private fun sendRun(url: String, previous: String, push: Boolean, request: String, idleMs: Int, totalMs: Long) {
        val extras = Bundle()
        extras.putString(EngineClient.KEY_REQUEST, request)
        extras.putLong(EngineClient.KEY_TOTAL_MS, totalMs)
        client.request(EngineClient.WHAT_RUN, idleMs, extras) { answer -> onAnswer(url, previous, push, answer) }
    }

    /** A real add-on: its files and settings are read off the main thread; the engine gets the files it does not hold yet; then it runs. */
    private fun prepare(url: String, previous: String, push: Boolean) {
        val app = applicationContext
        val id = addonId
        val callHandle = nextHandle
        nextHandle = 1
        thread(name = "evlc-engine-prepare", isDaemon = true) {
            val outcome = try {
                build(app, id, url, callHandle)
            } catch (e: Exception) {
                Prepared.Failed("The files of the add-on could not be read: $e")
            }
            ui.post { if (!isFinishing) afterPrepare(outcome, url, previous, push) }
        }
    }

    private fun afterPrepare(outcome: Prepared, url: String, previous: String, push: Boolean) {
        when (outcome) {
            is Prepared.Failed -> {
                finishRun()
                addLog(outcome.reason)
                showText("The add-on cannot run", outcome.reason)
            }
            is Prepared.Ready -> {
                allowedIds = outcome.stamps.keys.toSet()
                syncFiles(outcome) { ok, why ->
                    if (!ok) {
                        finishRun()
                        addLog(why)
                        showText("The engine did not get the add-on", why)
                    } else {
                        sendRun(url, previous, push, outcome.request, IDLE_LIMIT_MS, TOTAL_LIMIT_MS)
                    }
                }
            }
        }
    }

    /** The engine keeps a copy of the files of each add-on, with the stamp of the install: only what it does not hold (or holds in another version) is sent. */
    private fun syncFiles(ready: Prepared.Ready, done: (Boolean, String) -> Unit) {
        client.listAddons { have ->
            if (have == null) {
                done(false, "The engine did not say which add-ons it holds. Is the engine app installed, in the same version as this app?")
                return@listAddons
            }
            val todo = ready.stamps.keys.filter { have[it] != ready.stamps[it] }
            if (todo.isNotEmpty()) addLog("the engine needs " + todo.size + " add-on(s): " + todo.joinToString())
            installNext(ready, todo, 0, done)
        }
    }

    private fun installNext(ready: Prepared.Ready, todo: List<String>, index: Int, done: (Boolean, String) -> Unit) {
        if (isFinishing) return
        if (index >= todo.size) {
            progress = ""
            done(true, "")
            return
        }
        val id = todo[index]
        progress = "sending " + (index + 1) + "/" + todo.size + ": " + id
        val t0 = SystemClock.elapsedRealtime()
        client.installAddon(id, ready.stamps.getValue(id), ready.dirs.getValue(id)) { text ->
            addLog("sent $id: $text (" + (SystemClock.elapsedRealtime() - t0) + " ms)")
            if (text == "OK") installNext(ready, todo, index + 1, done) else done(false, "$id: $text")
        }
    }

    private fun finishRun() {
        windows.closeAll()
        busy = false
        progress = ""
        status.text = "Ready."
    }

    /**
     * The request for one run of a real add-on, from the files that EVLC keeps. Reads files: not for the main thread. The add-on and what
     * it needs must be imported and turned on (see KodiEngineRequest.plan); the add-ons it needs go to the engine with it.
     */
    private fun build(app: Context, id: String, url: String, callHandle: Int): Prepared {
        if (!KodiAddons.isOn(app)) return Prepared.Failed("Kodi add-ons are switched off in EVLC (\"Use Kodi add-ons\" in the add-ons screen).")
        val handler = KodiAddons.handler(app)
        val records = handler.list()
        val plan = KodiEngineRequest.plan(records, id)
        if (!plan.ready) return Prepared.Failed("This add-on cannot run yet: " + plan.problems().ifEmpty { "it is not imported" })
        val byId = records.associateBy { it.id }
        val language = KodiStrings.codeOf(Locale.getDefault())
        val parts = ArrayList<KodiEngineRequest.Part>()
        val stamps = LinkedHashMap<String, String>()
        val dirs = LinkedHashMap<String, File>()
        for (partId in plan.ids) {
            val record = byId[partId] ?: return Prepared.Failed("$partId is not imported")
            val addonDir = handler.addonDir(partId) ?: return Prepared.Failed("$partId has no folder")
            val dataDir = handler.dataDirOf(partId) ?: return Prepared.Failed("$partId has no data folder")
            parts.add(KodiEngineRequest.part(addonDir, dataDir, record, language))
            stamps[partId] = KodiEngineRequest.stampOf(record)
            dirs[partId] = addonDir
        }
        val json = KodiEngineRequest.json(url, callHandle, false, id, parts)
            ?: return Prepared.Failed("The request for the engine would be too big for one message.")
        return Prepared.Ready(json, stamps, dirs)
    }

    private fun onAnswer(url: String, previous: String, push: Boolean, answer: String) {
        windows.closeAll()
        handleAnswer(url, previous, push, answer)
        afterRun()
    }

    /** After every run: the places the add-on asked the network for, and its settings screen when it asked for it */
    private fun afterRun() {
        val net = client.netStats.summary()
        if (net.isNotEmpty()) addLog(net)
        val wanted = settingsOf
        settingsOf = null
        if (wanted != null && !isFinishing) {
            startActivity(Intent(this, EngineSettingsActivity::class.java).putExtra(EngineSettingsActivity.EXTRA_ADDON, wanted))
        }
    }

    private fun handleAnswer(url: String, previous: String, push: Boolean, answer: String) {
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

    /** EVLC: a stream that the add-on found plays in EVLC's own player, in landscape (add-on streams are made for a wide screen) */
    private fun showResolve(m: IrResolve) {
        val plan = AddonPlaybackPlan.of(m)
        if (plan == null) {
            showText(m.title ?: "A stream", "The add-on found nothing to play." + (if (m.message.isNotEmpty()) "\n" + m.message else ""))
            return
        }
        val host = try { Uri.parse(plan.url).host } catch (e: Exception) { null } ?: "?"
        if (plan.onLocalNetwork) {
            AlertDialog.Builder(this)
                .setTitle("An address on a local network")
                .setMessage("The add-on wants to play a stream from $host, which is on this phone or on your own network. Play it?")
                .setPositiveButton("Play") { _, _ -> playInEvlc(plan, host, m.headers) }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            playInEvlc(plan, host, m.headers)
        }
    }

    /** EVLC: whether the person switched the local proxy on for the streams (the box in the bar above) */
    private fun streamProxyOn(): Boolean =
        getSharedPreferences("evlc_engine_browser", Context.MODE_PRIVATE).getBoolean("stream_via_proxy", false)

    private fun playInEvlc(plan: AddonPlaybackPlan.Plan, host: String, rawHeaders: Map<String, String>) {
        // EVLC: a stream goes straight to EVLC's own player, which sends the User-Agent and the Referer that the add-on asked for. The local
        // proxy (AddonStreamProxy) is the other way: it is used for a stream whose add-on asks for headers that the player cannot send
        // (Origin, Cookie...), and when the person has switched it on. Nothing here tries again by itself after a stream was refused.
        val needsProxy = plan.ignoredHeaders.isNotEmpty()
        if (!needsProxy && !streamProxyOn()) {
            val sent = if (plan.headers.isEmpty()) "none of the headers of the add-on" else plan.headers.joinToString(", ") { it.first }
            addLog("playing \"" + plan.title + "\" from " + host + " directly in EVLC's player, in landscape; the player sends: " + sent +
                (if (plan.subtitle != null) "; with a subtitle" else ""))
            AddonPlayback.play(this, plan)
            return
        }
        val reason = if (needsProxy) "the add-on asks for headers that the player cannot send: " + plan.ignoredHeaders.distinct().joinToString(", ") else "switched on"
        val localUrl = AddonStreamProxy.start(plan.url, rawHeaders) { line -> ui.post { addLog(line) } }
        val proxiedPlan = AddonPlaybackPlan.Plan(
            url = localUrl,
            headers = emptyList(),
            ignoredHeaders = emptyList(),
            subtitle = plan.subtitle,
            title = plan.title,
            onLocalNetwork = true
        )
        addLog("playing \"" + plan.title + "\" from " + host + " via the local proxy (" + reason + ") in EVLC's player, in landscape" + (if (plan.subtitle != null) ", with a subtitle" else ""))
        AddonPlayback.play(this, proxiedPlan)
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
                if (call.addon !in allowedIds) {
                    addLog("question refused: it is from " + call.addon + ", which did not go to the engine for this run")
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
                        // EVLC: the add-on keeps a setting: it goes into the settings file where the settings screen and the next run find
                        // it. The value is never written to the log (it may be a token).
                        val dir = if (call.addon == DEMO_ID) null else KodiAddons.handler(applicationContext).dataDirOf(call.addon)
                        val saved = dir != null && KodiEngineRequest.saveSetting(dir, call.key, call.value)
                        addLog("the add-on keeps the setting " + call.key + " (" + call.value.length + " characters), " + (if (saved) "saved" else "not saved"))
                        answer("null")
                    }
                    is IrHostOpenSettings -> {
                        addLog("the add-on wants its settings screen: it opens when the run is over")
                        if (call.addon != DEMO_ID) settingsOf = call.addon
                        answer("null")
                    }
                    is IrHostBuiltin -> {
                        addLog("the add-on asks for the built-in command " + call.name + "(" + call.arg + ")")
                        answer("null")
                    }
                    is IrHostWindow -> windows.call(call, answer)    // EVLC: the windows of an add-on are shown here (EngineWindows)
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
        val connections = client.netStats.connections()
        status.text = "Working... " + (SystemClock.elapsedRealtime() - busySince) / 1000 + " s" + (if (connections > 0) ", $connections connections" else "") +
            (if (progress.isNotEmpty()) "   " + progress else "")
        ui.postDelayed({ tick() }, 500)
    }

    private fun addLog(line: String) {
        logText.append(line).append('\n')
        if (logText.length > MAX_LOG_CHARS) logText.delete(0, logText.length - MAX_LOG_CHARS)
        logView.text = logText.toString()
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }
}
