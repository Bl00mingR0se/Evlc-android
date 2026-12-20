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
        const val WHAT_HOST_CALL = 101
        const val KEY_TEXT = "text"
        const val KEY_BROKER = "broker"
        const val KEY_MAIN_PACKAGES = "mainPackages"
        const val KEY_REQUEST = "request"
        const val KEY_OP = "op"
        const val KEY_ARGS = "args"
    }

    private val ui = Handler(Looper.getMainLooper())
    private var service: Messenger? = null
    private var bound = false
    private var nextId = 1
    private val pending = HashMap<Int, (String) -> Unit>()
    private val queue = ArrayList<Message>()
    private var broker: SpikeBroker? = null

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

    fun close() {
        queue.clear()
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
        } catch (e: Exception) {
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
        queue.clear()
        val callbacks = ArrayList<(String) -> Unit>(pending.values)
        pending.clear()
        for (cb in callbacks) cb("FAILED: $reason")
    }

    private fun lost(reason: String) {
        log(reason)
        service = null
        unbind()
        queue.clear()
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
        val b = SpikeBroker(uid)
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
