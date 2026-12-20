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
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject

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

    // EVLC: the worker thread (and the watchdog) serve one request at a time: a second one is refused as busy, not mixed up with the first
    private val working = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun enter(msg: Message): Boolean {
        if (working.compareAndSet(false, true)) return true
        EngineReplies.send(msg.replyTo, msg.arg1, "FAILED: the engine is busy with another request", false)
        return false
    }

    // EVLC: the files of the add-ons that EVLC sent (the demo add-on belongs to the engine itself)
    private val installer by lazy { AddonInstaller(AddonFiles.root(applicationContext), setOf(AddonFiles.DEMO_ID)) }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        // EVLC went away: a question of an add-on that waits for an answer gets "nobody" instead of waiting for ever
        EngineHostCalls.cancelAll()
        return false
    }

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
            EngineProtocol.WHAT_RUN -> runAddon(msg)
            EngineProtocol.WHAT_LIST -> onWorker(msg, 30_000L) { JSONObject(installer.stamps()).toString() }
            EngineProtocol.WHAT_INSTALL -> installAddon(msg)
            EngineProtocol.WHAT_REMOVE -> {
                val addonId = msg.data?.getString(EngineProtocol.KEY_ID) ?: ""
                onWorker(msg, 30_000L) { installer.remove(addonId)?.let { "FAILED: $it" } ?: "OK" }
            }
            EngineProtocol.WHAT_HOST_ANSWER -> EngineHostCalls.answer(msg.arg2, msg.data?.getString(EngineProtocol.KEY_TEXT) ?: "null")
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

    /** One call of a plugin add-on: the request comes from EVLC (JSON), the answer goes back as JSON: {"ir": ..., "log": [...]}. */
    private fun runAddon(msg: Message) {
        if (!enter(msg)) return
        val reply = msg.replyTo
        val id = msg.arg1
        val callLimitMs = if (msg.arg2 > 0) msg.arg2.toLong() else 60_000L
        val request = msg.data?.getString(EngineProtocol.KEY_REQUEST) ?: ""
        // EVLC: arg2 is the longest the add-on may go without a sign of life; the whole call may take KEY_TOTAL_MS (a sign-in waits minutes for the person)
        val totalLimitMs = msg.data?.getLong(EngineProtocol.KEY_TOTAL_MS, callLimitMs) ?: callLimitMs
        // the start of Python gets 30 s; the call gets its own limit once Python runs, and 512 MB of memory above what the engine holds then
        EngineWatchdog.arm(reply, id, 30_000L)
        EngineWorker.handler.post {
            val text = try {
                AddonFiles.installDemo(applicationContext)
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                EngineHostCalls.begin(reply, id)
                EngineWatchdog.startCall(reply, id, callLimitMs, 512L * 1024L, totalLimitMs)
                Python.getInstance().getModule("evlc_kodi.engine").callAttr("run", request, AddonFiles.root(applicationContext).path).toString()
            } catch (e: Throwable) {
                failure("The engine could not run the add-on.", e.toString())
            }
            EngineHostCalls.end(id)
            EngineWatchdog.disarm(id)
            working.set(false)
            EngineReplies.send(reply, id, text, false)
        }
    }

    /** Work on the one worker thread (the same one that runs Python, so files are never changed while an add-on reads them), with a time limit. */
    private fun onWorker(msg: Message, limitMs: Long, work: () -> String): Boolean {
        if (!enter(msg)) return false
        val reply = msg.replyTo
        val id = msg.arg1
        EngineWatchdog.arm(reply, id, limitMs)
        EngineWorker.handler.post {
            val text = try {
                work()
            } catch (e: Throwable) {
                "FAILED: $e"
            }
            EngineWatchdog.disarm(id)
            working.set(false)
            EngineReplies.send(reply, id, text, false)
        }
        return true
    }

    /** EVLC sends the files of one add-on: the pipe is read on the worker thread, and closed there whatever happens. */
    @Suppress("DEPRECATION")
    private fun installAddon(msg: Message) {
        val data = msg.data
        val addonId = data?.getString(EngineProtocol.KEY_ID) ?: ""
        val stamp = data?.getString(EngineProtocol.KEY_STAMP) ?: ""
        val pipe = data?.getParcelable<ParcelFileDescriptor>(EngineProtocol.KEY_ZIP)
        if (pipe == null) {
            EngineReplies.send(msg.replyTo, msg.arg1, "FAILED: no archive came with the request", false)
            return
        }
        val taken = onWorker(msg, if (msg.arg2 > 0) msg.arg2.toLong() else 120_000L) {
            val problem = ParcelFileDescriptor.AutoCloseInputStream(pipe).use { installer.install(addonId, stamp, it) }
            if (problem == null) "OK" else "FAILED: $problem"
        }
        // a request that was refused (the engine is busy) reads nothing: the pipe is closed so that the writer learns that nobody reads
        if (!taken) {
            try {
                pipe.close()
            } catch (e: Exception) {
            }
        }
    }

    /** An answer in the shape of a run result, for a failure of the engine itself. */
    private fun failure(message: String, detail: String): String {
        val ir = JSONObject().put("v", 1).put("kind", "error").put("message", message).put("detail", detail.take(1000))
        return JSONObject().put("ir", ir).put("log", JSONArray()).toString()
    }

    private fun runPython(msg: Message) {
        if (!enter(msg)) return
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
            working.set(false)
            EngineReplies.send(reply, id, text, false)
        }
    }
}
