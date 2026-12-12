package org.videolan.vlc.media

import android.util.Log
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "VLC/NativeReleaseGuard"

/**
 * Keeps a libvlc object from being released while a call is running on it, and keeps new calls from starting on an
 * object that is being released.
 *
 * The native part of a libvlc object is freed by its release(). A call that is inside JNI at that moment works on
 * memory that is gone and brings the whole app down with a signal that no try/catch sees. Checking `isReleased`
 * first does not help: the release can start on another thread right after the check. This happens when the user
 * moves the equalizer, the speed or the delay while the player is replaced (a track change, a restart of the player,
 * [PlayerController.releaseForIdle]).
 *
 * Every call that changes the object goes through [use]. The release goes through [close], which stops new calls
 * from starting, then [awaitIdle], which waits for the calls that are running to be over, then the release itself.
 *
 * The calls are counted with one atomic number, there is no lock: nothing ever makes a caller wait, so the main
 * thread is never blocked by a release that takes its time. A call that arrives once the release has started is not
 * made, because the object is going away. A coroutine mutex would not do here, the calls that have to be protected
 * are plain functions that are called from the main thread.
 *
 * There is one guard per libvlc object, see [PlayerController].
 */
class NativeReleaseGuard {

    /** The number of calls that are running, and [CLOSED] when the release has started */
    private val state = AtomicInteger(0)

    /** True from the moment the release has started: no call starts any more */
    val isClosed: Boolean
        get() = (state.get() and CLOSED) != 0

    /** The number of calls that are running right now */
    val callsInFlight: Int
        get() = state.get() and CLOSED.inv()

    /**
     * Runs [block] unless the release has started, and keeps the release waiting until [block] is over.
     *
     * @param fallback what to return when the release has started and [block] is not run
     * @return what [block] returns, or [fallback]
     */
    fun <T> use(fallback: T, block: () -> T): T {
        if (!enter()) return fallback
        try {
            return block()
        } finally {
            exit()
        }
    }

    private fun enter(): Boolean {
        while (true) {
            val current = state.get()
            if ((current and CLOSED) != 0) return false
            if (state.compareAndSet(current, current + 1)) return true
        }
    }

    private fun exit() {
        state.decrementAndGet()
    }

    /**
     * Starts the release: no call starts any more. The calls that are running are not interrupted, see [awaitIdle].
     * It can be called more than once.
     */
    fun close() {
        while (true) {
            val current = state.get()
            if ((current and CLOSED) != 0) return
            if (state.compareAndSet(current, current or CLOSED)) return
        }
    }

    /**
     * Blocks until the calls that were running when [close] was called are over: call it on a background thread,
     * just before the release. The calls are short (a setter that goes through JNI), so this takes a few
     * milliseconds at most.
     *
     * @param timeoutMs how long to wait. When it is over the release goes on, as it did before this guard existed.
     * @return true when no call is running any more, false when the time was over before
     */
    fun awaitIdle(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (callsInFlight > 0) {
            if (System.nanoTime() >= deadline) {
                Log.w(TAG, "$callsInFlight call(s) still running after $timeoutMs ms, the release goes on")
                return false
            }
            try {
                Thread.sleep(1L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return true
    }

    private companion object {
        const val CLOSED = 0x40000000
    }
}
