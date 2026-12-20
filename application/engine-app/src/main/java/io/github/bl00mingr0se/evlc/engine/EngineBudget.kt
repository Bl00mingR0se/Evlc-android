package io.github.bl00mingr0se.evlc.engine

/**
 * EVLC: add-on engine. The time one call may take, as plain arithmetic (no Android in it, so it is checked on the build machine).
 * Two limits: [idleMs] is the longest the add-on may go without a sign of life (a question to EVLC, an answer of EVLC, a new
 * connection: see [touch]), and [totalMs] is the longest the whole call may take. A call that only loops or sleeps shows no sign of
 * life and ends after [idleMs]; a call that really works (a sign-in that waits a few minutes for the person, a search that asks many
 * sites) goes on until [totalMs]. Time that is spent waiting for a person (see [pause] and [resume]) counts for neither limit.
 * Several threads of an add-on can wait at the same time: the clock stands still as long as any of them does.
 */
class EngineBudget(startMs: Long, val idleMs: Long, val totalMs: Long) {
    private val startedAt = startMs
    private var lastSign = startMs
    private var waiting = 0
    private var pausedAt = 0L
    private var pausedTotal = 0L

    /** The add-on shows a sign of life. */
    @Synchronized
    fun touch(now: Long) {
        if (waiting == 0) lastSign = now
    }

    /** The add-on waits for EVLC (a question to the person). */
    @Synchronized
    fun pause(now: Long) {
        if (waiting == 0) pausedAt = now
        waiting++
    }

    /** The answer came: a sign of life, and the time of the wait is not counted. */
    @Synchronized
    fun resume(now: Long) {
        if (waiting == 0) return
        waiting--
        if (waiting == 0) {
            pausedTotal += now - pausedAt
            pausedAt = 0L
            lastSign = now
        }
    }

    /** null while all is well, else the reason why the call has to end. */
    @Synchronized
    fun verdict(now: Long): String? {
        if (waiting > 0) return null
        val counted = now - startedAt - pausedTotal
        if (counted > totalMs) {
            return if (idleMs == totalMs) "the call took longer than $totalMs ms" else "the call took longer than $totalMs ms in all"
        }
        if (now - lastSign > idleMs) {
            return if (idleMs == totalMs) "the call took longer than $idleMs ms" else "the add-on showed no sign of life for more than $idleMs ms"
        }
        return null
    }
}
