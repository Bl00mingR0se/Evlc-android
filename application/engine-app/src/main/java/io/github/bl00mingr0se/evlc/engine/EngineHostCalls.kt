package io.github.bl00mingr0se.evlc.engine

import android.os.Bundle
import android.os.Message
import android.os.Messenger
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * EVLC: add-on engine. The doorway from the running add-on to EVLC (the main app): a question for the person, a progress bar, a setting
 * to keep. Python calls EngineBridge.hostCall; this sends the question to EVLC as a message and holds the Python thread until EVLC has
 * answered (or until nobody can: EVLC went away, or the wait is over). While it waits, the time limit of the call does not run (the
 * person may take a minute to answer): see EngineWatchdog.pause. The text of the question and of the answer is JSON; EVLC treats
 * the question as untrusted (an add-on can write anything into it).
 */
object EngineHostCalls {
    /** the longest the engine waits for an answer of EVLC */
    private const val MAX_WAIT_MS = 10L * 60L * 1000L

    /** a question can be this long at most (a Binder message carries about 1 MB for the whole process, text goes over as 2 bytes a character) */
    private const val MAX_ARGS_CHARS = 100_000

    private val nextCall = AtomicInteger(1)
    private val waiting = ConcurrentHashMap<Int, ArrayBlockingQueue<String>>()

    @Volatile
    private var runTo: Messenger? = null

    @Volatile
    private var runId = 0

    /** A run starts: its questions go to [to], tagged with the number of the request [id]. One run at a time. */
    fun begin(to: Messenger?, id: Int) {
        runId = id
        runTo = to
    }

    /** The run is over: a question that is still waiting gets the answer "null" (nobody to ask any more). */
    fun end(id: Int) {
        if (runId == id) {
            runTo = null
            runId = 0
        }
        cancelAll()
    }

    /** The question of the add-on; returns the answer text of EVLC, or "null". Runs on the thread of Python. */
    fun call(op: String, argsJson: String): String {
        val to = runTo
        val id = runId
        if (to == null || op.length > 64 || argsJson.length > MAX_ARGS_CHARS) return "null"
        val callId = nextCall.getAndIncrement()
        val queue = ArrayBlockingQueue<String>(1)
        waiting[callId] = queue
        val m = Message.obtain()
        m.what = EngineProtocol.WHAT_HOST_CALL
        m.arg1 = id
        m.arg2 = callId
        val data = Bundle()
        data.putString(EngineProtocol.KEY_OP, op)
        data.putString(EngineProtocol.KEY_ARGS, argsJson)
        m.data = data
        EngineWatchdog.pause(id)
        return try {
            to.send(m)
            queue.poll(MAX_WAIT_MS, TimeUnit.MILLISECONDS) ?: "null"
        } catch (e: Exception) {
            "null"
        } finally {
            waiting.remove(callId)
            EngineWatchdog.resume(id)
        }
    }

    /** EVLC has answered question [callId]. */
    fun answer(callId: Int, text: String) {
        waiting[callId]?.offer(text)
    }

    /** Nobody is left to answer: every question that waits gets "null". */
    fun cancelAll() {
        for (q in waiting.values) q.offer("null")
    }
}
