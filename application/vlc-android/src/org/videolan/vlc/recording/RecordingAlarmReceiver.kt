package org.videolan.vlc.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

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
        const val ACTION_RECORD = "org.videolan.vlc.recording.RECORD"
        const val EXTRA_ID = "id"
    }
}
