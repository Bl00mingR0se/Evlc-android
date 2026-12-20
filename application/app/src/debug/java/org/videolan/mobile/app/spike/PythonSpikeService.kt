package org.videolan.mobile.app.spike

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform

/** EVLC: Python engine test (branch py-spike). Runs in its own process (":python"), answers one message with a text. */
class PythonSpikeService : Service() {
    companion object {
        const val WHAT_RUN = 1
        const val WHAT_NET = 2
    }

    private val born = SystemClock.elapsedRealtime()
    private val handler = Handler(Looper.getMainLooper()) { msg ->
        val started = SystemClock.elapsedRealtime()
        val text = try {
            val cold = !Python.isStarted()
            if (cold) Python.start(AndroidPlatform(this))
            val startedMs = SystemClock.elapsedRealtime() - started
            val function = if (msg.what == WHAT_NET) "net_test" else "selftest"
            if (msg.what == WHAT_NET) WorkerBridge.broker = msg.data.getBinder("broker")
            val result = Python.getInstance().getModule("evlc_spike").callAttr(function).toString()
            val totalMs = SystemClock.elapsedRealtime() - started
            result + "\nservice process " + Process.myPid() + (if (cold) " (cold start)" else " (warm)") +
                "\nservice created " + (born - Process.getStartElapsedRealtime()) + " ms after the process started" +
                "\nstart " + startedMs + " ms, start+run " + totalMs + " ms\nPSS " + Debug.getPss() + " kB"
        } catch (e: Throwable) {
            "FAILED: " + e
        }
        msg.replyTo?.send(Message.obtain().apply { data = Bundle().apply { putString("text", text) } })
        true
    }
    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder
}
