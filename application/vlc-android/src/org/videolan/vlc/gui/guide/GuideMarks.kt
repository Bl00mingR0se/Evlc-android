package org.videolan.vlc.gui.guide

import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.videolan.vlc.R
import org.videolan.vlc.guide.GuideChannel
import org.videolan.vlc.recording.BackgroundRecordings
import org.videolan.vlc.recording.RecordingSchedule

/** The small mark of a channel in the guide (the list and the grid): "REC" while it is being recorded, "Scheduled" when a show of it is going to be. */
internal object GuideMarks {

    fun show(mark: TextView, channel: GuideChannel) {
        val context = mark.context
        when {
            BackgroundRecordings.forUri(channel.url) != null -> {
                mark.text = context.getString(R.string.recording_indicator)
                val size = (14 * context.resources.displayMetrics.density).toInt()
                val dot = ContextCompat.getDrawable(context, R.drawable.ic_record)?.mutate()
                dot?.setBounds(0, 0, size, size)
                mark.setCompoundDrawablesRelative(dot, null, null, null)
                mark.visibility = View.VISIBLE
            }
            RecordingSchedule.isScheduled(context.applicationContext, channel.url) -> {
                mark.text = context.getString(R.string.guide_marker_scheduled)
                mark.setCompoundDrawablesRelative(null, null, null, null)
                mark.visibility = View.VISIBLE
            }
            else -> mark.visibility = View.GONE
        }
    }
}
