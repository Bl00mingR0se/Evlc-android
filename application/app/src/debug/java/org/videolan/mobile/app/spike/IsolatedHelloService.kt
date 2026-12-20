package org.videolan.mobile.app.spike

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock

/**
 * EVLC: Python engine test (branch py-spike). The smallest possible isolated service: it only says hello. If this answers and
 * the probe does not, the probe's steps are the problem; if this does not answer either, an isolated process cannot be started here.
 */
class IsolatedHelloService : Service() {
    private val born = SystemClock.elapsedRealtime()
    private val handler = Handler(Looper.getMainLooper()) { msg ->
        val text = "hello from an isolated process\nisolated=" + Process.isIsolated() + " uid=" + Process.myUid() + " pid=" + Process.myPid() +
            "\nservice created " + (born - Process.getStartElapsedRealtime()) + " ms after the process started"
        msg.replyTo?.send(Message.obtain().apply { data = Bundle().apply { putString("text", text) } })
        true
    }
    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder
}
