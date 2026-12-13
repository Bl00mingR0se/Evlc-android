package org.videolan.vlc.recording

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.videolan.tools.Settings
import java.util.UUID

/**
 * The shows that are going to be recorded, picked in the guide. Each one has an alarm that starts [RecordingService]
 * when the show begins, even if the app is closed; the alarms are set again when the phone restarts
 * ([RecordingAlarmReceiver]).
 */
object RecordingSchedule {

    /** The recording starts this long before the show... (the times of a listing are not exact) */
    const val LEAD_MS = 60_000L

    /**
     * ...and ends this long after it. None: the recording stops where the show ends in the listing, which is where the next
     * show begins on the ruler of the guide, so it does not run into that one.
     */
    const val TAIL_MS = 0L

    private const val TAG = "VLC/RecordingSchedule"
    private const val KEY = "recording_schedule"

    /** A show that will be recorded. [start] and [stop] are the times of the show, in milliseconds since the epoch. */
    class Entry(val id: String, val uri: String, val channel: String, val title: String, val start: Long, val stop: Long)

    @Volatile
    private var items: List<Entry>? = null
    private val data = MutableLiveData<List<Entry>>()

    /** The scheduled shows, for the screens that show them */
    fun scheduled(context: Context): LiveData<List<Entry>> {
        all(context)
        return data
    }

    /** The shows that are scheduled and not over */
    fun all(context: Context): List<Entry> {
        items?.let { return it }
        val loaded = decode(Settings.getInstance(context).getString(KEY, null))
        items = loaded
        data.postValue(loaded)
        return loaded
    }

    fun isScheduled(context: Context, uri: String) = all(context).any { it.uri == uri }

    /** The scheduled recording of the show of [uri] that starts at [start], if any */
    fun find(context: Context, uri: String, start: Long) = all(context).firstOrNull { it.uri == uri && it.start == start }

    /** Schedules the recording of a show that has not started yet. */
    fun add(context: Context, uri: String, channel: String, title: String, start: Long, stop: Long): Entry {
        val entry = Entry(UUID.randomUUID().toString(), uri, channel, title, start, stop)
        save(context, all(context) + entry)
        arm(context, entry)
        return entry
    }

    fun remove(context: Context, id: String) {
        context.getSystemService<AlarmManager>()?.cancel(pendingIntent(context, id))
        save(context, all(context).filter { it.id != id })
    }

    /** The alarm of the show [id] went off: the recording starts, unless the show is over. */
    fun onAlarm(context: Context, id: String) {
        val entry = all(context).firstOrNull { it.id == id } ?: return
        save(context, all(context).filter { it.id != id })
        val endsAt = entry.stop + TAIL_MS
        if (endsAt <= System.currentTimeMillis()) return
        RecordingService.start(context, entry.uri, entry.channel, entry.title, endsAt)
    }

    /** Sets the alarms again, after the phone restarted or the app was updated (alarms do not survive either). */
    fun rearm(context: Context) {
        val now = System.currentTimeMillis()
        val before = all(context)
        val remaining = before.filter { it.stop + TAIL_MS > now }
        if (remaining.size != before.size) save(context, remaining)
        remaining.forEach { arm(context, it) }
    }

    private fun arm(context: Context, entry: Entry) {
        val alarms = context.getSystemService<AlarmManager>() ?: return
        val at = maxOf(entry.start - LEAD_MS, System.currentTimeMillis() + 1_000L)
        val pending = pendingIntent(context, entry.id)
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            } else {
                // No permission for exact alarms: the recording may start a few minutes late
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Exact alarms are not allowed", e)
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        }
    }

    private fun pendingIntent(context: Context, id: String): PendingIntent {
        val intent = Intent(context, RecordingAlarmReceiver::class.java)
                .setAction(RecordingAlarmReceiver.ACTION_RECORD)
                .putExtra(RecordingAlarmReceiver.EXTRA_ID, id)
        return PendingIntent.getBroadcast(context, id.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun save(context: Context, list: List<Entry>) {
        items = list
        data.postValue(list)
        Settings.getInstance(context).edit { putString(KEY, encode(list)) }
    }

    private fun encode(list: List<Entry>): String {
        val array = JSONArray()
        list.forEach {
            array.put(JSONObject()
                    .put("id", it.id)
                    .put("uri", it.uri)
                    .put("channel", it.channel)
                    .put("title", it.title)
                    .put("start", it.start)
                    .put("stop", it.stop))
        }
        return array.toString()
    }

    private fun decode(text: String?): List<Entry> {
        if (text.isNullOrEmpty()) return emptyList()
        return try {
            val array = JSONArray(text)
            (0 until array.length()).map { array.getJSONObject(it) }.map {
                Entry(it.getString("id"), it.getString("uri"), it.getString("channel"), it.getString("title"),
                        it.getLong("start"), it.getLong("stop"))
            }
        } catch (e: JSONException) {
            Log.w(TAG, "The list of scheduled recordings could not be read", e)
            emptyList()
        }
    }
}
