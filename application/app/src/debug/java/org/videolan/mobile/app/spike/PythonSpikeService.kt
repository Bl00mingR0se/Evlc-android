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
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.util.LinkedHashMap
import java.util.concurrent.Executors

class PythonSpikeService : Service() {
    private val worker = Executors.newSingleThreadExecutor()

    private val handler = Handler(Looper.getMainLooper()) { msg ->
        val replyTo = msg.replyTo ?: return@Handler true
        val data = msg.data ?: Bundle.EMPTY
        val mode = data.getString("mode", "selftest")

        worker.execute {
            val started = SystemClock.elapsedRealtime()
            val text = try {
                val cold = !Python.isStarted()
                if (cold) Python.start(AndroidPlatform(this@PythonSpikeService))
                val startedMs = SystemClock.elapsedRealtime() - started

                val py = Python.getInstance()
                val payload = if (mode == "probe") {
                    val addonId = data.getString("addonId").orEmpty()
                    val addonDir = data.getString("addonDir").orEmpty()
                    val dataDir = data.getString("dataDir").orEmpty()
                    val settingsJson = data.getString("settingsJson")
                    val addonsRoot = data.getString("addonsRoot")
                    val handle = data.getInt("handle", -1)
                    val query = data.getString("query").orEmpty()

                    val kwargs = LinkedHashMap<String, Any?>().apply {
                        put("settings_json", settingsJson)
                        put("handle", handle)
                        put("query", query)
                        put("addons_root", addonsRoot)
                    }
                    py.getModule("kodi_probe")
                        .callAttr("probe_addon_bundle", addonId, addonDir, dataDir, PyObject.fromJava(kwargs))
                        .toString()
                } else {
                    py.getModule("evlc_spike").callAttr("selftest").toString()
                }

                val totalMs = SystemClock.elapsedRealtime() - started
                payload +
                    "\nservice process " + Process.myPid() +
                    (if (cold) " (cold start)" else " (warm)") +
                    "\nstart " + startedMs + " ms, start+run " + totalMs + " ms" +
                    "\nPSS " + Debug.getPss() + " kB"
            } catch (e: Throwable) {
                "FAILED: " + (e.stackTraceToString().take(2000))
            }

            try {
                replyTo.send(Message.obtain().apply {
                    this.data = Bundle().apply { putString("text", text) }
                })
            } catch (_: Throwable) {
                // Caller detached before reply
            }
        }
        true
    }

    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val WHAT_RUN = 1
        const val WHAT_NET = 2
    }
}
