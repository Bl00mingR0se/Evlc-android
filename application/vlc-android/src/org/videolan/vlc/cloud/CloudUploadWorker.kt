package org.videolan.vlc.cloud

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.videolan.vlc.R
import org.videolan.vlc.gui.preferences.PreferencesActivity

/**
 * Copies one finished recording to the "EVLC DVR" folder of the linked account and adds it to the shared index, so that
 * E-VLC on the other phones of the account finds it. The uploads of [CloudUploader] run one after the other.
 *
 * It never gives up on a recording for a reason that may pass: no network, an error of the service, a sign-in that has to
 * be renewed. It is tried again later (the part that was sent already is kept), or when the user has linked the account
 * again. The recording itself always stays where it was saved.
 */
class CloudUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    /** Set when Android did not let the upload show its notification: it runs without it */
    private var foregroundFailed = false

    override suspend fun doWork(): Result {
        val context = applicationContext
        val upload = inputData.getString(KEY_UPLOAD)?.let { PendingUpload.fromJson(it) } ?: return Result.success()
        // Turned off, or signed out of, while this one waited in the queue
        if (!CloudDvr.isReady(context)) return Result.success()
        val service = CloudDvr.service(context) ?: return Result.success()
        val source = upload.source(context)
        if (!canRead(source)) {
            Log.w(TAG, "The recording ${upload.name} can not be read anymore, it is not uploaded")
            return Result.success()
        }
        showProgress(upload, service.kind, 0L)
        try {
            val folderId = CloudDvr.cachedFolderId(context) ?: service.ensureFolder().also { CloudDvr.cacheFolderId(context, it) }
            val deviceId = CloudDvr.deviceId(context)
            val cloudName = upload.cloudName(deviceId)
            val remoteId = service.upload(folderId, cloudName, source) { done -> showProgress(upload, service.kind, done) }
            val entry = DvrEntry(
                    id = "$deviceId/${upload.name}",
                    title = upload.title(),
                    channel = "",
                    recordedAt = upload.recordedAt,
                    sizeBytes = upload.size,
                    fileName = cloudName,
                    remoteId = remoteId,
                    device = CloudDvr.deviceName()
            )
            // This phone only writes its own index file: it keeps its earlier recordings and adds this one
            val own = service.readIndex(folderId).entries.filter { it.id.startsWith("$deviceId/") && it.id != entry.id }
            service.writeOwnIndex(folderId, CloudDvr.indexName(context), DvrIndex(own + entry))
            toast(context, context.getString(R.string.cloud_dvr_uploaded, service.kind.title))
            return Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: NeedsLinkException) {
            // Nothing helps until the user signs in again: the recording waits for that, and the user is told
            CloudUploader.keepUntilLinked(context, upload)
            alert(context, NOTIFICATION_LINK,
                    context.getString(R.string.cloud_dvr_needs_link_title, e.provider.title),
                    context.getString(R.string.cloud_dvr_needs_link_text))
            return Result.success()
        } catch (e: CloudFullException) {
            alert(context, NOTIFICATION_FULL,
                    context.getString(R.string.cloud_dvr_full_title, e.provider.title),
                    context.getString(R.string.cloud_dvr_full_text, upload.title()))
            return Result.success()
        } catch (e: Exception) {
            Log.w(TAG, "Could not upload ${upload.name}", e)
            // "Not found": the folder may have been deleted by the user, so it is looked for again
            if (e is CloudException && e.code == 404) CloudDvr.cacheFolderId(context, null)
            if (runAttemptCount < MAX_ATTEMPTS) return Result.retry()
            alert(context, NOTIFICATION_FAILED,
                    context.getString(R.string.cloud_dvr_failed_title),
                    context.getString(R.string.cloud_dvr_failed_text, upload.title()))
            return Result.success()
        }
    }

    private suspend fun canRead(source: UploadSource): Boolean = withContext(Dispatchers.IO) {
        try {
            source.openAt(0L).use { true }
        } catch (e: Exception) {
            false
        }
    }

    /** Shows how far the upload is, in the notification that keeps it running when the app is closed */
    private suspend fun showProgress(upload: PendingUpload, provider: CloudDvr.Provider, done: Long) {
        if (foregroundFailed) return
        try {
            setForeground(foregroundInfo(upload, provider, done))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Android does not always let a service start from the background: the upload goes on without the notification
            foregroundFailed = true
            Log.w(TAG, "The upload runs without a notification", e)
        }
    }

    private fun foregroundInfo(upload: PendingUpload, provider: CloudDvr.Provider, done: Long): ForegroundInfo {
        val context = applicationContext
        createChannels(context)
        val percent = if (upload.size > 0L) (done * 100L / upload.size).toInt().coerceIn(0, 100) else 0
        val cancel = WorkManager.getInstance(context).createCancelPendingIntent(getId())
        val notification = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
                .setSmallIcon(R.drawable.ic_notif_cloud_upload)
                .setContentTitle(context.getString(R.string.cloud_dvr_uploading, provider.title))
                .setContentText(upload.title())
                .setProgress(100, percent, false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setContentIntent(openSettings(context))
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, context.getString(android.R.string.cancel), cancel)
                .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_PROGRESS, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_PROGRESS, notification)
        }
    }

    /** A notification that tells the user about a problem and opens the settings of the app when it is tapped */
    private fun alert(context: Context, notificationId: Int, title: String, text: String) {
        createChannels(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ALERT)
                .setSmallIcon(R.drawable.ic_notif_cloud_upload)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openSettings(context))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build()
        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (e: SecurityException) {
            // Android 13 and later: the user did not allow notifications
            Log.w(TAG, "Notifications are not allowed", e)
        }
    }

    private fun openSettings(context: Context): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(context, 0, Intent(context, PreferencesActivity::class.java), flags)
    }

    private fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_PROGRESS) == null) {
            val channel = NotificationChannel(CHANNEL_PROGRESS, context.getString(R.string.cloud_dvr_upload_channel), NotificationManager.IMPORTANCE_LOW)
            channel.description = context.getString(R.string.cloud_dvr_upload_channel_desc)
            manager.createNotificationChannel(channel)
        }
        if (manager.getNotificationChannel(CHANNEL_ALERT) == null) {
            val channel = NotificationChannel(CHANNEL_ALERT, context.getString(R.string.cloud_dvr_alert_channel), NotificationManager.IMPORTANCE_DEFAULT)
            channel.description = context.getString(R.string.cloud_dvr_alert_channel_desc)
            manager.createNotificationChannel(channel)
        }
    }

    private fun toast(context: Context, text: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val TAG = "VLC/CloudUpload"
        internal const val KEY_UPLOAD = "upload"

        /** After this many tries (over about a day: the waits between them grow) the recording is left on the phone only */
        private const val MAX_ATTEMPTS = 14

        private const val CHANNEL_PROGRESS = "evlc_cloud_upload"
        private const val CHANNEL_ALERT = "evlc_cloud_alert"

        // Apart from the ids of the enum NotificationIds (below 50, and the recommendations that count up from 47)
        const val NOTIFICATION_PROGRESS = 9101
        const val NOTIFICATION_LINK = 9102
        const val NOTIFICATION_FULL = 9103
        const val NOTIFICATION_FAILED = 9104
    }
}
