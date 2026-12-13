package org.videolan.vlc.gui.guide

import android.content.Context
import android.text.format.DateUtils
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import org.videolan.vlc.R
import org.videolan.vlc.guide.GuideChannel
import org.videolan.vlc.guide.Programme
import org.videolan.vlc.recording.BackgroundRecordings
import org.videolan.vlc.recording.RecordingSchedule
import org.videolan.vlc.recording.RecordingService
import org.videolan.vlc.recording.RecordingSetup

/**
 * What a long press on a channel of the guide offers: record the channel now, or pick one of its next shows.
 * The recording runs in the background ([RecordingService]) whatever the app is playing, and goes on when the app is
 * closed. A show that has not started yet is scheduled ([RecordingSchedule]); picking it again cancels it.
 */
object GuideRecordDialog {

    private const val MAX_SHOWS = 30

    private class Row(val title: String, val detail: String, val onClick: () -> Unit)

    fun show(context: Context, channel: GuideChannel, programmes: List<Programme>) {
        // Recording is only available once the user chose, in the settings, where the recordings go
        if (!RecordingSetup.isDone(context)) {
            RecordingSetup.showRequired(context)
            return
        }
        val now = System.currentTimeMillis()
        val running = BackgroundRecordings.forUri(channel.url)
        val rows = ArrayList<Row>()
        rows.add(channelRow(context, channel, running))
        programmes.filter { it.stop > now }.take(MAX_SHOWS).forEach { rows.add(showRow(context, channel, it, now, running != null)) }

        val adapter = object : ArrayAdapter<Row>(context, android.R.layout.simple_list_item_2, android.R.id.text1, rows) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                view.findViewById<TextView>(android.R.id.text1).text = rows[position].title
                view.findViewById<TextView>(android.R.id.text2).text = rows[position].detail
                return view
            }
        }
        AlertDialog.Builder(context)
                .setTitle(channel.name)
                .setAdapter(adapter) { _, which -> rows[which].onClick() }
                .setNegativeButton(R.string.cancel, null)
                .show()
    }

    /**
     * What a tap on a show in the grid of the guide offers: its time and description, to watch the channel when the show
     * is on ([watch] opens it), and to record the show, schedule it, or cancel that.
     */
    fun showProgramme(context: Context, channel: GuideChannel, show: Programme, watch: () -> Unit) {
        val now = System.currentTimeMillis()
        val airing = show.start <= now && now < show.stop
        val range = context.getString(R.string.record_row_range, dayAndTime(context, show.start), time(context, show.stop))
        val description = show.description?.trim()
        val text = if (description.isNullOrEmpty()) context.getString(R.string.guide_programme_no_description) else description
        val recording = BackgroundRecordings.forUri(channel.url) != null
        val scheduled = !airing && show.start > now && RecordingSchedule.find(context.applicationContext, channel.url, show.start) != null
        // The button that records: none for a show that is over or that is on while the channel is already being recorded
        val label = when {
            show.stop <= now -> 0
            airing && recording -> 0
            airing -> R.string.guide_programme_record
            scheduled -> R.string.guide_programme_unschedule
            else -> R.string.guide_programme_schedule
        }
        // What the recording covers: from the moment of the press, or a minute before the show (RecordingSchedule.LEAD_MS), to where the next show begins
        val note = when {
            label == R.string.guide_programme_record -> context.getString(R.string.guide_programme_note_now, time(context, show.stop))
            label == R.string.guide_programme_schedule -> context.getString(R.string.guide_programme_note_later, time(context, show.stop))
            airing && recording -> context.getString(R.string.record_row_recording, time(context, show.stop))
            else -> null
        }
        val message = StringBuilder(range)
        if (note != null) message.append("\n").append(note)
        message.append("\n\n").append(text)
        val builder = AlertDialog.Builder(context)
                .setTitle(show.title)
                .setMessage(message.toString())
                .setNegativeButton(R.string.close, null)
        if (airing) builder.setPositiveButton(R.string.guide_programme_watch) { _, _ -> watch() }
        if (label != 0) {
            builder.setNeutralButton(label) { _, _ ->
                // Recording is only available once the user chose, in the settings, where the recordings go
                if (RecordingSetup.isDone(context)) showRow(context, channel, show, System.currentTimeMillis(), recording).onClick()
                else RecordingSetup.showRequired(context)
            }
        }
        builder.show()
    }

    /** The first row: stop the recording of the channel when there is one, otherwise record it until it is stopped. */
    private fun channelRow(context: Context, channel: GuideChannel, running: BackgroundRecordings.Recording?): Row {
        val app = context.applicationContext
        if (running != null) {
            val detail = if (running.endsAt > 0L) context.getString(R.string.recording_bg_until, time(context, running.endsAt))
            else context.getString(R.string.recording_bg_open)
            return Row(context.getString(R.string.record_stop_channel), detail) {
                RecordingService.stop(app, running.id)
                Toast.makeText(app, R.string.recording_stopped, Toast.LENGTH_SHORT).show()
            }
        }
        return Row(context.getString(R.string.record_now), context.getString(R.string.recording_bg_open)) {
            RecordingService.start(app, channel.url, channel.name, "", 0L)
            Toast.makeText(app, app.getString(R.string.record_toast_started, channel.name), Toast.LENGTH_SHORT).show()
        }
    }

    /** A show of the channel: the one on now is recorded from now to its end, a later one is scheduled (or unscheduled). */
    private fun showRow(context: Context, channel: GuideChannel, show: Programme, now: Long, channelRecording: Boolean): Row {
        val app = context.applicationContext
        if (show.start <= now) {
            if (channelRecording) {
                return Row(show.title, context.getString(R.string.record_row_recording, time(context, show.stop))) {}
            }
            return Row(show.title, context.getString(R.string.record_row_airing, time(context, show.stop))) {
                RecordingService.start(app, channel.url, channel.name, show.title, show.stop + RecordingSchedule.TAIL_MS)
                Toast.makeText(app, app.getString(R.string.record_toast_started, show.title), Toast.LENGTH_SHORT).show()
            }
        }
        val range = context.getString(R.string.record_row_range, dayAndTime(context, show.start), time(context, show.stop))
        val scheduled = RecordingSchedule.find(app, channel.url, show.start)
        if (scheduled != null) {
            return Row(show.title, context.getString(R.string.record_row_scheduled, range)) {
                RecordingSchedule.remove(app, scheduled.id)
                Toast.makeText(app, R.string.record_toast_cancelled, Toast.LENGTH_SHORT).show()
            }
        }
        return Row(show.title, range) {
            RecordingSchedule.add(app, channel.url, channel.name, show.title, show.start, show.stop)
            Toast.makeText(app, app.getString(R.string.record_toast_scheduled, show.title, dayAndTime(context, show.start)), Toast.LENGTH_LONG).show()
        }
    }

    private fun time(context: Context, millis: Long) = DateUtils.formatDateTime(context, millis, DateUtils.FORMAT_SHOW_TIME)

    private fun dayAndTime(context: Context, millis: Long) = DateUtils.formatDateTime(context, millis,
            DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY)
}
