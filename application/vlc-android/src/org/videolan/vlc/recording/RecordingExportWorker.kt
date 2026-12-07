package org.videolan.vlc.recording

import android.content.Context
import android.net.Uri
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.videolan.vlc.R
import org.videolan.vlc.cloud.CloudDvr
import org.videolan.vlc.cloud.CloudUploader
import org.videolan.vlc.cloud.PendingUpload
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Moves a finished recording from the storage of the app to the recordings folder, then deletes it.
 * It is retried later when the folder can't be written, so a recording is never lost on the way.
 */
class RecordingExportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val path = inputData.getString(KEY_PATH) ?: return Result.failure()
        val file = File(path)
        if (!file.exists()) return Result.success()
        waitUntilComplete(file)
        if (file.length() == 0L) {
            // The stream never started: nothing was recorded
            file.delete()
            return Result.success()
        }
        val context = applicationContext
        // What the upload to the cloud needs to know, as long as the file is still there
        val size = file.length()
        val recordedAt = PendingUpload.startFromName(file.name, file.lastModified())
        return try {
            val copy = withContext(Dispatchers.IO) { export(context, file) }
            val moved = copy != null
            if (moved) file.delete()
            toast(context, if (moved) R.string.recording_saved else R.string.recording_kept)
            queueUpload(context, file, copy, size, recordedAt)
            Result.success()
        } catch (e: IOException) {
            Log.w(TAG, "Could not save the recording ${file.name}", e)
            if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else {
                toast(context, R.string.recording_kept)
                Result.failure()
            }
        }
    }

    /** The folder picked by the user, or the default one when the access to it was lost. Returns the copy, null when there is none. */
    private fun export(context: Context, file: File): Uri? {
        val folder = RecordingDestination.getFolder(context) ?: return RecordingDestination.export(context, file, null)
        return try {
            RecordingDestination.export(context, file, folder)
        } catch (e: SecurityException) {
            Log.w(TAG, "No access to $folder anymore, using the default folder", e)
            RecordingDestination.export(context, file, null)
        }
    }

    /**
     * Cloud DVR: the recording that was just saved is also copied to the cloud, from the copy in the recordings folder
     * (or from the file itself when it could not be moved). A problem here never affects the saved recording.
     */
    private fun queueUpload(context: Context, file: File, copy: Uri?, size: Long, recordedAt: Long) {
        try {
            if (!CloudDvr.isReady(context)) return
            val upload = if (copy != null) {
                PendingUpload(file.name, copy.toString(), null, size, recordedAt)
            } else {
                PendingUpload(file.name, null, file.absolutePath, size, recordedAt)
            }
            CloudUploader.enqueue(context, upload)
        } catch (e: Exception) {
            Log.w(TAG, "Could not queue the upload of ${file.name}", e)
        }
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

    private fun toast(context: Context, message: Int) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val TAG = "VLC/RecordingExport"
        private const val KEY_PATH = "path"
        private const val MAX_ATTEMPTS = 5

        /** One job per file: handing the same file over twice does not save it twice. */
        fun enqueue(context: Context, file: File) {
            val request = OneTimeWorkRequestBuilder<RecordingExportWorker>()
                    .setInputData(workDataOf(KEY_PATH to file.absolutePath))
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                    .build()
            WorkManager.getInstance(context).enqueueUniqueWork("recording-${file.name}", ExistingWorkPolicy.KEEP, request)
        }
    }
}
