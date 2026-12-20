package org.videolan.mobile.app.spike

import android.app.Activity
import android.app.ActivityManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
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

/**
 * EVLC: Python engine test (branch py-spike). Buttons that ask a worker process to run a test and show the answer:
 *  1. the Python self test in a normal second process (:python),
 *  2. the brokered network test (the same process, connections made by this process under a policy),
 *  3. the isolation probe (an ISOLATED process: what can it do?),
 *  4. the hang test (the isolated process loops forever, this side takes it down).
 */
class PythonSpikeActivity : Activity() {
    private lateinit var output: TextView
    private val broker = SpikeBroker()
    private var asked = 0L
    private var title = ""
    private var afterAnswer: (() -> Unit)? = null
    private val reply = Messenger(Handler(Looper.getMainLooper()) { msg ->
        val took = SystemClock.elapsedRealtime() - asked
        show(title + "\n" + (msg.data.getString("text") ?: "(no answer)") + "\n\napp process " + Process.myPid() +
            "\nanswer after " + took + " ms (from the tap, including binding the service)")
        afterAnswer?.invoke()
        afterAnswer = null
        true
    })

    private inner class Link(private val cls: Class<out Service>) : ServiceConnection {
        var messenger: Messenger? = null
        private var pendingWhat = 0
        private var pendingBroker = false

        fun ask(what: Int, withBroker: Boolean) {
            val m = messenger
            if (m == null) {
                pendingWhat = what
                pendingBroker = withBroker
                bindService(Intent(this@PythonSpikeActivity, cls), this, Context.BIND_AUTO_CREATE)
            } else {
                send(m, what, withBroker)
            }
        }

        private fun send(m: Messenger, what: Int, withBroker: Boolean) {
            val msg = Message.obtain(null, what)
            msg.replyTo = reply
            if (withBroker) msg.data = Bundle().apply { putBinder("broker", broker) }
            try {
                m.send(msg)
            } catch (e: RemoteException) {
                show("The worker process is gone: $e")
            }
        }

        fun unbind() {
            if (messenger != null) {
                messenger = null
                try { unbindService(this) } catch (e: IllegalArgumentException) { }
            }
        }

        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val m = Messenger(binder)
            messenger = m
            send(m, pendingWhat, pendingBroker)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            messenger = null
            show(output.text.toString() + "\n\nThe process of " + cls.simpleName + " ended.")
        }
    }

    private val python = Link(PythonSpikeService::class.java)
    private val isolated = Link(IsolatedProbeService::class.java)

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
            b.setOnClickListener {
                asked = SystemClock.elapsedRealtime()
                output.text = "Working..."
                action()
            }
            page.addView(b)
        }
        button("1. Run the Python test") {
            title = "PYTHON TEST (normal second process)"
            python.ask(PythonSpikeService.WHAT_RUN, false)
        }
        button("2. Brokered network test") {
            title = "BROKERED NETWORK TEST (needs internet)"
            python.ask(PythonSpikeService.WHAT_NET, true)
        }
        button("3. Isolation probe") {
            title = "ISOLATION PROBE"
            afterAnswer = { appendProcesses() }
            isolated.ask(IsolatedProbeService.WHAT_PROBE, false)
        }
        button("4. Hang test (takes 8 seconds)") {
            title = "HANG TEST"
            afterAnswer = {
                Handler(Looper.getMainLooper()).postDelayed({
                    isolated.unbind()
                    output.text = output.text.toString() + "\n\nunbound after 3 s of hanging"
                    Handler(Looper.getMainLooper()).postDelayed({ appendProcesses() }, 5000)
                }, 3000)
            }
            isolated.ask(IsolatedProbeService.WHAT_HANG, false)
        }
        output = TextView(this)
        output.textSize = 13f
        output.setTextIsSelectable(true)
        output.text = "Tap a button. Button 1: Python in its own process. 2: network through the main process only. " +
            "3: what an isolated process can do. 4: can a hung isolated process be taken down."
        val scroll = ScrollView(this)
        scroll.addView(output, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        page.addView(scroll)
        setContentView(page)
    }

    private fun show(text: String) {
        output.text = text
    }

    private fun appendProcesses() {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val names = am.runningAppProcesses?.joinToString(", ") { it.processName.substringAfter(':', "main") + "(" + it.pid + ")" } ?: "none"
        output.text = output.text.toString() + "\n\nprocesses of this app right now: " + names
    }

    override fun onDestroy() {
        python.unbind()
        isolated.unbind()
        super.onDestroy()
    }
}
