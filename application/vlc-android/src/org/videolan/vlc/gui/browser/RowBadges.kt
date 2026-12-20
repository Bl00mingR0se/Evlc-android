/*
 * ************************************************************************
 *  RowBadges.kt
 * *************************************************************************
 * E-VLC: what the row of a file in the file browser adds after its description: the little pill shaped tags of
 * [StreamBadges] and, for the file that was played last, the tag "Last played".
 *
 * The tags are drawn inside the text of the description line (a span for each one), so the layout of the row does not change:
 * a row without tags is exactly what it was.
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

package org.videolan.vlc.gui.browser

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ReplacementSpan
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import org.videolan.vlc.R

/**
 * @param lastPlayed the row is the one of the file that was played last
 * @param labels the tags of [StreamBadges] of the file
 */
class RowBadges(val lastPlayed: Boolean, val labels: List<String>) {

    /** The description with the tags after it: the description keeps its own spans, each tag is one more */
    fun decorate(context: Context, base: CharSequence?): CharSequence {
        val out = SpannableStringBuilder()
        if (!base.isNullOrEmpty()) out.append(base)
        val density = context.resources.displayMetrics.density
        if (lastPlayed) addPill(out, context.getString(R.string.last_played_badge), MaterialColors.getColor(context, R.attr.colorPrimary, ContextCompat.getColor(context, R.color.orange500)), density)
        for (label in labels) addPill(out, label, 0, density)
        return out
    }

    private fun addPill(out: SpannableStringBuilder, label: String, accent: Int, density: Float) {
        if (out.isNotEmpty()) out.append("  ")
        val start = out.length
        out.append(label)
        out.setSpan(PillSpan(accent, density), start, out.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    companion object {
        /** The badges of a row, or null when the row has none */
        fun of(lastPlayed: Boolean, labels: List<String>): RowBadges? = if (!lastPlayed && labels.isEmpty()) null else RowBadges(lastPlayed, labels)
    }
}

/**
 * One tag: the text a little smaller than the line, on a rounded background of its own colour at a low opacity.
 * With [accent] 0 the colour is the one of the text of the line, so the tag follows the theme (light, dark, black).
 */
private class PillSpan(private val accent: Int, private val density: Float) : ReplacementSpan() {

    private val rect = RectF()

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (text == null) return 0
        val size = paint.textSize
        paint.textSize = size * TEXT_SCALE
        val width = paint.measureText(text, start, end)
        paint.textSize = size
        return Math.round(width + 2 * PAD_H * density + GAP * density)
    }

    override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        if (text == null) return
        val size = paint.textSize
        val color = paint.color
        // The tag is centered on the line, not on the baseline
        val lineMiddle = y + (paint.ascent() + paint.descent()) / 2f
        paint.textSize = size * TEXT_SCALE
        val width = paint.measureText(text, start, end)
        val half = (paint.descent() - paint.ascent()) / 2f + PAD_V * density
        val baseline = lineMiddle - (paint.ascent() + paint.descent()) / 2f
        val tagColor = if (accent != 0) accent else color
        rect.set(x, lineMiddle - half, x + width + 2 * PAD_H * density, lineMiddle + half)
        paint.color = ColorUtils.setAlphaComponent(tagColor, FILL_ALPHA)
        canvas.drawRoundRect(rect, half, half, paint)
        paint.color = tagColor
        canvas.drawText(text, start, end, x + PAD_H * density, baseline, paint)
        paint.color = color
        paint.textSize = size
    }

    private companion object {
        const val TEXT_SCALE = 0.85f
        /** In dp */
        const val PAD_H = 5f
        const val PAD_V = 0.5f
        const val GAP = 2f
        const val FILL_ALPHA = 0x38
    }
}
