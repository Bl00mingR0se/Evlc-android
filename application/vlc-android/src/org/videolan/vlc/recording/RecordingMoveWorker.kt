package org.videolan.vlc.recording

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.videolan.vlc.cloud.CloudDvr
import org.videolan.vlc.cloud.CloudUploader
import org.videolan.vlc.cloud.PendingUpload
import org.videolan.vlc.cloud.currentSize

/**
 * Moves the DVR recordings that are saved on this phone to the Google Drive or OneDrive that was signed in (see
 * [RecordingLocation]): the ones in the recordings folder, and the ones in the old default folder `Movies/E-VLC` that
 * earlier versions of E-VLC saved to. It only queues them ([CloudUploader]); the uploads then run one after the other
 * in the background. Each recording is deleted from the phone by the upload, after the drive was checked to hold all
 * of it, so nothing is deleted here and a recording is never lost on the way.
 *
 * It does only what is not done yet, so it can run again at any time (it does, when the settings or the DVR browser
 * are opened): a recording that is queued already is skipped, and one that is not on the phone anymore is not listed.
 */
class RecordingMoveWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        // Signed out again before this ran: there is nothing to move to
        if (!CloudDvr.isLinked(context)) return Result.success()
        val saved = withContext(Dispatchers.IO) { DvrRecordings.savedLocally(context) }
        if (saved == null) {
            // A folder that can not be read right now (the card is out, or the app that keeps the folder fails)
            Log.w(TAG, "The recordings on the phone could not be listed")
            return if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
        }
        var queued = 0
        withContext(Dispatchers.IO) {
            for (recording in saved) {
                if (!DvrRecordings.isRecordingName(recording.name)) continue
                if (CloudUploader.isQueued(context, recording.name)) continue
                // The size is asked again: the list may not tell it, and a size that is not known is never uploaded
                // (the recording would be deleted after an upload that holds nothing)
                val size = currentSize(context, recording.uri, recording.size)
                if (size <= 0L) {
                    Log.w(TAG, "The size of ${recording.name} is not known: it stays where it is")
                    continue
                }
                // In the drive already: only deleting it from the phone failed. It is not uploaded again and again.
                if (CloudUploader.wasUploaded(context, recording.name, size)) continue
                CloudUploader.enqueue(context, PendingUpload(recording.name, recording.uri.toString(), null, size, recording.recordedAt))
                queued++
            }
            // What was recorded while no place was set up, or could not be moved before, waits in the storage of the app
            RecordingManager.recoverLeftovers(context)
            // Nothing was left in the folder: it is not used anymore
            RecordingLocation.finishMoveIfDone(context)
        }
        Log.i(TAG, "$queued recordings queued for the upload")
        return Result.success()
    }

    private companion object {
        const val TAG = "VLC/RecordingMove"
        const val MAX_ATTEMPTS = 5
    }
}
