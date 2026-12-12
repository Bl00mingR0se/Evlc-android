package org.videolan.vlc.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long a live setting waits for its next change before it is applied */
const val LIVE_SETTING_DEBOUNCE_MS = 30L

/**
 * Applies the last value of a setting that changes in bursts (a slider that is dragged) once the changes have stopped
 * for [delayMs], instead of once per change. Every change goes through JNI to libvlc (and often to a database or the
 * preferences too), and a drag makes dozens of them per second.
 *
 * What is waiting is never lost: [flush] applies it right away (when the finger is lifted, or the screen is closed),
 * [cancel] drops it. Everything runs on the thread of [scope], the main thread for a view model or a fragment.
 */
class LiveSettingDebouncer(private val scope: CoroutineScope, private val delayMs: Long = LIVE_SETTING_DEBOUNCE_MS) {

    private var job: Job? = null
    private var pending: (() -> Unit)? = null

    /** Applies [action] after [delayMs] without a new call. A newer call replaces the one that is waiting. */
    fun post(action: () -> Unit) {
        pending = action
        job?.cancel()
        job = scope.launch {
            delay(delayMs)
            runPending()
        }
    }

    /** Applies what is waiting, if anything, without waiting for the delay. */
    fun flush() {
        job?.cancel()
        job = null
        runPending()
    }

    /** Drops what is waiting, if anything. */
    fun cancel() {
        job?.cancel()
        job = null
        pending = null
    }

    private fun runPending() {
        val action = pending ?: return
        pending = null
        action()
    }
}
