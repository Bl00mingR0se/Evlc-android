/*
 * ************************************************************************
 *  ChapterSkipDelegate.kt
 * *************************************************************************
 * E-VLC: the chapter ticks on the seek bar of the video player, and a button (or, if the settings say so, an automatic jump)
 * to skip a chapter that is an intro, an opening or the credits.
 *
 * What a chapter is comes from the video file: its list of chapters with their names. The delegate reads the list when the
 * length of the video is known, gives the starts to the [ChapterScrubberView] of the seek bar, and, for every progress of the
 * playback, finds the chapter that is playing. A chapter whose NAME says that it is an intro, an opening or the credits
 * (see [ChapterSkipRules]) gets the button "Skip intro" or "Skip credits", which jumps to the next chapter (or, after the
 * last chapter, to the next video of the queue if there is one). A video whose chapters have no such names, or no chapters,
 * gets no button: nothing is guessed from the time.
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 * **************************************************************************
 */

package org.videolan.vlc.gui.video

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.Observer
import org.videolan.tools.KEY_CHAPTER_AUTO_SKIP
import org.videolan.tools.KEY_CHAPTER_SKIP_BUTTON
import org.videolan.tools.dp
import org.videolan.vlc.PlaybackService
import org.videolan.vlc.R
import org.videolan.vlc.gui.view.ChapterScrubberView
import org.videolan.vlc.media.Progress

/**
 * Which chapters can be skipped, judged by their names. Words are looked for, not letters: "Operation" is not "OP".
 */
object ChapterSkipRules {
    const val KIND_NONE = 0
    const val KIND_INTRO = 1
    const val KIND_CREDITS = 2

    /** Both kinds of word are in the name, as in "Opening Credits" */
    const val KIND_BOTH = 3

    /** A name with one of these words is a piece of the story ("Opening Scene", "Post-Credits Scene", "Opening Remarks"), not the intro or the credits */
    private val contentWords = setOf("scene", "scenes", "shot", "shots", "remarks", "statement", "statements", "ceremony", "speech",
            "argument", "arguments", "monologue", "act", "night")
    private val introWords = setOf("intro", "introduction", "opening", "recap")
    private val introPhrases = listOf("title sequence", "main title", "main titles", "theme song", "previously on")
    private val creditsWords = setOf("credits", "outro", "ending")
    private val creditsPhrases = listOf("end titles", "end title")

    /** The usual names of the opening and the ending of an anime, when they are the whole name: OP, OP1, OP 2, ED, ED2, NCOP, NCED */
    private val shortIntro = Regex("^(nc)?op ?[0-9]*$")
    private val shortCredits = Regex("^(nc)?ed ?[0-9]*$")
    private val notAWord = Regex("[^a-z0-9]+")

    fun kind(title: String?): Int {
        if (title.isNullOrBlank()) return KIND_NONE
        val words = title.lowercase().split(notAWord).filter { it.isNotEmpty() }
        if (words.isEmpty()) return KIND_NONE
        if (words.any { it in contentWords }) return KIND_NONE
        val text = words.joinToString(" ")
        val padded = " $text "
        val intro = shortIntro.matches(text) || words.any { it in introWords } || introPhrases.any { padded.contains(" $it ") }
        val credits = shortCredits.matches(text) || words.any { it in creditsWords } || creditsPhrases.any { padded.contains(" $it ") }
        return when {
            intro && credits -> KIND_BOTH
            intro -> KIND_INTRO
            credits -> KIND_CREDITS
            else -> KIND_NONE
        }
    }
}

/**
 * @property player the video player the delegate belongs to
 */
class ChapterSkipDelegate(private val player: VideoPlayerActivity) {

    /** A chapter of the video: where it starts and what its name says it is (a [ChapterSkipRules] kind) */
    private class Entry(val start: Long, val kind: Int)

    private var entries: List<Entry> = emptyList()
    private var starts = LongArray(0)
    private var mediaKey: String? = null

    /** The length of the video the scrubber was given */
    private var knownLength = 0L

    /** The chapters of a video are there a moment after it starts: asked again a few times, then left alone until the next start */
    private var attempts = 0
    private var lastAttempt = 0L

    /** The chapter that was playing at the last progress, -1 if none */
    private var current = -1

    /** The chapters that were skipped automatically in this video: each one only once, so that going back into it is possible */
    private val autoSkipped = HashSet<Int>()

    private var button: TextView? = null
    private var scrubber: ChapterScrubberView? = null
    private var observed: PlaybackService? = null

    private val progressObserver = Observer<Progress> { onProgress(it.time, it.length) }

    /** Starts to follow the playback of the service */
    fun attach(service: PlaybackService) {
        if (observed === service) return
        detach()
        observed = service
        service.playlistManager.player.progress.observe(player, progressObserver)
        reload()
    }

    fun detach() {
        observed?.playlistManager?.player?.progress?.removeObserver(progressObserver)
        observed = null
        clear()
    }

    /** The video is going to change: what was known about its chapters is not true any more */
    fun clear() {
        entries = emptyList()
        starts = LongArray(0)
        current = -1
        knownLength = 0L
        autoSkipped.clear()
        scrubber?.setChapters(null, 0L)
        hideButton()
    }

    /** The seek bar of the player is there (it is made when the overlay is shown for the first time) */
    fun attachScrubber(view: ChapterScrubberView?) {
        scrubber = view
        view?.setChapters(starts, knownLength)
    }

    /** Reads the chapters of the video that is playing: to call when it starts playing */
    fun reload() {
        val service = observed ?: return
        attempts = 0
        load(service)
    }

    private fun load(service: PlaybackService) {
        val key = service.currentMediaWrapper?.uri?.toString()
        if (key != mediaKey) {
            mediaKey = key
            autoSkipped.clear()
            current = -1
        }
        val chapters = try {
            service.getChapters(-1)
        } catch (e: Exception) {
            null
        }
        if (chapters == null || chapters.size < 2) {
            clear()
            return
        }
        entries = chapters.map { Entry(it.timeOffset, ChapterSkipRules.kind(it.name)) }
        starts = LongArray(chapters.size) { chapters[it].timeOffset }
        knownLength = 0L
    }

    fun release() {
        detach()
        (button?.parent as? ViewGroup)?.removeView(button)
        button = null
        scrubber = null
    }

    private fun onProgress(time: Long, length: Long) {
        val service = observed ?: return
        if (entries.isEmpty()) {
            val now = SystemClock.elapsedRealtime()
            if (attempts < MAX_ATTEMPTS && now - lastAttempt >= RETRY_MS) {
                attempts++
                lastAttempt = now
                load(service)
            }
            if (entries.isEmpty()) {
                hideButton()
                return
            }
        }
        val list = entries
        if (length != knownLength) {
            knownLength = length
            scrubber?.setChapters(starts, length)
        }
        var index = -1
        for (i in list.indices) {
            if (list[i].start <= time) index = i else break
        }
        val entry = list.getOrNull(index)
        // there has to be somewhere to go: the next chapter, or after the last one the next video of the queue
        val skippable = entry != null && entry.kind != ChapterSkipRules.KIND_NONE && (index + 1 < list.size || service.hasNext())
        if (index != current) {
            current = index
            if (skippable && entry != null && player.settings.getBoolean(KEY_CHAPTER_AUTO_SKIP, false) && autoSkipped.add(index)) {
                skip(service, index, entry, true)
                return
            }
        }
        if (skippable && entry != null && player.settings.getBoolean(KEY_CHAPTER_SKIP_BUTTON, true) && !player.isInPictureInPictureMode)
            showButton(isIntro(entry, length))
        else
            hideButton()
    }

    /** Whether the chapter is an intro (the label says "intro") and not the credits: the words decide, and where the chapter is if they say both */
    private fun isIntro(entry: Entry, length: Long): Boolean = when (entry.kind) {
        ChapterSkipRules.KIND_INTRO -> true
        ChapterSkipRules.KIND_CREDITS -> false
        else -> entry.start < length / 2
    }

    private fun skip(service: PlaybackService, index: Int, entry: Entry, automatic: Boolean) {
        hideButton()
        val intro = isIntro(entry, knownLength)
        if (index + 1 < entries.size) service.chapterIdx = index + 1
        else if (service.hasNext()) service.next()
        else return
        if (automatic) player.overlayDelegate.showInfo(if (intro) R.string.chapter_skipped_intro else R.string.chapter_skipped_credits, 1500)
    }

    private fun showButton(intro: Boolean) {
        val view = button ?: createButton() ?: return
        view.setText(if (intro) R.string.chapter_skip_intro else R.string.chapter_skip_credits)
        if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
    }

    private fun hideButton() {
        val view = button ?: return
        if (view.visibility != View.GONE) view.visibility = View.GONE
    }

    private fun createButton(): TextView? {
        val root = player.rootView as? ViewGroup ?: return null
        val view = TextView(player)
        view.setTextColor(Color.WHITE)
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        view.gravity = Gravity.CENTER
        view.setPadding(16.dp, 10.dp, 16.dp, 10.dp)
        val background = GradientDrawable()
        background.shape = GradientDrawable.RECTANGLE
        background.cornerRadius = 8.dp.toFloat()
        background.setColor(Color.argb(204, 0, 0, 0))
        background.setStroke(1.dp, Color.argb(153, 255, 255, 255))
        view.background = background
        view.isClickable = true
        view.isFocusable = true
        view.visibility = View.GONE
        view.setOnClickListener { onButtonClick() }
        val params = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END)
        // above the controls of the player, which take the lower 130dp, so that it is not hidden by them
        params.marginEnd = 32.dp
        params.bottomMargin = 150.dp
        root.addView(view, params)
        button = view
        return view
    }

    private fun onButtonClick() {
        val service = observed ?: return
        val entry = entries.getOrNull(current) ?: return
        skip(service, current, entry, false)
    }

    companion object {
        private const val MAX_ATTEMPTS = 8
        private const val RETRY_MS = 1500L
    }
}
