package org.videolan.mobile.app.spike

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
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import org.videolan.vlc.addons.kodi.KodiEngineZip
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/**
 * EVLC: add-on engine test (branch py-spike). The main app's side of the connection to the engine: a second app, "EVLC Add-on Engine"
 * (no permissions, its own user id). It binds the service of the engine (only an app signed with the same key may), sends requests as
 * messages and hands the engine the network broker: the only way the engine gets to the network is through EVLC.
 */
class EngineClient(private val context: Context, private val log: (String) -> Unit) {
    companion object {
        // the debug build of the main app talks to the debug build of the engine
        const val ENGINE_PACKAGE = "io.github.bl00mingr0se.evlc.engine.debug"
        const val ENGINE_SERVICE = "io.github.bl00mingr0se.evlc.engine.EngineService"

        // the same numbers as EngineProtocol in the engine app
        const val WHAT_HELLO = 1
        const val WHAT_BROKER = 2
        const val WHAT_SELFTEST = 3
        const val WHAT_NET = 4
        const val WHAT_HANG = 5
        const val WHAT_MEMORY = 6
        const val WHAT_RUN = 7
        const val WHAT_HOST_ANSWER = 8
        const val WHAT_LIST = 9
        const val WHAT_INSTALL = 10
        const val WHAT_REMOVE = 11
        const val WHAT_HOST_CALL = 101
        const val KEY_TEXT = "text"
        const val KEY_BROKER = "broker"
        const val KEY_MAIN_PACKAGES = "mainPackages"
        const val KEY_REQUEST = "request"
        const val KEY_OP = "op"
        const val KEY_ARGS = "args"
        const val KEY_ID = "id"
        const val KEY_STAMP = "stamp"
        const val KEY_ZIP = "zip"
        const val KEY_TOTAL_MS = "totalMs"
    }

    private val ui = Handler(Looper.getMainLooper())
    private var service: Messenger? = null
    private var bound = false
    private var nextId = 1
    private val pending = HashMap<Int, (String) -> Unit>()
    private val queue = ArrayList<Message>()
    private var broker: SpikeBroker? = null

    /** What the add-ons asked the network for (kept when the engine process starts again) */
    val netStats = BrokerStats()

    /** The add-on that runs in the engine asks EVLC for something. The text is untrusted: check it with AddonIr.parseHostCall before use. */
    var onHostCall: ((runId: Int, callId: Int, op: String, args: String) -> Unit)? = null
    private val replies = Messenger(Handler(Looper.getMainLooper()) { m ->
        onReply(m)
        true
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null) return
            service = Messenger(binder)
            log("connected to the engine app")
            handOverBroker()
            val waiting = ArrayList<Message>(queue)
            queue.clear()
            for (m in waiting) deliver(m)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            lost("the engine process ended")
        }

        override fun onBindingDied(name: ComponentName?) {
            lost("the connection to the engine died")
        }

        override fun onNullBinding(name: ComponentName?) {
            lost("the engine gave no connection")
        }
    }

    /** Sends a request; [done] gets the text of the answer (or "FAILED: ..."). Binds the engine first when it is not connected. */
    fun request(what: Int, callLimitMs: Int, extras: Bundle?, done: (String) -> Unit) {
        val id = nextId++
        pending[id] = done
        val m = Message.obtain()
        m.what = what
        m.arg1 = id
        m.arg2 = callLimitMs
        m.replyTo = replies
        if (extras != null) m.data = extras
        deliver(m)
    }

    /** The answer (JSON text) to a question of the add-on that runs in the engine. */
    fun answerHostCall(runId: Int, callId: Int, json: String) {
        val s = service ?: return
        val m = Message.obtain()
        m.what = WHAT_HOST_ANSWER
        m.arg1 = runId
        m.arg2 = callId
        val data = Bundle()
        data.putString(KEY_TEXT, json)
        m.data = data
        try {
            s.send(m)
        } catch (e: Exception) {
            log("could not answer the engine: $e")
        }
    }

    /** The add-ons that the engine holds, with the stamp of each ([KodiEngineRequest.stampOf] of the copy it got); null when it did not answer. */
    fun listAddons(done: (Map<String, String>?) -> Unit) {
        request(WHAT_LIST, 30_000, null) { text ->
            done(try {
                val o = JSONObject(text)
                val map = LinkedHashMap<String, String>()
                for (key in o.keys()) map[key] = o.optString(key, "")
                map
            } catch (e: Exception) {
                null
            })
        }
    }

    /** Sends the files of one add-on to the engine (a zip through a pipe); [done] gets "OK" or "FAILED: ...". */
    fun installAddon(id: String, stamp: String, dir: File, done: (String) -> Unit) {
        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (e: IOException) {
            done("FAILED: no pipe to the engine ($e)")
            return
        }
        val extras = Bundle()
        extras.putString(KEY_ID, id)
        extras.putString(KEY_STAMP, stamp)
        extras.putParcelable(KEY_ZIP, pipe[0])
        // the engine reads one end; the files are written into the other end on a thread of their own
        thread(name = "evlc-engine-zip", isDaemon = true) {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { KodiEngineZip.write(dir, it) }
            } catch (e: Exception) {
                log("the files of $id did not reach the engine: $e")
            }
        }
        request(WHAT_INSTALL, 120_000, extras, done)
    }

    fun removeAddon(id: String, done: (String) -> Unit) {
        val extras = Bundle()
        extras.putString(KEY_ID, id)
        request(WHAT_REMOVE, 30_000, extras, done)
    }

    /** The pipe of an install: our own copy of its read end is closed once the message has gone (or never will), else the writer would never learn that the reader is gone. */
    @Suppress("DEPRECATION")
    private fun closeHandles(m: Message) {
        val pipe = try {
            m.data?.getParcelable<ParcelFileDescriptor>(KEY_ZIP)
        } catch (e: Exception) {
            null
        }
        try {
            pipe?.close()
        } catch (e: Exception) {
        }
    }

    private fun dropQueue() {
        for (m in queue) closeHandles(m)
        queue.clear()
    }

    fun close() {
        dropQueue()
        pending.clear()
        service = null
        unbind()
    }

    private fun deliver(m: Message) {
        val id = m.arg1
        val s = service
        if (s == null) {
            queue.add(m)
            connect()
            return
        }
        try {
            s.send(m)
            closeHandles(m)
        } catch (e: Exception) {
            closeHandles(m)
            log("could not send to the engine: $e")
            service = null
            unbind()
            val cb = pending.remove(id)
            cb?.invoke("FAILED: the engine did not take the request ($e)")
        }
    }

    private fun connect() {
        if (bound) return
        val intent = Intent()
        intent.setClassName(ENGINE_PACKAGE, ENGINE_SERVICE)
        val ok = try {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            log("the system refused the connection: " + e.message)
            false
        }
        if (ok) {
            bound = true
            log("binding to the engine app...")
        } else {
            unbind()
            failAll("the engine app is not installed, or EVLC may not talk to it (install EVLC-Add-on-Engine-...-debug from the release page)")
        }
    }

    private fun unbind() {
        bound = false
        try {
            context.unbindService(connection)
        } catch (e: Exception) {
        }
    }

    private fun failAll(reason: String) {
        dropQueue()
        val callbacks = ArrayList<(String) -> Unit>(pending.values)
        pending.clear()
        for (cb in callbacks) cb("FAILED: $reason")
    }

    private fun lost(reason: String) {
        log(reason)
        service = null
        unbind()
        dropQueue()
        val ids = ArrayList<Int>(pending.keys)
        // a reply that was already on its way may still arrive a moment after the news that the process ended
        ui.postDelayed({
            for (id in ids) {
                val cb = pending.remove(id)
                cb?.invoke("FAILED: $reason before it answered")
            }
        }, 400)
    }

    private fun onReply(m: Message) {
        if (m.what == WHAT_HOST_CALL) {
            onHostCall?.invoke(m.arg1, m.arg2, m.data?.getString(KEY_OP) ?: "", m.data?.getString(KEY_ARGS) ?: "")
            return
        }
        val cb = pending.remove(m.arg1) ?: return
        val text = m.data?.getString(KEY_TEXT) ?: "(no text)"
        cb(text)
    }

    /** The engine has no network permission: it gets the broker, and only the engine's user id may use it. */
    @Suppress("DEPRECATION")
    private fun handOverBroker() {
        val s = service ?: return
        val uid = try {
            context.packageManager.getPackageUid(ENGINE_PACKAGE, 0)
        } catch (e: Exception) {
            -1
        }
        if (uid < 0) {
            log("cannot find the user id of the engine app: no broker handed over")
            return
        }
        val b = SpikeBroker(uid, netStats)
        broker = b
        val m = Message.obtain()
        m.what = WHAT_BROKER
        val data = Bundle()
        data.putBinder(KEY_BROKER, b)
        m.data = data
        try {
            s.send(m)
        } catch (e: Exception) {
            log("could not hand the broker to the engine: $e")
        }
    }
}
