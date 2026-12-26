package org.videolan.mobile.app.spike

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * EVLC: add-on engine test (branch py-spike). Tests of the second app, "EVLC Add-on Engine": is it installed, does Python run in it,
 * what can it NOT reach (the files of EVLC, the network), does the network work through EVLC, and does the engine stop itself when
 * a call hangs or eats memory.
 */
class EngineSpikeActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val log = StringBuilder()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
    private lateinit var status: TextView
    private lateinit var output: TextView
    private lateinit var scroll: ScrollView
    private lateinit var client: EngineClient
    private lateinit var installer: EngineInstaller
    private var busy: String? = null
    private var busySince = 0L

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        client = EngineClient(this) { line -> append(clock.format(Date()) + " " + line) }
        installer = EngineInstaller(this, ui) { line -> append(clock.format(Date()) + " " + line) }    // EVLC: the install button

        val page = LinearLayout(this)
        page.orientation = LinearLayout.VERTICAL
        page.setPadding(32, 48, 32, 32)
        page.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(32 + insets.systemWindowInsetLeft, 48 + insets.systemWindowInsetTop,
                32 + insets.systemWindowInsetRight, 32 + insets.systemWindowInsetBottom)
            insets
        }

        fun button(label: String, action: () -> Unit) {
            val b = Button(this)
            b.text = label
            b.setOnClickListener { action() }
            page.addView(b)
        }

        button("A. Is the engine app installed? Who is it?") {
            runTest("A. HELLO", EngineClient.WHAT_HELLO, 30000, null, null)
        }
        button("B. Python and isolation checks") {
            val extras = Bundle()
            extras.putString(EngineClient.KEY_MAIN_PACKAGES, "io.github.bl00mingr0se.evlc.debug,io.github.bl00mingr0se.evlc")
            runTest("B. PYTHON AND ISOLATION CHECKS", EngineClient.WHAT_SELFTEST, 30000, extras) {
                val own = File(applicationInfo.dataDir).list()
                append("control: EVLC itself (uid " + android.os.Process.myUid() + ") can list its own folder: " + (own?.size ?: -1) + " entries")
            }
        }
        button("C. Network through EVLC (broker)") {
            runTest("C. NETWORK THROUGH EVLC", EngineClient.WHAT_NET, 60000, null, null)
        }
        button("D. Hang test: the engine stops itself after 5 s") {
            runTest("D. HANG TEST (5 s limit)", EngineClient.WHAT_HANG, 5000, null) {
                ui.postDelayed({
                    runTest("D2. HELLO AFTER THE STOP (a new engine process)", EngineClient.WHAT_HELLO, 30000, null, null)
                }, 2500)
            }
        }
        button("E. Memory test: the engine stops itself at +256 MB") {
            runTest("E. MEMORY TEST (256 MB budget)", EngineClient.WHAT_MEMORY, 60000, null, null)
        }
        button("F. Demo add-on browser (a real add-on runs in the engine)") {
            startActivity(Intent(this, EngineBrowserActivity::class.java))
        }
        // EVLC: the add-ons that were imported into EVLC run in the engine (their files go there when they run)
        button("G. Real add-ons (imported Kodi add-ons run in the engine)") {
            startActivity(Intent(this, EngineAddonsActivity::class.java))
        }
        // EVLC: installs or updates the engine app from the latest test release (no more hand-made downloads from the release page)
        button("H. Install or update the engine app (from the latest test release)") {
            installer.start()
        }
        // EVLC: the Python test no longer has an icon of its own (a debug install showed three icons); it opens from here
        button("Python test (older: Python inside EVLC itself)") {
            startActivity(Intent(this, PythonSpikeActivity::class.java))
        }

        status = TextView(this)
        val installed = try {
            packageManager.getPackageInfo(EngineClient.ENGINE_PACKAGE, 0).versionName
        } catch (e: Exception) {
            null
        }
        status.text = if (installed != null) {
            "Engine app installed (version $installed). Tap A first."
        } else {
            "The engine app is NOT installed. Tap H to install it from the latest test release, then tap A."
        }
        page.addView(status)

        output = TextView(this)
        output.textSize = 13f
        output.setTextIsSelectable(true)
        scroll = ScrollView(this)
        scroll.addView(output)
        page.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(page)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        installer.stop()
        client.close()
        super.onDestroy()
    }

    private fun runTest(label: String, what: Int, limitMs: Int, extras: Bundle?, after: (() -> Unit)?) {
        val b = busy
        if (b != null) {
            append("(still busy with $b: wait for it)")
            return
        }
        busy = label
        busySince = SystemClock.elapsedRealtime()
        append("")
        append("== $label ==")
        tick()
        client.request(what, limitMs, extras) { answer ->
            val ms = SystemClock.elapsedRealtime() - busySince
            append(answer)
            append("answer after $ms ms (from the tap, including binding the engine)")
            busy = null
            status.text = "Ready."
            after?.invoke()
        }
    }

    private fun tick() {
        val b = busy ?: return
        status.text = "Working on $b... " + (SystemClock.elapsedRealtime() - busySince) / 1000 + " s"
        ui.postDelayed({ tick() }, 1000)
    }

    private fun append(line: String) {
        log.append(line).append('\n')
        output.text = log.toString()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }
}
