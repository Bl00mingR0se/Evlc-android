/*
 * E-VLC
 *
 *  This program is free software; you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation; either version 2 of the License, or
 *  (at your option) any later version.
 */

package org.videolan.vlc.gui.video

import android.text.format.DateUtils
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.videolan.vlc.R
import org.videolan.vlc.guide.EpgGrid
import org.videolan.vlc.guide.GuideRepository

/**
 * The strip under the title in the overlay of the video player: for a channel that was started from the guide, what is on
 * now with a bar for how far it is, and what is next. The programmes come from the guides that were opened since the app
 * started ([GuideRepository.nowAndNextForUrl]); a stream that is not a channel of one of them gets no strip.
 * The strip moves on by itself at the minute that a show ends, the stream is not reloaded.
 *
 * @property player the video player the delegate belongs to
 */
class GuideInfoDelegate(private val player: VideoPlayerActivity) {

    private var box: View? = null
    private var text: TextView? = null
    private var bar: ProgressBar? = null
    private var ticker: Job? = null

    /** The views of the strip are there (the right part of the overlay is made when the overlay is shown for the first time) */
    fun attachViews(box: View?, text: TextView?, bar: ProgressBar?) {
        this.box = box
        this.text = text
        this.bar = bar
        update()
    }

    /** Follows the clock while the player is on screen: the strip is made again at every minute */
    fun start() {
        if (ticker != null) return
        ticker = player.lifecycleScope.launch {
            player.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    update()
                    delay(EpgGrid.untilNextMinute(System.currentTimeMillis()))
                }
            }
        }
    }

    fun stop() {
        ticker?.cancel()
        ticker = null
    }

    fun release() {
        stop()
        box = null
        text = null
        bar = null
    }

    /** Shows what is on and what is next on the channel that plays, or hides the strip when the stream is not a channel of an open guide */
    fun update() {
        val box = box ?: return
        val text = text ?: return
        val bar = bar
        val url = player.service?.currentMediaWrapper?.uri?.toString()
        val now = System.currentTimeMillis()
        val shows = if (url == null) null else GuideRepository.nowAndNextForUrl(url, now)
        val current = shows?.first
        val next = shows?.second
        if (current == null && next == null) {
            box.visibility = View.GONE
            return
        }
        val lines = ArrayList<String>()
        if (current != null) lines.add(player.getString(R.string.guide_now_line, current.displayTitle, time(current.stop)))
        if (next != null) lines.add(player.getString(R.string.guide_next_line, next.displayTitle, time(next.start)))
        text.text = lines.joinToString("\n")
        if (bar != null) {
            if (current != null) {
                bar.progress = EpgGrid.progress(current, now)
                bar.visibility = View.VISIBLE
            } else {
                bar.visibility = View.GONE
            }
        }
        box.visibility = View.VISIBLE
    }

    private fun time(millis: Long) = DateUtils.formatDateTime(player, millis, DateUtils.FORMAT_SHOW_TIME)
}
