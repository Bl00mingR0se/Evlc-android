package org.videolan.vlc.util

import android.util.Log
import androidx.annotation.MainThread
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.resources.AppContextProvider
import org.videolan.resources.util.getFromMl
import org.videolan.tools.AppScope
import java.util.concurrent.ConcurrentHashMap

/**
 * The streams of the history that the user deleted and that wait, for a few seconds, for the choice to undo it (the
 * "stream deleted" message with its "cancel" action).
 *
 * The wait did belong to the screen of the streams: its view model started it, and the message posted the deletion on a
 * handler. Three things made a deleted stream come back, in the list at once or after a restart of the app:
 * - the view model keeps one stream to delete: a second stream deleted before the end of the wait took the place of the first,
 *   which was never removed from the medialibrary;
 * - when the user left the screen during the wait, the scope of the view model was cancelled with it, and nothing was deleted;
 * - when the app was closed during the wait, the handler was gone with the process.
 *
 * Here each stream waits on its own, in the scope of the application, so leaving the screen does not cancel it; the lists
 * skip a stream that waits ([isPending]); and when the app goes to the background, where nobody can undo any more, what still
 * waits is removed at once ([flush]).
 */
object StreamDeletions : DefaultLifecycleObserver {
    private const val TAG = "VLC/StreamDeletions"

    /** The time to undo: the length of the message that offers it (see UiTools.snackerWithCancel) */
    private const val UNDO_DELAY_MS = 3000L

    /** The id of the media of each stream that waits, with the job that removes it */
    private val pending = ConcurrentHashMap<Long, Job>()
    private var observing = false

    /** Whether the stream of this media id was deleted by the user and is not removed from the medialibrary yet: a list must not show it */
    fun isPending(id: Long) = pending.containsKey(id)

    /**
     * The stream is removed from the medialibrary after the time to undo it, unless [cancel] is called before.
     * From now, [isPending] is true for it.
     */
    @MainThread
    fun schedule(media: MediaWrapper) {
        val id = media.id
        if (id == 0L) return
        observe()
        pending.remove(id)?.cancel()
        pending[id] = AppScope.launch {
            delay(UNDO_DELAY_MS)
            commit(id)
        }
    }

    /** The user undid the deletion of the stream: it stays in the medialibrary */
    @MainThread
    fun cancel(media: MediaWrapper) {
        pending.remove(media.id)?.cancel()
    }

    /** The app is in the background: nobody can undo any more, so what waits is removed now */
    override fun onStop(owner: LifecycleOwner) {
        flush()
    }

    @MainThread
    private fun flush() {
        for (id in pending.keys.toList()) {
            pending[id]?.cancel()
            AppScope.launch { commit(id) }
        }
    }

    private suspend fun commit(id: Long) {
        try {
            AppContextProvider.appContext.getFromMl { removeExternalMedia(id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Unable to remove the stream of the media $id", e)
        } finally {
            pending.remove(id)
        }
    }

    @MainThread
    private fun observe() {
        if (observing) return
        observing = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }
}
