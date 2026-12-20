package io.github.bl00mingr0se.evlc.engine

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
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

/**
 * EVLC: add-on engine (branch py-spike). The Python part of the add-on engine, in an app of its own: its own user id (it cannot read
 * the files of EVLC), no permission at all (no network of its own: see EngineBridge), and a watchdog that ends the whole process when
 * a call takes too long or holds too much memory (see EngineWatchdog). EVLC talks to it with messages (a Messenger).
 */
class EngineService : Service() {
    private val bornAt = SystemClock.elapsedRealtime()
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
        handle(msg)
        true
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun handle(msg: Message) {
        val reply = msg.replyTo
        val id = msg.arg1
        // EVLC: a second lock after the bind permission: only an app signed with the same key as the engine is answered
        val caller = msg.sendingUid
        if (caller != Process.myUid() && packageManager.checkSignatures(Process.myUid(), caller) != PackageManager.SIGNATURE_MATCH) {
            EngineReplies.send(reply, id, "REFUSED: the caller (uid $caller) is not signed with the key of the engine", false)
            return
        }
        when (msg.what) {
            EngineProtocol.WHAT_HELLO -> EngineReplies.send(reply, id, hello(caller), false)
            EngineProtocol.WHAT_BROKER -> EngineBridge.broker = msg.data?.getBinder(EngineProtocol.KEY_BROKER)
            EngineProtocol.WHAT_SELFTEST, EngineProtocol.WHAT_NET, EngineProtocol.WHAT_HANG, EngineProtocol.WHAT_MEMORY -> runPython(msg)
            else -> EngineReplies.send(reply, id, "unknown request " + msg.what, false)
        }
    }

    @Suppress("DEPRECATION")
    private fun hello(caller: Int): String {
        val sb = StringBuilder()
        sb.append("EVLC ADD-ON ENGINE\n")
        sb.append("package ").append(packageName).append("\n")
        val info = try {
            packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
        } catch (e: Exception) {
            null
        }
        sb.append("version ").append(info?.versionName).append(" (code ").append(info?.versionCode).append(")\n")
        sb.append("uid ").append(Process.myUid()).append(", pid ").append(Process.myPid()).append(", called by uid ").append(caller).append("\n")
        sb.append("process ").append(try { readProcText("/proc/self/cmdline").trim('\u0000', ' ') } catch (e: Exception) { "?" }).append("\n")
        sb.append("service created ").append(bornAt - Process.getStartElapsedRealtime()).append(" ms after the process started\n")
        val asked = info?.requestedPermissions
        sb.append("permissions asked for: ").append(if (asked == null || asked.isEmpty()) "none" else asked.joinToString(", ")).append("\n")
        val internet = checkSelfPermission(android.Manifest.permission.INTERNET) == PackageManager.PERMISSION_GRANTED
        sb.append("INTERNET: ").append(if (internet) "GRANTED (not expected)" else "not granted").append("\n")
        sb.append("SELinux context ").append(try { readProcText("/proc/self/attr/current").trim('\u0000', ' ', '\n') } catch (e: Exception) { "?" }).append("\n")
        sb.append("PSS ").append(Debug.getPss()).append(" kB, broker from EVLC: ").append(if (EngineBridge.broker != null) "yes" else "not yet")
        return sb.toString()
    }

    private fun runPython(msg: Message) {
        val reply = msg.replyTo
        val id = msg.arg1
        val what = msg.what
        val callLimitMs = if (msg.arg2 > 0) msg.arg2.toLong() else 30_000L
        val mainPackages = msg.data?.getString(EngineProtocol.KEY_MAIN_PACKAGES) ?: ""
        // the start of Python gets 30 s; the call itself gets its own limit once Python runs (EngineWatchdog.startCall)
        EngineWatchdog.arm(reply, id, 30_000L)
        EngineWorker.handler.post {
            val t0 = SystemClock.elapsedRealtime()
            val text = try {
                val cold = !Python.isStarted()
                if (cold) Python.start(AndroidPlatform(applicationContext))
                val startMs = SystemClock.elapsedRealtime() - t0
                val budgetKb = if (what == EngineProtocol.WHAT_MEMORY) 256L * 1024L else 0L
                EngineWatchdog.startCall(reply, id, callLimitMs, budgetKb)
                val module = Python.getInstance().getModule("evlc_engine_spike")
                val py = when (what) {
                    EngineProtocol.WHAT_NET -> module.callAttr("net_test")
                    EngineProtocol.WHAT_HANG -> module.callAttr("hang")
                    EngineProtocol.WHAT_MEMORY -> module.callAttr("memory")
                    else -> module.callAttr("selftest", mainPackages)
                }
                val result = py.toString()
                val totalMs = SystemClock.elapsedRealtime() - t0
                result + "\nengine process " + Process.myPid() + (if (cold) " (Python cold start)" else " (Python already running)") +
                    "\nPython start " + startMs + " ms, start+run " + totalMs + " ms\nPSS " + Debug.getPss() + " kB"
            } catch (e: Throwable) {
                "FAILED: " + e
            }
            EngineWatchdog.disarm(id)
            EngineReplies.send(reply, id, text, false)
        }
    }
}
