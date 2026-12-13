package org.videolan.vlc.gui.guide

import android.content.Context
import android.graphics.Canvas
import android.text.TextUtils
import android.text.format.DateUtils
import android.util.AttributeSet
import android.view.View
import org.videolan.vlc.guide.EpgGrid
import java.util.TimeZone

/**
 * The hours above the programme grid: a mark and a time every half hour. The first half hour of a new day says which
 * day it is. The date of the first hour stays at the left edge, over the first hours, while the grid scrolls.
 */
class EpgRulerView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private var style: EpgStyle? = null
    private var window: EpgGrid.Window? = null
    private var ticks: List<Long> = emptyList()
    private var labels: List<String> = emptyList()
    private var date = ""
    private var pinnedLeft = 0

    fun bind(style: EpgStyle, window: EpgGrid.Window) {
        this.style = style
        this.window = window
        val zone = TimeZone.getDefault()
        val times = EpgGrid.ticks(window)
        val texts = ArrayList<String>(times.size)
        var previousDay = Long.MIN_VALUE
        for (time in times) {
            val day = EpgGrid.dayOf(time, zone.getOffset(time).toLong())
            var flags = DateUtils.FORMAT_SHOW_TIME
            if (previousDay != Long.MIN_VALUE && day != previousDay) {
                flags = flags or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY
            }
            previousDay = day
            texts.add(DateUtils.formatDateTime(context, time, flags))
        }
        ticks = times
        labels = texts
        date = DateUtils.formatDateTime(context, window.opening,
                DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL)
        invalidate()
    }

    /** The grid scrolled: [left] is how far, in pixels */
    fun scrolledTo(left: Int) {
        if (pinnedLeft == left) return
        pinnedLeft = left
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val style = style ?: return
        val window = window ?: return
        val pad = style.padPx
        val baseline = height / 2f - (style.time.ascent() + style.time.descent()) / 2f
        canvas.drawLine(0f, height - 0.5f, width.toFloat(), height - 0.5f, style.divider)
        for (index in ticks.indices) {
            val x = style.headerPx + EpgGrid.offsetDp(window, ticks[index]) * style.density
            canvas.drawLine(x, height * 0.4f, x, height.toFloat(), style.divider)
            canvas.drawText(labels[index], x + pad, baseline, style.time)
        }
        // The date, pinned to the left edge over the first hours
        val left = pinnedLeft.toFloat()
        canvas.drawRect(left, 0f, left + style.headerPx, height.toFloat(), style.background)
        val text = TextUtils.ellipsize(date, style.time, style.headerPx - 2f * pad, TextUtils.TruncateAt.END)
        canvas.drawText(text, 0, text.length, left + pad, baseline, style.time)
    }
}
