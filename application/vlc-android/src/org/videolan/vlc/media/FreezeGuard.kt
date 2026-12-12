package org.videolan.vlc.media

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import org.videolan.tools.isAppStarted

/**
 * Keeps an idle audio output from being left open in a process that the system freezes.
 *
 * When the audio is paused and the app is in the background, the service leaves the foreground and the process
 * becomes a cached one. Since Android 14 the system may then freeze it (the "cached apps freezer", on by default
 * since Android 15). The libvlc audio output (an `AudioTrack` and the threads that feed it) that is frozen with the
 * process is not in a state that can be taken up again: when the process runs again, writing to it can fail or crash.
 *
 * So a player that stays paused in the background is released after [GRACE_MS]
 * ([PlayerController.releaseForIdle]). What it takes to go on is kept in memory ([PlayerController.IdleSnapshot]: the
 * address of the media and the position) and the playback still looks paused, at the same position. When the user
 * plays again, [prepareResume] says that the playback has to be opened again: the temporary files of the cache
 * are removed and [org.videolan.vlc.media.player.PlaybackController.play] opens the media at the saved position
 * with a new player, so with a new audio output. What the app keeps on disk (the settings, the medialibrary) is
 * never touched.
 *
 * Nothing tells an app that its own process is going to be frozen or was frozen (Android 16 has a callback for the
 * frozen state of the process that hosts a binder, see [FrozenStateWatcher], it cannot observe the own process).
 * A frozen process or a device that sleeps is told by the clock instead: the timers count the time that the device
 * is awake, [SystemClock.elapsedRealtime] counts the time that it sleeps too, so a timer that ran late shows that
 * the process did not run. This is only logged: the release is made at that time in any case, and again when the
 * playback goes on if the timer did not run yet.
 *
 * Everything is logged under [TAG].
 */
class FreezeGuard(private val context: Context, private val player: PlayerController) : DefaultLifecycleObserver {

    private val handler = Handler(Looper.getMainLooper())
    private var observing = false

    /** [SystemClock.elapsedRealtime] when the audio was paused, 0 when it is not paused */
    private var pausedSince = 0L

    /** [SystemClock.elapsedRealtime] when the app went to the background, 0 when it is in the foreground */
    private var backgroundSince = 0L

    /** [SystemClock.elapsedRealtime] at which the pending release was due, to tell when its timer ran late */
    private var dueAt = 0L

    private val releaseTask = Runnable { onGraceElapsed() }

    /** The audio was paused: if the app is in the background, or goes there, the player is released after [GRACE_MS]. */
    @MainThread
    fun onPaused() {
        val now = SystemClock.elapsedRealtime()
        pausedSince = now
        observe()
        if (isAppStarted()) backgroundSince = 0L else if (backgroundSince == 0L) backgroundSince = now
        schedule(now)
    }

    /** The playback goes on: nothing is idle anymore. */
    @MainThread
    fun onPlaying() = clear()

    /** The playback is over: nothing is idle anymore. */
    @MainThread
    fun onStopped() = clear()

    /** The service is destroyed. */
    @MainThread
    fun detach() {
        clear()
        if (observing) {
            observing = false
            ProcessLifecycleOwner.get().lifecycle.removeObserver(this)
        }
    }

    /**
     * The playback is asked to go on after a pause.
     *
     * When the audio was paused in the background for longer than [GRACE_MS] and the player was not released yet, it
     * is now: the timer could not run because the process was frozen, so the player may be in a bad state too.
     *
     * @return the position, in milliseconds, at which the media has to be opened again with a new player when the
     * player was released; null when it can simply go on
     */
    @MainThread
    fun prepareResume(): Long? {
        releaseIfLate("the playback was asked to go on")
        val snapshot = player.idleSnapshot ?: return null
        val removed = purgeCache()
        Log.i(TAG, "The playback goes on with a new player (and a new audio output) at ${snapshot.timeMs} ms, $removed temporary files removed from the cache")
        return snapshot.timeMs
    }

    /**
     * Releases the player of an audio playback that stayed paused in the background for longer than [GRACE_MS], when the
     * timer did not do it: the timer could not run in a process that was frozen, so the player may be in a bad state and
     * may not take a change of its position. It is called when the playback is asked to go on and when the position is
     * changed ("previous" goes back to 0 ms, a seek): the change is then made on what the playback goes on from, the
     * position of the released player, and it is not lost with the player.
     *
     * @param why what is asked, for the log
     */
    @MainThread
    fun releaseIfLate(why: String) {
        if (player.idleSnapshot != null) return
        val idle = idleBackgroundMillis(SystemClock.elapsedRealtime())
        if (idle < GRACE_MS) return
        Log.w(TAG, "$why after $idle ms paused in the background and the idle timer did not run: the process was probably frozen")
        releaseIdle("late, when $why")
    }

    override fun onStart(owner: LifecycleOwner) {
        val idle = idleBackgroundMillis(SystemClock.elapsedRealtime())
        backgroundSince = 0L
        handler.removeCallbacks(releaseTask)
        if (idle >= GRACE_MS) releaseIdle("the app came back after $idle ms")
    }

    override fun onStop(owner: LifecycleOwner) {
        val now = SystemClock.elapsedRealtime()
        backgroundSince = now
        schedule(now)
    }

    private fun observe() {
        if (observing) return
        observing = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    private fun clear() {
        pausedSince = 0L
        handler.removeCallbacks(releaseTask)
    }

    /** How long the audio was paused with the app in the background, 0 when it is not paused or not in the background */
    private fun idleBackgroundMillis(now: Long): Long {
        if (pausedSince == 0L || backgroundSince == 0L) return 0L
        return maxOf(0L, now - maxOf(pausedSince, backgroundSince))
    }

    private fun schedule(now: Long) {
        handler.removeCallbacks(releaseTask)
        if (pausedSince == 0L || backgroundSince == 0L || player.idleSnapshot != null) return
        dueAt = maxOf(pausedSince, backgroundSince) + GRACE_MS
        handler.postDelayed(releaseTask, maxOf(0L, dueAt - now))
    }

    private fun onGraceElapsed() {
        val now = SystemClock.elapsedRealtime()
        val late = now - dueAt
        if (late > LATE_TOLERANCE_MS) {
            Log.w(TAG, "The idle timer ran $late ms late: the process was frozen or the device was asleep")
        }
        // What the timer was set for may have changed since
        if (!player.isPaused() || backgroundSince == 0L) return
        releaseIdle("paused for ${idleBackgroundMillis(now)} ms in the background")
    }

    private fun releaseIdle(reason: String): Boolean {
        handler.removeCallbacks(releaseTask)
        if (player.idleSnapshot != null) return true
        val snapshot = player.releaseForIdle()
        if (snapshot == null) {
            Log.i(TAG, "The player is kept ($reason): it is not an audio playback that can be taken up again")
            return false
        }
        Log.i(TAG, "The audio output was released ($reason): paused at ${snapshot.timeMs} ms of ${snapshot.length} ms")
        return true
    }

    /**
     * Removes the temporary files that are left in the cache folder of the app: a stale buffer of a player that was
     * frozen must not be read again. Only the files that are directly in the folder are removed; the folders of the
     * image caches, the guide and the like are not touched, nor is a downloaded update, nor a file that was written
     * a moment ago. What the app stores elsewhere (the settings, the medialibrary) is not in this folder.
     *
     * @return the number of files removed
     */
    private fun purgeCache(): Int {
        var removed = 0
        try {
            val oldEnough = System.currentTimeMillis() - RECENT_FILE_MS
            context.cacheDir?.listFiles()?.forEach { file ->
                if (file.isFile && file.name !in KEPT_FILES && file.lastModified() < oldEnough && file.delete()) removed++
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "The cache folder could not be cleaned", e)
        }
        return removed
    }

    companion object {
        const val TAG = "VLC/FreezeGuard"

        /** How long the audio has to stay paused in the background before the player is released */
        const val GRACE_MS = 8_000L

        /** A timer that runs later than this after the time it was due shows that the process did not run */
        private const val LATE_TOLERANCE_MS = 3_000L

        /** A file written more recently than this may be in use: it is not removed from the cache */
        private const val RECENT_FILE_MS = 10_000L

        /** `ApplicationExitInfo.REASON_FREEZER` (Android 14): the process was killed while it was frozen */
        private const val REASON_FREEZER = 14

        /** Files of the cache folder that are not temporary: an update that was downloaded and is waiting to be installed */
        private val KEPT_FILES = setOf("update.apk")

        @Volatile
        private var exitsLogged = false

        /**
         * Logs, once per process, why the earlier processes of the app ended. On Android 14 and later the system says
         * when it killed a process that it had frozen, which is what a crash after a long sleep can be.
         * Reads the list of the system, call it off the main thread.
         */
        fun logPreviousExits(context: Context) {
            if (exitsLogged || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            exitsLogged = true
            try {
                val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
                for (exit in manager.getHistoricalProcessExitReasons(context.packageName, 0, 5)) {
                    val frozen = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && exit.reason == REASON_FREEZER
                    Log.i(TAG, "An earlier process (${exit.processName}) ended at ${exit.timestamp} with the reason ${exit.reason}" +
                            (if (frozen) ", killed by the system while it was frozen" else "") + ": ${exit.description ?: ""}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "The reasons why the earlier processes ended are not available", e)
            }
        }
    }
}
