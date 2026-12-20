package io.github.bl00mingr0se.evlc.engine

import android.os.Bundle
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import java.io.FileInputStream

/** EVLC: add-on engine (branch py-spike). The text of a file under /proc (their reported length is 0, so read to the end). */
internal fun readProcText(path: String): String = FileInputStream(path).use { String(it.readBytes()) }

/** EVLC: add-on engine (branch py-spike). The memory this process holds in RAM now, in kB (VmRSS), or 0 when it cannot be read. */
internal fun residentKb(): Long {
    try {
        for (line in readProcText("/proc/self/status").lineSequence()) {
            if (line.startsWith("VmRSS:")) {
                return line.substring(6).trim().split(Regex("\\s+"))[0].toLong()
            }
        }
    } catch (e: Exception) {
    }
    return 0L
}

/** EVLC: add-on engine (branch py-spike). Answers to EVLC. */
object EngineReplies {
    /** a Binder message carries about 1 MB for the whole process and text goes over as 2 bytes a character: a longer answer is replaced by an error (todo: shared memory) */
    const val MAX_CHARS = 200_000

    private fun tooBig(n: Int): String =
        "{\"ir\":{\"v\":1,\"kind\":\"error\",\"message\":\"The answer of the add-on was too big for this version of the engine.\",\"detail\":\"" + n + " characters\"},\"log\":[]}"

    fun send(to: Messenger?, id: Int, text: String, killed: Boolean) {
        if (to == null) return
        val body = if (text.length > MAX_CHARS) tooBig(text.length) else text
        val m = Message.obtain()
        m.what = EngineProtocol.REPLY
        m.arg1 = id
        val data = Bundle()
        data.putString(EngineProtocol.KEY_TEXT, body)
        data.putBoolean(EngineProtocol.KEY_KILLED, killed)
        m.data = data
        try {
            to.send(m)
        } catch (e: Exception) {
        }
    }
}

/** EVLC: add-on engine (branch py-spike). The one thread that runs the Python calls (the main thread stays free for the watchdog). */
object EngineWorker {
    private val thread = android.os.HandlerThread("evlc-engine-python").apply { start() }
    val handler = android.os.Handler(thread.looper)
}

/**
 * EVLC: add-on engine (branch py-spike). The limit of a call. A thread of plain Java (it needs no Python and no lock of Python, so
 * a call that loops forever cannot hold it back) looks every 100 ms: a call that has run longer than its time limit, or that holds
 * more memory than its budget above where it started, ends the whole process. Nothing of a hung or greedy add-on stays behind; the
 * next call starts a clean process (about 1.5 s for Python to start).
 */
object EngineWatchdog {
    private class Job(
        val to: Messenger?,
        val id: Int,
        val budget: EngineBudget,
        val baselineKb: Long,
        val budgetKb: Long
    )

    @Volatile
    private var job: Job? = null
    private var started = false

    @Synchronized
    private fun ensureStarted() {
        if (started) return
        started = true
        val t = Thread({ loop() }, "evlc-watchdog")
        t.isDaemon = true
        t.start()
    }

    /** A call has arrived: Python's own start gets [startLimitMs]. */
    fun arm(to: Messenger?, id: Int, startLimitMs: Long) {
        job = Job(to, id, EngineBudget(SystemClock.elapsedRealtime(), startLimitMs, startLimitMs), 0L, 0L)
        ensureStarted()
    }

    /**
     * Python runs: the call may go [callLimitMs] without a sign of life and [totalLimitMs] in all (see EngineBudget; the default is
     * the same time for both) and, when [memoryBudgetKb] is above 0, it gets that much memory above what is held now.
     */
    fun startCall(to: Messenger?, id: Int, callLimitMs: Long, memoryBudgetKb: Long, totalLimitMs: Long = callLimitMs) {
        job = Job(to, id, EngineBudget(SystemClock.elapsedRealtime(), callLimitMs, Math.max(callLimitMs, totalLimitMs)), residentKb(), memoryBudgetKb)
    }

    fun disarm(id: Int) {
        val j = job
        if (j != null && j.id == id) job = null
    }

    /** The add-on waits for EVLC (it asked the person something): the time of the call stands still until [resume]. The memory limit stays. */
    fun pause(id: Int) {
        val j = job ?: return
        if (j.id == id) j.budget.pause(SystemClock.elapsedRealtime())
    }

    fun resume(id: Int) {
        val j = job ?: return
        if (j.id == id) j.budget.resume(SystemClock.elapsedRealtime())
    }

    /** A sign of life of the add-on: it opened a connection or got an answer (it may do that from any of its threads). */
    fun touch() {
        job?.budget?.touch(SystemClock.elapsedRealtime())
    }

    private fun loop() {
        while (true) {
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
            }
            val j = job ?: continue
            val used = residentKb()
            val timeWhy = j.budget.verdict(SystemClock.elapsedRealtime())
            val why: String? = when {
                timeWhy != null -> timeWhy
                j.budgetKb > 0 && used > j.baselineKb + j.budgetKb ->
                    "the call held " + (used - j.baselineKb) / 1024 + " MB more memory than at its start (limit " + j.budgetKb / 1024 + " MB)"
                else -> null
            }
            if (why == null) continue
            if (job !== j) continue // the call ended in the meantime
            EngineReplies.send(
                j.to, j.id,
                "ENGINE STOPPED: " + why + ".\nThe engine ended its own process (pid " + Process.myPid() + "), so that nothing of the call is left running.",
                true
            )
            try {
                Thread.sleep(150)
            } catch (e: InterruptedException) {
            }
            Process.killProcess(Process.myPid())
        }
    }
}
