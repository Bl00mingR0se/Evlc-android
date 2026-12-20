package org.videolan.mobile.app.spike

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * EVLC: Python engine test (branch py-spike). Buttons that ask a worker process to run a test and show the answer, with a live
 * status line while waiting (did the service bind, did it connect, which processes exist) so a hang can be told from a slow start:
 *  1. the Python self test in a normal second process (:python),
 *  2. the brokered network test (the same process, connections made by this process under a policy),
 *  3. the isolation probe (an ISOLATED process: what can it do?),
 *  4. the hang test (the isolated process loops forever, this side takes it down),
 *  5. the smallest isolated service (only says hello),
 *  6. the system's record of why this app's processes ended.
 */
class PythonSpikeActivity : Activity() {
    private lateinit var output: TextView
    private val broker = SpikeBroker()
    private val ui = Handler(Looper.getMainLooper())
    private var asked = 0L
    private var title = ""
    private var partial = ""
    private var waiting: Link? = null
    private var afterAnswer: (() -> Unit)? = null

    private val reply = Messenger(Handler(Looper.getMainLooper()) { msg ->
        val text = msg.data.getString("text") ?: "(no text)"
        if (msg.what == 1) {
            partial = text
            renderWaiting()
        } else {
            done(text)
        }
        true
    })

    private val ticker = object : Runnable {
        override fun run() {
            val w = waiting ?: return
            if (SystemClock.elapsedRealtime() - asked >= 45_000) {
                done("NO ANSWER after 45 s\n" + partial + "\n[" + w.status() + "]")
                return
            }
            renderWaiting()
            ui.postDelayed(this, 1000)
        }
    }

    private fun renderWaiting() {
        val w = waiting ?: return
        val secs = (SystemClock.elapsedRealtime() - asked) / 1000
        output.text = title + "\n" + partial + "\n[waiting " + secs + " s: " + w.status() + "]"
    }

    private fun done(text: String) {
        ui.removeCallbacks(ticker)
        val took = SystemClock.elapsedRealtime() - asked
        waiting = null
        output.text = title + "\n" + text + "\n\napp process " + Process.myPid() + "\nanswer after " + took + " ms (from the tap, including binding the service)"
        afterAnswer?.invoke()
        afterAnswer = null
    }

    private fun request(link: Link, what: Int, withBroker: Boolean, heading: String, extras: Bundle? = null, then: (() -> Unit)? = null) {
        asked = SystemClock.elapsedRealtime()
        title = heading
        partial = ""
        afterAnswer = then
        waiting = link
        output.text = heading + "\nWorking..."
        link.ask(what, withBroker, extras)
        ui.removeCallbacks(ticker)
        ui.postDelayed(ticker, 1000)
    }

    private inner class Link(private val cls: Class<out Service>) : ServiceConnection {
        var messenger: Messenger? = null
        private var pendingWhat = 0
        private var pendingExtras: Bundle? = null
        private var pendingBroker = false
        private var bindResult = "not called"
        private val events = ArrayList<String>()
        private var boundAt = 0L

        fun ask(what: Int, withBroker: Boolean, extras: Bundle? = null) {
            val m = messenger
            if (m != null) {
                send(m, what, withBroker, extras)
                return
            }
            pendingWhat = what
            pendingBroker = withBroker
            pendingExtras = extras
            events.clear()
            boundAt = SystemClock.elapsedRealtime()
            bindResult = try {
                bindService(Intent(this@PythonSpikeActivity, cls), this, Context.BIND_AUTO_CREATE).toString()
            } catch (e: Exception) {
                "exception $e"
            }
        }

        fun status(): String {
            val state = if (messenger != null) "connected" else "not connected"
            return cls.simpleName + ": bind=" + bindResult + ", " + state + (if (events.isNotEmpty()) ", " + events.joinToString() else "") + ", " + processes()
        }

        private fun event(s: String) {
            events.add(s + "@" + (SystemClock.elapsedRealtime() - boundAt) + "ms")
        }

        private fun send(m: Messenger, what: Int, withBroker: Boolean, extras: Bundle? = null) {
            val msg = Message.obtain(null, what)
            msg.replyTo = reply
            val bundle = Bundle().apply {
                if (withBroker) putBinder("broker", broker)
                if (extras != null) putAll(extras)
            }
            if (!bundle.isEmpty) msg.data = bundle
            try {
                m.send(msg)
            } catch (e: RemoteException) {
                done("The worker process is gone: $e")
            }
        }

        fun unbind() {
            if (messenger != null) {
                messenger = null
                try { unbindService(this) } catch (e: IllegalArgumentException) { }
            }
        }

        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            event("connected")
            val m = Messenger(binder)
            messenger = m
            send(m, pendingWhat, pendingBroker, pendingExtras)
            pendingExtras = null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            event("disconnected")
            messenger = null
            if (waiting === this) partial += "\n(the process of " + cls.simpleName + " ended)"
        }

        override fun onBindingDied(name: ComponentName?) {
            event("binding died")
        }

        override fun onNullBinding(name: ComponentName?) {
            event("null binding")
        }
    }

    private val python = Link(PythonSpikeService::class.java)
    private val isolated = Link(IsolatedProbeService::class.java)
    private val hello = Link(IsolatedHelloService::class.java)

    private fun processes(): String {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return "processes: " + (am.runningAppProcesses?.joinToString(", ") { it.processName.substringAfter(':', "main") + "(" + it.pid + ")" } ?: "none")
    }

    private fun exitInfo(): String {
        if (Build.VERSION.SDK_INT < 30) return "needs Android 11"
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val list = am.getHistoricalProcessExitReasons(null, 0, 12)
        if (list.isEmpty()) return "the system has no records"
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        return list.joinToString("\n") { i ->
            fmt.format(Date(i.timestamp)) + " " + i.processName.substringAfter(':', "main") + " pid " + i.pid + " uid " + i.realUid + " " +
                reasonName(i.reason) + " status " + i.status + " pss " + i.pss + " kB " + (i.description ?: "")
        }
    }

    private fun reasonName(r: Int): String = when (r) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> "reason $r"
    }

    private fun ensureSettingsJson(addonDir: java.io.File, dataDir: java.io.File): java.io.File {
        val outFile = java.io.File(dataDir, "settings.json")
        if (outFile.isFile) return outFile

        dataDir.mkdirs()
        val settingsXml = java.io.File(addonDir, "resources/settings.xml")
        val entries = linkedMapOf<String, String>()

        if (settingsXml.isFile) {
            val parser = android.util.Xml.newPullParser()
            settingsXml.inputStream().use { input ->
                parser.setInput(input, "UTF-8")
                var event = parser.eventType
                while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (event == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "setting") {
                        val id = parser.getAttributeValue(null, "id")
                        if (!id.isNullOrBlank()) {
                            val defVal = parser.getAttributeValue(null, "default")
                                ?: parser.getAttributeValue(null, "value")
                                ?: ""
                            entries[id] = defVal
                        }
                    }
                    event = parser.next()
                }
            }
        }

        val json = org.json.JSONObject(entries as Map<*, *>).toString(2)
        outFile.writeText(json, Charsets.UTF_8)
        return outFile
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // EVLC: the window is drawn edge to edge (Android 15+): leave room for the status bar and the navigation bar
        actionBar?.hide()
        val page = LinearLayout(this)
        page.orientation = LinearLayout.VERTICAL
        page.setPadding(32, 48, 32, 32)
        @Suppress("DEPRECATION")
        page.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(32 + insets.systemWindowInsetLeft, 48 + insets.systemWindowInsetTop,
                32 + insets.systemWindowInsetRight, 32 + insets.systemWindowInsetBottom)
            insets
        }
        fun button(text: String, action: () -> Unit) {
            val b = Button(this)
            b.text = text
            b.setOnClickListener { action() }
            page.addView(b)
        }
        button("1. Run the Python test") {
            request(python, PythonSpikeService.WHAT_RUN, false, "PYTHON TEST (normal second process)")
        }
        button("2. Brokered network test") {
            request(python, PythonSpikeService.WHAT_NET, true, "BROKERED NETWORK TEST (needs internet)")
        }
        button("3. Isolation probe") {
            request(isolated, IsolatedProbeService.WHAT_PROBE, false, "ISOLATION PROBE") {
                output.text = output.text.toString() + "\n\n" + processes()
            }
        }
        button("4. Hang test (takes 12 seconds)") {
            request(isolated, IsolatedProbeService.WHAT_HANG, false, "HANG TEST") {
                ui.postDelayed({
                    isolated.unbind()
                    output.text = output.text.toString() + "\n\nunbound after 3 s of hanging"
                    ui.postDelayed({
                        output.text = output.text.toString() + "\n\n" + processes() + "\n\nSYSTEM RECORD:\n" + exitInfo()
                    }, 8000)
                }, 3000)
            }
        }
        button("5. Smallest isolated service (hello)") {
            request(hello, 20, false, "ISOLATED HELLO")
        }
        button("6. Why did the processes end?") {
            title = "SYSTEM RECORD OF ENDED PROCESSES"
            output.text = title + "\n" + exitInfo() + "\n\n" + processes()
        }
        button("7. Probe Kodi add-on") {
            val kodiRoot = java.io.File(filesDir, "kodi")
            val addonsRoot = java.io.File(kodiRoot, "addons")
            val firstAddon = addonsRoot.listFiles { f -> f.isDirectory }
                ?.sortedBy { it.name }
                ?.firstOrNull()
            if (firstAddon == null) {
                title = "KODI ADD-ON PROBE"
                output.text = "No add-ons found under ${addonsRoot.absolutePath}"
                return@button
            }
            val id = firstAddon.name
            val dataDir = java.io.File(kodiRoot, "data/$id")
            val settingsFile = ensureSettingsJson(firstAddon, dataDir)
            val extras = Bundle().apply {
                putString("mode", "probe")
                putString("addonId", id)
                putString("addonDir", firstAddon.absolutePath)
                putString("dataDir", dataDir.absolutePath)
                putString("settingsJson", settingsFile.absolutePath)
                putString("addonsRoot", addonsRoot.absolutePath)
                putInt("handle", -1)
                putString("query", "")
            }
            request(python, PythonSpikeService.WHAT_RUN, false, "KODI ADD-ON PROBE ($id)", extras = extras)
        }
        output = TextView(this)
        output.textSize = 13f
        output.setTextIsSelectable(true)
        output.text = "Tap a button. 1: Python in its own process. 2: network through the main process only. " +
            "3: what an isolated process can do. 4: can a hung isolated process be taken down. " +
            "5: the smallest isolated service. 6: the system's record of why processes ended."
        val scroll = ScrollView(this)
        scroll.addView(output, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        page.addView(scroll)
        setContentView(page)
    }

    override fun onDestroy() {
        ui.removeCallbacks(ticker)
        python.unbind()
        isolated.unbind()
        hello.unbind()
        super.onDestroy()
    }
}
