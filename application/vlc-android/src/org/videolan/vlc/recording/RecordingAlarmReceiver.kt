package org.videolan.vlc.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.videolan.vlc.BuildConfig

/**
 * Receives the alarm of a scheduled recording ([RecordingSchedule]) and, after the phone restarted or the app was
 * updated, sets the alarms again.
 */
class RecordingAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            ACTION_RECORD -> intent.getStringExtra(EXTRA_ID)?.let { RecordingSchedule.onAlarm(app, it) }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> RecordingSchedule.rearm(app)
        }
    }

    companion object {
        // starts with the application ID, like every action of the app, so that it cannot match an action of another app
        const val ACTION_RECORD = "${BuildConfig.APP_ID}.recording.RECORD"
        const val EXTRA_ID = "id"
    }
}
