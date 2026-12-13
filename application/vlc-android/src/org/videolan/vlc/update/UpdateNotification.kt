package org.videolan.vlc.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.videolan.vlc.R
import org.videolan.vlc.gui.preferences.EXTRA_OPEN_UPDATES
import org.videolan.vlc.gui.preferences.PreferencesActivity

/** The notice that a newer build is published: tapping it opens the settings of the updates, which look again and offer it */
object UpdateNotification {
    private const val TAG = "VLC/UpdateNotice"
    private const val CHANNEL = "evlc_update"

    // Apart from the ids of the enum NotificationIds and of the cloud upload notices (9101 to 9104)
    private const val NOTIFICATION_ID = 9105

    fun show(context: Context, found: CheckResult.Available) {
        createChannel(context)
        val intent = Intent(context, PreferencesActivity::class.java).putExtra(EXTRA_OPEN_UPDATES, true)
        // The request code is its own: the notices of the cloud upload also open the settings
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(context, NOTIFICATION_ID, intent, flags)
        val text = context.getString(R.string.evlc_update_notification_text, found.release.version.text)
        val notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notif_update)
                .setContentTitle(context.getString(R.string.evlc_update_notification_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // Android 13 and later: the user did not allow notifications
            Log.w(TAG, "Notifications are not allowed", e)
        }
    }

    private fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) == null) {
            val channel = NotificationChannel(CHANNEL, context.getString(R.string.evlc_update_notification_channel), NotificationManager.IMPORTANCE_DEFAULT)
            channel.description = context.getString(R.string.evlc_update_notification_channel_desc)
            manager.createNotificationChannel(channel)
        }
    }
}
