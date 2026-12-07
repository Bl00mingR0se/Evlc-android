package org.videolan.vlc.cloud

import android.content.Context
import android.net.Uri
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.videolan.tools.Settings
import org.videolan.vlc.recording.DvrRecordings
import java.io.File
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * A finished recording that waits to be copied to the cloud.
 * @property name the file name of the recording as it was made: `<date>-<time>_<title>.ts`
 * @property uri where the copy is that was saved to the recordings folder, null when the file is still in the storage of the app
 * @property path the file in the storage of the app, for a recording that has no copy
 * @property size the size in bytes
 * @property recordedAt when the recording started (milliseconds since the epoch)
 */
class PendingUpload(val name: String, val uri: String?, val path: String?, val size: Long, val recordedAt: Long) {

    fun toJson(): String = JSONObject()
            .put("name", name)
            .put("uri", uri)
            .put("path", path)
            .put("size", size)
            .put("recordedAt", recordedAt)
            .toString()

    /** What the recording is called on screen: its file name without the date and the extension, with spaces for the underscores */
    fun title(): String {
        val stem = name.substringBeforeLast('.')
        val hasDate = stem.length > STAMP_LENGTH + 1 && stem[8] == '-' && stem[STAMP_LENGTH] == '_'
        val rest = if (hasDate) stem.substring(STAMP_LENGTH + 1) else stem
        return rest.replace('_', ' ').trim().ifEmpty { name }
    }

    /** The name of the file in the cloud: the name of the recording and the id of this phone, so that two phones never share a name */
    fun cloudName(deviceId: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) "${name.substring(0, dot)}_$deviceId${name.substring(dot)}" else "${name}_$deviceId"
    }

    /** Where to read the recording from. The size of a recording in a folder is asked again: the one that was noted may be stale. */
    fun source(context: Context): UploadSource = when {
        uri != null -> {
            val address = Uri.parse(uri)
            UriSource(context, address, currentSize(context, address, size))
        }
        path != null -> FileSource(File(path))
        else -> throw IllegalStateException("There is no recording to upload")
    }

    /** Deletes the recording from this phone, wherever it is. False when it could not be deleted. */
    fun deleteLocal(context: Context): Boolean = when {
        uri != null -> DvrRecordings.deleteUri(context, Uri.parse(uri))
        path != null -> File(path).delete()
        else -> false
    }

    companion object {
        /** The length of the date at the start of a recording's name: yyyyMMdd-HHmmss */
        private const val STAMP_LENGTH = 15
        private const val STAMP_FORMAT = "yyyyMMdd-HHmmss"

        /** What [toJson] wrote, null when the text is not an upload */
        fun fromJson(text: String): PendingUpload? = try {
            val json = JSONObject(text)
            val name = json.optString("name")
            if (name.isEmpty()) {
                null
            } else {
                PendingUpload(
                        name = name,
                        uri = json.optString("uri").ifEmpty { null },
                        path = json.optString("path").ifEmpty { null },
                        size = json.optLong("size"),
                        recordedAt = json.optLong("recordedAt")
                )
            }
        } catch (e: JSONException) {
            null
        }

        /** When the recording started, read from the date in its file name; [fallback] when the name has none */
        fun startFromName(name: String, fallback: Long): Long {
            if (name.length < STAMP_LENGTH) return fallback
            return try {
                SimpleDateFormat(STAMP_FORMAT, Locale.US).parse(name.substring(0, STAMP_LENGTH))?.time ?: fallback
            } catch (e: ParseException) {
                fallback
            }
        }
    }
}

/**
 * The queue of the recordings that are copied to the cloud: each finished recording is [enqueue]d, and the uploads run
 * one after the other in the background ([CloudUploadWorker]), on Wi-Fi only unless the user allowed more. They go on
 * after the phone was restarted, and an upload that was interrupted goes on where it stopped.
 */
object CloudUploader {

    private const val QUEUE = "cloud-dvr-uploads"
    private const val KEY_WAITING = "cloud_dvr_waiting_uploads"
    private const val KEY_KEPT = "cloud_dvr_kept_after_upload"

    /** More recordings than this that stay on the phone after their upload are not remembered: the oldest facts are not worth it */
    private const val MAX_KEPT = 500
    private val lock = Any()

    /** Queues the copy of a recording to the cloud. It starts as soon as the network allows it. */
    fun enqueue(context: Context, upload: PendingUpload) {
        val app = context.applicationContext
        val network = if (CloudDvr.wifiOnly(app)) NetworkType.UNMETERED else NetworkType.CONNECTED
        val request = OneTimeWorkRequestBuilder<CloudUploadWorker>()
                .setInputData(workDataOf(CloudUploadWorker.KEY_UPLOAD to upload.toJson()))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(tagOf(upload.name))
                .build()
        // One after the other: a recording is large, and each one adds itself to the index file that the next one rewrites
        WorkManager.getInstance(app).enqueueUniqueWork(QUEUE, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /**
     * True when the upload of the recording called [name] waits in the queue or is under way. It keeps the same recording
     * from being queued twice (the screens that move recordings ask again and again). It blocks: not for the main thread.
     */
    fun isQueued(context: Context, name: String): Boolean = try {
        WorkManager.getInstance(context.applicationContext).getWorkInfosByTag(tagOf(name)).get().any { !it.state.isFinished }
    } catch (e: Exception) {
        false
    }

    private fun tagOf(name: String) = "cloud-upload:$name"

    /**
     * Remembers that the recording [name] of [size] bytes is in the drive, checked, but could not be deleted from this phone
     * (the system did not allow it). The move of the recordings to the drive does not upload it again and again
     * ([wasUploaded]). Forgotten when the user signs out ([cancelAll]).
     */
    fun rememberUploaded(context: Context, name: String, size: Long) {
        val app = context.applicationContext
        synchronized(lock) {
            val settings = Settings.getInstance(app)
            val kept = HashSet(settings.getStringSet(KEY_KEPT, null).orEmpty())
            if (kept.size >= MAX_KEPT) return
            kept.add("$size:$name")
            settings.edit { putStringSet(KEY_KEPT, kept) }
        }
    }

    /** True when [rememberUploaded] was told about this recording: it is in the drive already, only deleting it here failed */
    fun wasUploaded(context: Context, name: String, size: Long): Boolean =
            Settings.getInstance(context.applicationContext).getStringSet(KEY_KEPT, null).orEmpty().contains("$size:$name")

    /** Keeps a recording until the account is linked again: [resumeWaiting] queues it then */
    fun keepUntilLinked(context: Context, upload: PendingUpload) {
        val app = context.applicationContext
        synchronized(lock) {
            saveWaiting(app, waiting(app).filter { it.name != upload.name } + upload)
        }
    }

    /** The account was linked: the recordings that waited for that are queued again */
    fun resumeWaiting(context: Context) {
        val app = context.applicationContext
        val uploads = synchronized(lock) {
            val kept = waiting(app)
            saveWaiting(app, emptyList())
            kept
        }
        NotificationManagerCompat.from(app).cancel(CloudUploadWorker.NOTIFICATION_LINK)
        for (upload in uploads) enqueue(app, upload)
    }

    /** Stops everything: the uploads in the queue, the one that runs, and what is remembered about them */
    fun cancelAll(context: Context) {
        val app = context.applicationContext
        WorkManager.getInstance(app).cancelUniqueWork(QUEUE)
        synchronized(lock) {
            saveWaiting(app, emptyList())
            Settings.getInstance(app).edit { remove(KEY_KEPT) }
        }
        UploadSessions.clear(app)
        val notifications = NotificationManagerCompat.from(app)
        notifications.cancel(CloudUploadWorker.NOTIFICATION_PROGRESS)
        notifications.cancel(CloudUploadWorker.NOTIFICATION_LINK)
        notifications.cancel(CloudUploadWorker.NOTIFICATION_FULL)
        notifications.cancel(CloudUploadWorker.NOTIFICATION_FAILED)
    }

    private fun waiting(context: Context): List<PendingUpload> {
        val text = Settings.getInstance(context).getString(KEY_WAITING, null) ?: return emptyList()
        return try {
            val array = JSONArray(text)
            (0 until array.length()).mapNotNull { PendingUpload.fromJson(array.optString(it)) }
        } catch (e: JSONException) {
            emptyList()
        }
    }

    private fun saveWaiting(context: Context, uploads: List<PendingUpload>) {
        val array = JSONArray()
        for (upload in uploads) array.put(upload.toJson())
        Settings.getInstance(context).edit {
            if (uploads.isEmpty()) remove(KEY_WAITING) else putString(KEY_WAITING, array.toString())
        }
    }
}
