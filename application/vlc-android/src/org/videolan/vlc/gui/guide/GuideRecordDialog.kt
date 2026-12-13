package org.videolan.vlc.gui.guide

import android.content.Context
import android.text.format.DateUtils
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.ListPopupWindow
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

    private class Choice(val label: String, val onClick: () -> Unit)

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
     * is on ([watch] opens it), and its summary from the internet ([summary]). Recording is in the menu of a long press
     * on the show ([showProgrammeMenu]).
     */
    fun showProgramme(context: Context, show: Programme, watch: () -> Unit, summary: () -> Unit) {
        val now = System.currentTimeMillis()
        val airing = show.start <= now && now < show.stop
        val range = context.getString(R.string.record_row_range, dayAndTime(context, show.start), time(context, show.stop))
        val description = show.description?.trim()
        val text = if (description.isNullOrEmpty()) context.getString(R.string.guide_programme_no_description) else description
        val message = StringBuilder(range)
        val episode = show.subTitle
        if (!episode.isNullOrEmpty()) message.append("\n").append(episode)
        message.append("\n\n").append(text)
        if (show.stop > now) message.append("\n\n").append(context.getString(R.string.guide_programme_hold_hint))
        val builder = AlertDialog.Builder(context)
                .setTitle(show.title)
                .setMessage(message.toString())
                .setNeutralButton(R.string.guide_programme_summary) { _, _ -> summary() }
                .setNegativeButton(R.string.close, null)
        if (airing) builder.setPositiveButton(R.string.guide_programme_watch) { _, _ -> watch() }
        builder.show()
    }

    /**
     * What a long press on a show offers, as a drop-down at the show: by when the show is, one that is on is recorded from
     * now to where it ends (where the next show begins on the ruler), one that is later is scheduled (or the schedule is
     * cancelled), and when the channel is already being recorded that recording can be stopped. The summary of the show
     * is always there. The drop-down opens under [anchor], [x] pixels from its left edge, and upward when there is not
     * enough room below it, so that it is never cut off ([ListPopupWindow] decides by the room on each side).
     * [guard] asks to trust the source of the guide first when that is needed (the summary does not need it).
     * @return the drop-down, so that the screen can close it
     */
    fun showProgrammeMenu(context: Context, anchor: View, x: Int, channel: GuideChannel, show: Programme,
                          guard: (() -> Unit) -> Unit, summary: () -> Unit): ListPopupWindow {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val running = BackgroundRecordings.forUri(channel.url)
        val airing = show.start <= now && now < show.stop
        val choices = ArrayList<Choice>()
        if (show.stop > now) {
            if (airing && running != null) {
                val stop = channelRow(context, channel, running)
                choices.add(Choice(stop.title) { guard { whenSetUp(context) { stop.onClick() } } })
            } else {
                val row = showRow(context, channel, show, now, false)
                val label = when {
                    airing -> context.getString(R.string.guide_menu_record_now, time(context, show.stop))
                    RecordingSchedule.find(app, channel.url, show.start) != null -> context.getString(R.string.guide_menu_unschedule)
                    else -> context.getString(R.string.guide_menu_schedule, dayAndTime(context, show.start), time(context, show.stop))
                }
                choices.add(Choice(label) { guard { whenSetUp(context) { row.onClick() } } })
            }
        }
        choices.add(Choice(context.getString(R.string.guide_programme_summary)) { summary() })
        val labels = choices.map { it.label }
        val popup = ListPopupWindow(context)
        popup.anchorView = anchor
        popup.horizontalOffset = x
        popup.width = menuWidth(context)
        popup.isModal = true
        popup.setAdapter(ArrayAdapter(context, android.R.layout.simple_list_item_1, labels))
        popup.setOnItemClickListener { _, _, position, _ ->
            popup.dismiss()
            choices[position].onClick()
        }
        popup.show()
        return popup
    }

    /** As wide as the longest label usually is, and never wider than the screen */
    private fun menuWidth(context: Context): Int {
        val metrics = context.resources.displayMetrics
        return (280 * metrics.density).toInt().coerceAtMost(metrics.widthPixels - (32 * metrics.density).toInt())
    }

    /** Recording is only available once the user chose, in the settings, where the recordings go */
    private fun whenSetUp(context: Context, action: () -> Unit) {
        if (RecordingSetup.isDone(context)) action() else RecordingSetup.showRequired(context)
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
