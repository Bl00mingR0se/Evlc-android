package org.videolan.vlc.recording

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.videolan.vlc.R
import org.videolan.vlc.cloud.CloudDvr
import org.videolan.vlc.cloud.CloudUploader
import org.videolan.vlc.cloud.PendingUpload
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Takes a finished recording from the storage of the app, where libvlc wrote it, to the one place that recordings are
 * saved to ([RecordingLocation]):
 *
 *  - a folder: the recording is copied into it, the copy is checked, and then the file is deleted;
 *  - a drive: the recording stays where it is until [org.videolan.vlc.cloud.CloudUploadWorker] has uploaded it and checked
 *    that the drive holds all of it, and is deleted then;
 *  - none (the folder was given up, or the drive was signed out of, while it was recorded): the recording stays in the
 *    storage of the app, and is taken care of when a place is chosen ([RecordingManager.recoverLeftovers]).
 *
 * Only MPEG transport streams named like a DVR recording are taken ([DvrRecordings.isRecordingName],
 * [DvrRecordings.isTransportStream]); anything else is left where it is. It is retried later when the folder can't be
 * written, so a recording is never lost on the way: a file is only deleted after its copy was checked.
 */
class RecordingExportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val path = inputData.getString(KEY_PATH) ?: return Result.failure()
        val announce = inputData.getBoolean(KEY_ANNOUNCE, true)
        val file = File(path)
        if (!file.exists()) return Result.success()
        waitUntilComplete(file)
        val context = applicationContext
        if (file.length() < DvrRecordings.TS_PACKET) {
            // The stream never started: not even one packet was recorded
            file.delete()
            return Result.success()
        }
        val valid = withContext(Dispatchers.IO) { DvrRecordings.isRecordingName(file.name) && DvrRecordings.isTransportStream(file) }
        if (!valid) {
            // Nothing but a transport stream, named like a recording, is saved or uploaded. The file is not touched.
            Log.w(TAG, "${file.name} is not a DVR recording (a .ts file with an MPEG transport stream): it is left where it is")
            if (announce) toast(context, context.getString(R.string.recording_not_ts))
            return Result.success()
        }
        return when (RecordingLocation.kind(context)) {
            RecordingLocation.Kind.CLOUD -> queueUpload(context, file)
            RecordingLocation.Kind.FOLDER -> saveToFolder(context, file)
            RecordingLocation.Kind.NONE -> {
                Log.i(TAG, "No folder or drive is set up: ${file.name} stays in the storage of the app")
                if (announce) toast(context, context.getString(R.string.recording_no_place))
                Result.success()
            }
        }
    }

    /** Copies the recording into the folder, and deletes the file once the copy is checked */
    private suspend fun saveToFolder(context: Context, file: File): Result {
        val folder = RecordingDestination.getFolder(context) ?: return Result.success()
        return try {
            withContext(Dispatchers.IO) { RecordingDestination.export(context, file, folder) }
            file.delete()
            toast(context, context.getString(R.string.recording_saved))
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The folder can not be written for now (an IOException), or the access to it was taken back (a SecurityException)
            Log.w(TAG, "Could not save the recording ${file.name}", e)
            if (runAttemptCount < MAX_ATTEMPTS) {
                Result.retry()
            } else {
                toast(context, context.getString(R.string.recording_kept))
                Result.failure()
            }
        }
    }

    /**
     * A drive is the save location: the recording is queued for the upload, from the file where it is. The upload deletes the
     * file when the drive holds all of it. A problem here never affects the recording.
     */
    private suspend fun queueUpload(context: Context, file: File): Result {
        try {
            val queued = withContext(Dispatchers.IO) { queueOnce(context, file) }
            if (queued) toast(context, context.getString(R.string.recording_saved_cloud, CloudDvr.provider(context)?.title.orEmpty()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not queue the upload of ${file.name}", e)
        }
        return Result.success()
    }

    /**
     * The same recording is queued once, however often it is handed over (every start of the app does).
     * @return true when it was queued now, false when it was queued before
     */
    private fun queueOnce(context: Context, file: File): Boolean {
        if (CloudUploader.isQueued(context, file.name)) return false
        val recordedAt = PendingUpload.startFromName(file.name, file.lastModified())
        CloudUploader.enqueue(context, PendingUpload(file.name, null, file.absolutePath, file.length(), recordedAt))
        return true
    }

    /** libvlc may still be closing the file when the recording just ended: wait until it stops growing. */
    private suspend fun waitUntilComplete(file: File) {
        var size = -1L
        repeat(15) {
            val current = file.length()
            if (current == size) return
            size = current
            delay(2_000L)
        }
    }

    private fun toast(context: Context, message: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val TAG = "VLC/RecordingExport"
        private const val KEY_PATH = "path"
        private const val KEY_ANNOUNCE = "announce"
        private const val MAX_ATTEMPTS = 5

        /**
         * One job per file: handing the same file over twice does not save it twice.
         * @param announce false for a file that is only found again later (see [RecordingManager.recoverLeftovers]): the user
         * is not told again, every time the app starts, that nothing can be done with it until a place is chosen
         */
        fun enqueue(context: Context, file: File, announce: Boolean = true) {
            val request = OneTimeWorkRequestBuilder<RecordingExportWorker>()
                    .setInputData(workDataOf(KEY_PATH to file.absolutePath, KEY_ANNOUNCE to announce))
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                    .build()
            WorkManager.getInstance(context).enqueueUniqueWork("recording-${file.name}", ExistingWorkPolicy.KEEP, request)
        }
    }
}
