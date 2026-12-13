package org.videolan.vlc.gui.guide

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.text.StaticLayout
import android.text.TextUtils
import android.text.format.DateUtils
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import org.videolan.vlc.guide.EpgGrid
import org.videolan.vlc.guide.Programme

/**
 * The row of a channel in the programme grid: its shows drawn as blocks along the hours. The row is as wide as the whole
 * grid and the screen around it scrolls it, so it only draws the blocks that are on screen ([setShown]). The title of a
 * block that begins behind the column of the channels slides along, so that it can still be read.
 * A tap on a block is passed to [onBlockClick], a long press on a block to [onBlockLongClick] and a long press on
 * the row where there is no block to [onRowLongClick]. The block of the show that is selected ([setSelected]) is highlighted.
 * A row without any show draws one block that says so ([emptyText]), so that every channel has its place in the grid.
 */
class EpgRowView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private var style: EpgStyle? = null
    private var window: EpgGrid.Window? = null
    private var blocks: List<EpgGrid.Block> = emptyList()
    private var scheduled: Set<Long> = emptySet()
    private var now = 0L

    /** The start of the selected show of this row, [NO_SELECTION] when the selected show is not in this row */
    private var selectedStart = NO_SELECTION

    /** What the block of a row without shows says */
    var emptyText: String = ""

    /** What of the row is on screen, in pixels from its left edge */
    private var shownLeft = 0f
    private var shownRight = Float.MAX_VALUE

    private val rect = RectF()

    /** The title of each block, laid out at the width of the block. Made when the block is first drawn. */
    private var titles: Array<StaticLayout?> = arrayOfNulls<StaticLayout>(0)

    /** The time of each block ("8:00 - 9:00 PM"). Made when the block is first drawn. */
    private var times: Array<String?> = arrayOfNulls<String>(0)

    /** A tap on a show */
    var onBlockClick: ((Programme) -> Unit)? = null

    /** A long press on a show, with where it is in the row (pixels from the left edge of the row) */
    var onBlockLongClick: ((Programme, Int) -> Unit)? = null

    /** A long press on the row where there is no show */
    var onRowLongClick: (() -> Unit)? = null

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val block = blockAt(e.x) ?: return false
            onBlockClick?.invoke(block.programme)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val block = blockAt(e.x)
            if (block == null) {
                onRowLongClick?.invoke()
            } else {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onBlockLongClick?.invoke(block.programme, e.x.toInt())
            }
        }
    })

    fun bind(style: EpgStyle, window: EpgGrid.Window, blocks: List<EpgGrid.Block>, scheduled: Set<Long>, now: Long) {
        this.style = style
        this.window = window
        this.blocks = blocks
        this.scheduled = scheduled
        this.now = now
        titles = arrayOfNulls<StaticLayout>(blocks.size)
        times = arrayOfNulls<String>(blocks.size)
        invalidate()
    }

    /** Highlights the block of the show that starts at [start], [NO_SELECTION] for none */
    fun setSelected(start: Long) {
        if (selectedStart == start) return
        selectedStart = start
        invalidate()
    }

    /** A minute went by: the show that is on and how far it is change */
    fun setNow(now: Long) {
        if (this.now == now) return
        this.now = now
        invalidate()
    }

    /** What of the row is on screen: the scroll position of the grid and the right edge of the screen, in pixels */
    fun setShown(left: Int, right: Int) {
        shownLeft = left.toFloat()
        shownRight = right.toFloat()
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = gestures.onTouchEvent(event) || super.onTouchEvent(event)

    /** How far from the left edge of the row a time is, in pixels */
    private fun leftOf(style: EpgStyle, window: EpgGrid.Window, time: Long): Float =
            style.headerPx + EpgGrid.offsetDp(window, time) * style.density

    private fun blockAt(x: Float): EpgGrid.Block? {
        val style = style ?: return null
        val window = window ?: return null
        for (block in blocks) {
            if (x >= leftOf(style, window, block.start) && x < leftOf(style, window, block.stop)) return block
        }
        return null
    }

    override fun onDraw(canvas: Canvas) {
        val style = style ?: return
        val window = window ?: return
        val top = style.blockInsetPx
        val bottom = height - style.blockInsetPx
        canvas.drawLine(0f, height - 0.5f, width.toFloat(), height - 0.5f, style.divider)
        if (blocks.isEmpty()) {
            drawEmpty(canvas, style)
            return
        }
        for (index in blocks.indices) {
            val block = blocks[index]
            val left = leftOf(style, window, block.start)
            val right = leftOf(style, window, block.stop)
            if (right < shownLeft || left > shownRight) continue
            rect.set(left + style.blockGapPx, top, right - style.blockGapPx, bottom)
            if (rect.width() <= 0f) continue
            val airing = EpgGrid.isAiring(block.programme, now)
            val selected = block.programme.start == selectedStart
            canvas.drawRoundRect(rect, style.cornerPx, style.cornerPx, if (selected) style.selectedFill else if (airing) style.airingFill else style.fill)
            if (airing) {
                // How far the show is: the bar ends where the line of "now" is
                val nowX = leftOf(style, window, now).coerceIn(rect.left, rect.right)
                canvas.drawRect(rect.left, rect.bottom - style.progressPx, nowX, rect.bottom, style.progress)
            }
            canvas.drawRoundRect(rect, style.cornerPx, style.cornerPx, if (selected) style.selectedOutline else if (airing) style.airingOutline else style.outline)
            drawTexts(canvas, style, index, block)
            if (block.programme.start in scheduled) {
                canvas.drawCircle(rect.right - style.dotPx * 2f, rect.top + style.dotPx * 2f, style.dotPx, style.scheduledDot)
            }
        }
    }

    /** The one block of a row without shows: it starts behind the column of the channels and ends at the edge of the screen */
    private fun drawEmpty(canvas: Canvas, style: EpgStyle) {
        val left = maxOf(shownLeft, 0f) + style.headerPx
        val right = minOf(shownRight, width.toFloat())
        rect.set(left + style.blockGapPx, style.blockInsetPx, right - style.blockGapPx, height - style.blockInsetPx)
        if (rect.width() <= 0f) return
        canvas.drawRoundRect(rect, style.cornerPx, style.cornerPx, style.fill)
        canvas.drawRoundRect(rect, style.cornerPx, style.cornerPx, style.outline)
        val room = rect.width() - 2f * style.padPx
        if (emptyText.isEmpty() || room <= 0f) return
        val text = TextUtils.ellipsize(emptyText, style.time, room, TextUtils.TruncateAt.END)
        val baseline = rect.centerY() - (style.time.ascent() + style.time.descent()) / 2f
        canvas.drawText(text, 0, text.length, rect.left + style.padPx, baseline, style.time)
    }

    /** The time and the title of a block, inside [rect] */
    private fun drawTexts(canvas: Canvas, style: EpgStyle, index: Int, block: EpgGrid.Block) {
        val pad = style.padPx
        val full = rect.width() - 2f * pad
        if (full < style.minTextPx / 3f) return
        // A block that begins behind the column of the channels: its text starts at the edge of that column, as far as the block goes on
        val maxShift = (rect.width() - style.minTextPx - 2f * pad).coerceAtLeast(0f)
        val shift = (shownLeft + style.headerPx - rect.left).coerceIn(0f, maxShift)
        val width = (full - shift).toInt()
        if (width <= 0) return
        val title = if (shift == 0f) cachedTitle(index, block, width, style) else makeTitle(block, width, style)
        val x = rect.left + pad + shift
        val y = rect.top + pad
        val time = TextUtils.ellipsize(cachedTime(index, block), style.time, width.toFloat(), TextUtils.TruncateAt.END)
        canvas.save()
        canvas.clipRect(rect)
        canvas.drawText(time, 0, time.length, x, y - style.time.ascent(), style.time)
        canvas.translate(x, y + style.timeLinePx)
        title.draw(canvas)
        canvas.restore()
    }

    private fun cachedTitle(index: Int, block: EpgGrid.Block, width: Int, style: EpgStyle): StaticLayout {
        val known = titles[index]
        if (known != null && known.width == width) return known
        val made = makeTitle(block, width, style)
        titles[index] = made
        return made
    }

    private fun makeTitle(block: EpgGrid.Block, width: Int, style: EpgStyle): StaticLayout {
        val text = block.programme.displayTitle
        return StaticLayout.Builder.obtain(text, 0, text.length, style.title, width)
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setEllipsizedWidth(width)
                .build()
    }

    private fun cachedTime(index: Int, block: EpgGrid.Block): String {
        val known = times[index]
        if (known != null) return known
        val made = DateUtils.formatDateRange(context, block.programme.start, block.programme.stop, DateUtils.FORMAT_SHOW_TIME)
        times[index] = made
        return made
    }

    companion object {
        /** For [setSelected]: no show of this row is selected */
        const val NO_SELECTION = Long.MIN_VALUE
    }
}
