/*
 * ************************************************************************
 *  ChapterScrubberView.kt
 * *************************************************************************
 * E-VLC: draws a tick mark on the seek bar of the video player at the start of every chapter of the video.
 *
 * The view lies exactly over the seek bar (the layout ties its four edges to it) and draws nothing else. It takes no touch:
 * the seek bar below it keeps all of them. A tick is at the place where the thumb of the seek bar is when the video is at the
 * start of that chapter: the thumb of a seek bar without padding moves over the whole width of the bar.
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

package org.videolan.vlc.gui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import org.videolan.tools.dp

class ChapterScrubberView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 255, 255, 255)
        style = Paint.Style.FILL
    }

    /** Where the ticks are, as a share of the length of the video */
    private var fractions = FloatArray(0)

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * @param offsets the start of every chapter, in milliseconds, the first one included
     * @param length the length of the video in milliseconds
     */
    fun setChapters(offsets: LongArray?, length: Long) {
        val updated = ticks(offsets, length)
        if (updated.contentEquals(fractions)) return
        fractions = updated
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (fractions.isEmpty()) return
        val span = (width - paddingLeft - paddingRight).toFloat()
        if (span <= 0f) return
        val half = TICK_WIDTH.dp / 2f
        val top = (height - TICK_HEIGHT.dp) / 2f
        val bottom = top + TICK_HEIGHT.dp
        for (fraction in fractions) {
            val x = paddingLeft + fraction * span
            canvas.drawRect(x - half, top, x + half, bottom, paint)
        }
    }

    companion object {
        /** In dp */
        private const val TICK_WIDTH = 2
        private const val TICK_HEIGHT = 10

        /** Two ticks closer than this share of the length are drawn as one */
        private const val MIN_GAP = 0.002f

        /**
         * The places of the ticks: one for the start of every chapter but the first, as a share of the length. A video with
         * a single chapter has none. Offsets that are not inside the video, and ticks that would lie on the previous one, are left out.
         */
        fun ticks(offsets: LongArray?, length: Long): FloatArray {
            if (offsets == null || offsets.size < 2 || length <= 0L) return FloatArray(0)
            val result = ArrayList<Float>(offsets.size)
            var last = 0f
            for (offset in offsets) {
                if (offset <= 0L || offset >= length) continue
                val fraction = offset.toFloat() / length.toFloat()
                if (fraction - last < MIN_GAP) continue
                result.add(fraction)
                last = fraction
            }
            return result.toFloatArray()
        }
    }
}
