package org.videolan.mobile.app.spike

import android.app.Activity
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
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** EVLC: Python engine test (branch py-spike). A button that asks the service in the other process to start Python and run a script. */
class PythonSpikeActivity : Activity() {
    private lateinit var output: TextView
    private var service: Messenger? = null
    private var asked = 0L
    private val reply = Messenger(Handler(Looper.getMainLooper()) { msg ->
        val took = SystemClock.elapsedRealtime() - asked
        output.text = (msg.data.getString("text") ?: "(no answer)") + "\n\napp process " + Process.myPid() +
            "\nanswer after " + took + " ms (from the tap, including binding the service)"
        true
    })
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = Messenger(binder)
            ask()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            output.text = output.text.toString() + "\n\nThe Python process ended."
        }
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
        val run = Button(this)
        run.text = "Run the Python test"
        run.setOnClickListener {
            asked = SystemClock.elapsedRealtime()
            output.text = "Working..."
            if (service == null) bindService(Intent(this, PythonSpikeService::class.java), connection, Context.BIND_AUTO_CREATE) else ask()
        }
        page.addView(run)
        output = TextView(this)
        output.textSize = 13f
        output.setTextIsSelectable(true)
        output.text = "Tap the button. The first run starts Python in its own process; tap again for a warm run."
        val scroll = ScrollView(this)
        scroll.addView(output, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        page.addView(scroll)
        setContentView(page)
    }

    private fun ask() {
        val m = Message.obtain()
        m.replyTo = reply
        service?.send(m)
    }

    override fun onDestroy() {
        if (service != null) unbindService(connection)
        super.onDestroy()
    }
}
