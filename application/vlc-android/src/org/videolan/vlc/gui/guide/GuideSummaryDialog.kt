package org.videolan.vlc.gui.guide

import android.content.Context
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.videolan.vlc.R
import org.videolan.vlc.guide.Programme
import org.videolan.vlc.guide.ProgrammeLookup

/**
 * The summary of a show of the guide. It is looked up on the internet ([ProgrammeLookup]) only when the user asks for
 * it, and shown in the dialog when it arrives. Closing the dialog gives up the lookup.
 */
object GuideSummaryDialog {

    fun show(context: Context, scope: CoroutineScope, show: Programme) {
        val dialog = AlertDialog.Builder(context)
                .setTitle(show.title)
                .setMessage(R.string.guide_summary_looking)
                .setNegativeButton(R.string.close, null)
                .show()
        val job = scope.launch {
            val answer = ProgrammeLookup.find(show)
            if (dialog.isShowing) dialog.setMessage(message(context, show, answer))
        }
        dialog.setOnDismissListener { job.cancel() }
    }

    private fun message(context: Context, show: Programme, answer: ProgrammeLookup.Answer): String = when (answer) {
        is ProgrammeLookup.Answer.Found -> found(context, answer.summary)
        is ProgrammeLookup.Answer.NotFound -> withGuideText(context, R.string.guide_summary_not_found, show)
        is ProgrammeLookup.Answer.Unavailable -> withGuideText(context, R.string.guide_summary_unavailable, show)
    }

    /** Nothing came from the internet: what the guide itself says about the show, when it says anything */
    private fun withGuideText(context: Context, reason: Int, show: Programme): String {
        val text = StringBuilder(context.getString(reason))
        val description = show.description?.trim()
        if (!description.isNullOrEmpty()) {
            text.append("\n\n").append(context.getString(R.string.guide_summary_guide_says)).append("\n").append(description)
        }
        return text.toString()
    }

    private fun found(context: Context, summary: ProgrammeLookup.Summary): String {
        val text = StringBuilder()
        val year = summary.year
        if (year.isNullOrEmpty()) text.append(summary.series)
        else text.append(context.getString(R.string.guide_summary_series_year, summary.series, year))
        val episode = episodeLine(context, summary)
        text.append("\n").append(episode ?: context.getString(R.string.guide_summary_no_episode))
        val aired = summary.airDate
        if (aired != null) text.append("\n").append(context.getString(R.string.guide_summary_aired, aired))
        val body = summary.text
        if (body != null) {
            text.append("\n\n")
            if (summary.ofSeries) text.append(context.getString(R.string.guide_summary_about_series)).append("\n")
            text.append(body)
        }
        text.append("\n\n").append(context.getString(R.string.guide_summary_source))
        return text.toString()
    }

    private fun episodeLine(context: Context, summary: ProgrammeLookup.Summary): String? {
        val season = summary.season
        val number = summary.number
        val name = summary.episode
        return when {
            season != null && number != null && name != null -> context.getString(R.string.guide_summary_episode_full, season, number, name)
            season != null && number != null -> context.getString(R.string.guide_summary_episode_numbered, season, number)
            name != null -> context.getString(R.string.guide_summary_episode_named, name)
            else -> null
        }
    }
}
