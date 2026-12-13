package org.videolan.vlc.gui.guide

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.text.TextPaint
import android.util.TypedValue
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import org.videolan.vlc.R

/** The sizes and colours of the programme grid of the guide, read once from the theme of the screen (light or dark). */
class EpgStyle(context: Context) {

    val density = context.resources.displayMetrics.density

    /** How wide the column with the channels is. The hours of a row and of the ruler start after it. */
    val headerPx = (HEADER_DP * density).toInt()

    val blockInsetPx = 2f * density
    val blockGapPx = 1f * density
    val cornerPx = 6f * density
    val padPx = 6f * density
    val progressPx = 3f * density
    val dotPx = 4f * density

    /** A title that the edge of the screen pushed along keeps at least this much room */
    val minTextPx = 48f * density

    private val primary = themeColor(context, R.attr.colorPrimary, Color.GRAY)
    private val titleColor = themeColor(context, R.attr.list_title, Color.BLACK)
    private val subtitleColor = themeColor(context, R.attr.list_subtitle, Color.GRAY)

    val fill = fillPaint(themeColor(context, R.attr.background_default_darker, Color.LTGRAY))
    val airingFill = fillPaint(ColorUtils.setAlphaComponent(primary, 70))

    /** The show that is selected: stronger than the one that is on now */
    val selectedFill = fillPaint(ColorUtils.setAlphaComponent(primary, 150))
    val progress = fillPaint(primary)
    val background = fillPaint(themeColor(context, R.attr.background_default, Color.WHITE))
    val scheduledDot = fillPaint(ContextCompat.getColor(context, R.color.red))
    val outline = strokePaint(ColorUtils.setAlphaComponent(subtitleColor, 90), 1f * density)
    val airingOutline = strokePaint(primary, 1.5f * density)
    val selectedOutline = strokePaint(primary, 2.5f * density)
    val divider = strokePaint(ColorUtils.setAlphaComponent(subtitleColor, 60), 1f * density)
    val title = textPaint(titleColor, spToPx(context, 12f), true)
    val time = textPaint(subtitleColor, spToPx(context, 11f), false)

    /** The height of the line with the time of a show */
    val timeLinePx = time.descent() - time.ascent() + 2f * density

    private fun spToPx(context: Context, size: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, context.resources.displayMetrics)

    private fun fillPaint(color: Int): Paint {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.style = Paint.Style.FILL
        paint.color = color
        return paint
    }

    private fun strokePaint(color: Int, width: Float): Paint {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.color = color
        return paint
    }

    private fun textPaint(color: Int, size: Float, bold: Boolean): TextPaint {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        paint.color = color
        paint.textSize = size
        paint.isFakeBoldText = bold
        return paint
    }

    companion object {
        /** The width of the column with the channels, in dp */
        const val HEADER_DP = 120f
    }
}

/** The colour that the theme of [context] gives to [attr]; [fallback] when the theme has none */
internal fun themeColor(context: Context, attr: Int, fallback: Int): Int {
    val value = TypedValue()
    if (!context.theme.resolveAttribute(attr, value, true)) return fallback
    return if (value.resourceId != 0) ContextCompat.getColor(context, value.resourceId) else value.data
}
