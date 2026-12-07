/*****************************************************************************
 * VisualEffects.kt
 *****************************************************************************
 * The four visualizations of the "visual" module of VLC (modules/visualization/visual/effects.c): spectrum,
 * spectrometer, scope and vuMeter, ported from C to Kotlin. VLC draws them in YUV pictures of 800 x 500 pixels, here
 * they are drawn on a Canvas of any size with the same algorithms, constants and colors.
 * Copyright (C) 2002-2009 VLC authors and VideoLAN, GPL version 2 or later like E-VLC.
 *
 * Differences with VLC: the sound comes from the capture API of Android, which gives one channel (a mix of the left and
 * the right one), so the scope draws one trace and the vuMeter one dial instead of two. The effects take the time into
 * account so that peaks and bars fall at the same speed whatever the frame rate is.
 *****************************************************************************/

package org.videolan.vlc.gui.visualizer

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** The sound given to an effect for one picture */
class VisualFrame {
    /** The latest [VisualFft.SIZE] samples (one channel) as the values of 16 bit samples */
    val samples = FloatArray(VisualFft.SIZE)

    /** The whole capture, between -1 and 1 (one channel) */
    var wave: FloatArray = FloatArray(VisualFft.SIZE)

    /** The highest absolute value of the capture, between 0 and 1 */
    var peak = 0f

    /** Time since the previous picture, counted in blocks of sound of VLC (about 23 ms each) */
    var steps = 1f
}

/** What the effects can be told, named after the options of the "visual" module of VLC */
class VisualOptions {
    /** visual-80-bands: 80 bands, else 20 */
    var bands80 = true

    /** visual-peaks: draw the peaks of the spectrum */
    var peaks = true

    /** effect-fft-window: the window applied to the samples before the FFT */
    var window = FftWindow.NONE
}

/** An effect that draws on a Canvas, once for every picture */
abstract class VisualEffect {
    abstract fun draw(canvas: Canvas, width: Int, height: Int, frame: VisualFrame, options: VisualOptions)
}

/** The effects that come with E-VLC, named as VLC names them in its "effect-list" option */
object VisualEffects {
    const val SPECTRUM = "spectrum"
    const val SPECTROMETER = "spectrometer"
    const val SCOPE = "scope"
    const val VU_METER = "vuMeter"

    /**
     * The Milkdrop presets that the user imported, drawn by libprojectM on an OpenGL surface (gui/visualizer/projectm/):
     * not an effect of this file and not in [BUILT_IN]. The screen offers it once there are presets to show.
     */
    const val MILKDROP = "milkdrop"

    val BUILT_IN = listOf(SPECTRUM, SPECTROMETER, SCOPE, VU_METER)

    fun create(id: String): VisualEffect = when (id) {
        SPECTROMETER -> SpectrometerEffect()
        SCOPE -> ScopeEffect()
        VU_METER -> VuMeterEffect()
        else -> SpectrumEffect()
    }
}

/** Colors as VLC makes them: its pictures are YUV, the effects write Y, U and V values */
object VisualColors {
    private fun channel(value: Double): Int = value.coerceIn(0.0, 255.0).toInt()

    /** The color of a YUV pixel (full range) */
    fun yuv(y: Int, u: Int, v: Int): Int = Color.rgb(
            channel(y + 1.402 * (v - 128)),
            channel(y - 0.344 * (u - 128) - 0.714 * (v - 128)),
            channel(y + 1.772 * (u - 128)))

    /** The color of the bars: Y at its maximum, U at 0 and a V that gives green at the bottom and orange at the top */
    fun bar(v: Int): Int = yuv(0xff, 0x00, v.coerceIn(0, 0xff))

    /** V of a bar of the spectrum at [line] pixels (line - 0x0f, between 0x10 and 0xff in VLC) */
    fun spectrumV(line: Float): Int {
        val v = line.toInt() - 0x0f
        return if (v > 0) min(v, 0xff) else 0x10
    }
}

/** The FFT of the latest samples, with the window chosen, for the effects that draw a spectrum */
class SpectrumAnalyser {
    private val fft = VisualFft()
    private val input = FloatArray(VisualFft.SIZE)
    private var windowType = FftWindow.NONE
    private var windowTable: FloatArray? = null

    /** The intensities of the first [VisualFft.SIZE] / 2 + 1 frequencies, see [VisualFft.perform] */
    val intensities = FloatArray(VisualFft.SIZE / 2 + 1)

    fun run(frame: VisualFrame, window: FftWindow) {
        if (window != windowType) {
            windowType = window
            windowTable = FftWindows.create(window, VisualFft.SIZE)
        }
        System.arraycopy(frame.samples, 0, input, 0, VisualFft.SIZE)
        val table = windowTable
        if (table != null) {
            for (i in 0 until VisualFft.SIZE) input[i] = input[i] * table[i]
        }
        fft.perform(input, intensities)
    }
}

/** The edges of the bands of the spectrum, in FFT bins (xscale1 and xscale2 of VLC) */
private val XSCALE_20 = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 11, 15, 20, 27,
        36, 47, 62, 82, 107, 141, 184, 255)

private val XSCALE_80 = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18,
        19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34,
        35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51,
        52, 53, 54, 55, 56, 57, 58, 59, 61, 63, 67, 72, 77, 82, 87, 93, 99, 105,
        110, 115, 121, 130, 141, 152, 163, 174, 185, 200, 255)

/** The size of the pictures of VLC, the unit the constants of the effects are given in */
private const val FRAME_WIDTH = 800
private const val FRAME_HEIGHT = 500

/** One step is the time between two blocks of sound in VLC, the speeds below are given in pixels per step */
private const val PEAK_SPEED = 1f

/**
 * spectrum: bars for 20 or 80 bands of frequencies, with peaks that fall slowly
 */
class SpectrumEffect : VisualEffect() {
    private val analyser = SpectrumAnalyser()
    private val scaled = IntArray(VisualFft.SIZE)
    private val peaks = FloatArray(80)
    private val previous = FloatArray(80)
    private val barPaint = Paint()
    private val peakPaint = Paint()
    private var gradientFor = 0

    override fun draw(canvas: Canvas, width: Int, height: Int, frame: VisualFrame, options: VisualOptions) {
        if (width <= 0 || height <= 0) return
        val bands = if (options.bands80) 80 else 20
        val xscale = if (options.bands80) XSCALE_80 else XSCALE_20

        analyser.run(frame, options.window)
        for (i in scaled.indices) {
            // scale the intensity between 0 and 65535
            scaled[i] = if (i < analyser.intensities.size) {
                (analyser.intensities[i] * 65535.0 / VisualFft.SCALING_VALUE).toInt().coerceIn(0, 65535)
            } else {
                0
            }
        }

        val sx = width / FRAME_WIDTH.toFloat()
        val sy = height / FRAME_HEIGHT.toFloat()
        updateGradient(height, sy)
        val bandWidth = FRAME_WIDTH / bands
        val start = (FRAME_WIDTH - bandWidth * bands) / 2

        for (i in 0 until bands) {
            // the maximum on one band
            var level = 0
            for (j in xscale[i] until xscale[i + 1]) {
                if (scaled[j] > level) level = scaled[j]
            }
            // the height of the bar, the offset makes it possible to display low values
            var bar = if (level != 0) min((ln(level + LOG_OFFSET) * 30.0).toInt(), 380).toFloat() else 0f

            if (bar > peaks[i]) {
                peaks[i] = bar
            } else if (peaks[i] > 0f) {
                peaks[i] = peaks[i] - PEAK_SPEED * frame.steps
                if (peaks[i] < bar) peaks[i] = bar
                if (peaks[i] < 0f) peaks[i] = 0f
            }

            // the bars go down slowly
            val fall = previous[i] - BAR_DECREASE_SPEED * frame.steps
            if (bar <= fall) bar = fall
            previous[i] = bar

            val left = (start + bandWidth * i) * sx
            val right = (start + bandWidth * i + bandWidth - 1) * sx

            if (peaks[i] > 0f && options.peaks) {
                if (peaks[i] >= FRAME_HEIGHT) peaks[i] = FRAME_HEIGHT - 2f
                val line = peaks[i]
                peakPaint.color = VisualColors.bar(VisualColors.spectrumV(line))
                canvas.drawRect(left, (FRAME_HEIGHT - line - 3f) * sy, right, (FRAME_HEIGHT - line) * sy, peakPaint)
            }

            if (bar > 0f) {
                val top = (FRAME_HEIGHT - min(bar, FRAME_HEIGHT.toFloat())) * sy
                canvas.drawRect(left, top, right, height.toFloat(), barPaint)
            }
        }
    }

    /** The colors of the bars depend on the height: the gradient is in the pixels of the view */
    private fun updateGradient(height: Int, sy: Float) {
        if (gradientFor == height) return
        gradientFor = height
        val bottom = height.toFloat()
        val top = bottom - 270f * sy
        barPaint.shader = LinearGradient(0f, bottom, 0f, top,
                intArrayOf(VisualColors.bar(0x10), VisualColors.bar(0x10), VisualColors.bar(0x80), VisualColors.bar(0xff)),
                floatArrayOf(0f, 31f / 270f, 143f / 270f, 1f), Shader.TileMode.CLAMP)
    }

    private companion object {
        const val LOG_OFFSET = 0.1
        const val BAR_DECREASE_SPEED = 5f
    }
}

/**
 * spectrometer: a ring of short bands around a circle, with peaks drawn as arcs around it
 */
class SpectrometerEffect : VisualEffect() {
    private val analyser = SpectrumAnalyser()
    private val peaks = FloatArray(80)
    private val lengths = IntArray(80)
    private val dots = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val arcs = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val box = RectF()

    override fun draw(canvas: Canvas, width: Int, height: Int, frame: VisualFrame, options: VisualOptions) {
        if (width <= 0 || height <= 0) return
        val bands = if (options.bands80) 80 else 20
        val xscale = if (options.bands80) XSCALE_80 else XSCALE_20

        analyser.run(frame, options.window)
        for (i in 0 until bands) {
            // the maximum on one band, in the units of VLC (the root of the intensity, divided by 256)
            var level = 0
            for (j in xscale[i] until xscale[i + 1]) {
                val value = sqrt(analyser.intensities[j].toDouble()).toInt() shr 8
                if (value > level) level = value
            }
            level = level shr 7 // remove some noise
            var length = 0
            if (level != 0) {
                val logy = ln(level.toDouble()).toInt()
                length = min((logy * Y_SCALE).toInt(), 150)
            }
            lengths[i] = length

            val target = (AMPLIFICATION * length).toFloat()
            if (target > peaks[i]) {
                peaks[i] = target
            } else if (peaks[i] > 0f) {
                peaks[i] = peaks[i] - PEAK_SPEED * frame.steps
                if (peaks[i] < target) peaks[i] = target
                if (peaks[i] < 0f) peaks[i] = 0f
            }
        }

        // the circle is as large as the smaller side of the view allows, like the 500 pixels of the picture of VLC
        val s = min(width, height) / FRAME_HEIGHT.toFloat()
        val cx = width / 2f
        val cy = height / 2f
        val total = bands * SECTIONS
        val bandSep = 360.0 / total
        val sectionSep = 360.0 / SECTIONS
        val bandAngles = max(floor(360.0 / total - SEPARATION).toInt(), 1)
        dots.strokeWidth = max(1.5f, s * 1.2f)
        arcs.strokeWidth = max(1.5f, s * PEAK_HEIGHT)

        for (section in 0 until SECTIONS) {
            for (i in 0 until bands) {
                val angle = (i + 1) * bandSep + sectionSep * (section + 1)
                val color = colorFor(lengths[i])

                // a peak: a line along a circle, 62 degrees wide (the angles of VLC turn counter clockwise)
                if (peaks[i] > 0f && options.peaks) {
                    val line = min(peaks[i], FRAME_HEIGHT - 2f)
                    val radius = (line + RADIUS) * s
                    box.set(cx - radius, cy - radius, cx + radius, cy + radius)
                    arcs.color = colorFor(line.toInt())
                    canvas.drawArc(box, (-(angle + PEAK_ARC)).toFloat(), PEAK_ARC.toFloat(), false, arcs)
                }

                // the base of the band, mostly makes a circle
                dots.color = color
                var rad = angle * PI / 180.0
                canvas.drawPoint(cx + (cos(rad) * RADIUS * s).toFloat(), cy - (sin(rad) * RADIUS * s).toFloat(), dots)

                // the band
                if (lengths[i] > 0) {
                    for (j in 0 until bandAngles) {
                        rad = (angle + j) * PI / 180.0
                        val dx = cos(rad).toFloat()
                        val dy = -sin(rad).toFloat()
                        val inner = (RADIUS + 1) * s
                        val outer = (RADIUS + lengths[i]) * s
                        canvas.drawLine(cx + dx * inner, cy + dy * inner, cx + dx * outer, cy + dy * outer, dots)
                    }
                }
            }
        }
    }

    /** VLC takes the V of a color from the length of the band: 4 * length - (color - 1) once it is above a threshold */
    private fun colorFor(length: Int): Int {
        val raw = 4 * length - 0x0f
        val v = when {
            raw <= 0 -> COLOR
            raw < 0xff -> max(4 * length - (COLOR - 1), COLOR)
            else -> 0xff
        }
        return VisualColors.bar(v)
    }

    private companion object {
        const val Y_SCALE = 3.60673760222 // log 256
        const val AMPLIFICATION = 8 // spect-amp
        const val SECTIONS = 3 // spect-sections
        const val RADIUS = 42 // spect-radius
        const val SEPARATION = 1 // spect-separ
        const val PEAK_HEIGHT = 1f // spect-peak-height
        const val PEAK_ARC = 62 // the angle of a peak: the width of a band and spect-peak-width (61)
        const val COLOR = 80 // spect-color, the V of the first color
    }
}

/**
 * scope: the shape of the sound wave
 */
class ScopeEffect : VisualEffect() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private var gradientFor = 0

    override fun draw(canvas: Canvas, width: Int, height: Int, frame: VisualFrame, options: VisualOptions) {
        if (width <= 0 || height <= 0) return
        if (gradientFor != width) {
            gradientFor = width
            // VLC draws the left channel in the first color and the right one in the second
            paint.shader = LinearGradient(0f, 0f, width.toFloat(), 0f,
                    VisualColors.yuv(0xbf, 0xff, 0x80), VisualColors.yuv(0x9f, 0x80, 0xdd), Shader.TileMode.CLAMP)
        }
        paint.strokeWidth = max(2f, width / 360f)

        val wave = frame.wave
        val centre = height / 2f
        val amplitude = height * 0.4f
        path.reset()
        if (wave.size < 2) {
            path.moveTo(0f, centre)
            path.lineTo(width.toFloat(), centre)
        } else {
            val last = wave.size - 1
            path.moveTo(0f, centre - wave[0] * amplitude)
            for (i in 1..last) {
                path.lineTo(i * width.toFloat() / last, centre - wave[i] * amplitude)
            }
        }
        canvas.drawPath(path, paint)
    }
}

/**
 * vuMeter: a dial with a hand that follows the level of the sound
 */
class VuMeterEffect : VisualEffect() {
    private var hand = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val box = RectF()

    override fun draw(canvas: Canvas, width: Int, height: Int, frame: VisualFrame, options: VisualOptions) {
        if (width <= 0 || height <= 0) return

        // the hand goes up with the level at once and down slowly
        val value = min(frame.peak * 256f, MAX_VALUE)
        val fall = hand - 6f * frame.steps
        hand = if (value > fall) value else fall

        // the dial of VLC is 300 pixels wide and 160 high: it is drawn as large as the view allows
        val s = min(width * 0.8f / 212f, height * 0.5f / 160f)
        val px = width / 2f
        val py = height / 2f + 75f * s

        // the scale, from green to red
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(2f, 2.5f * s)
        var teta = -QUARTER_PI
        while (teta <= QUARTER_PI) {
            val k = if (teta > GRAD_ANGLE_MIN) min(((teta - GRAD_ANGLE_MIN) / GRAD_INCR).toInt(), 30) * 5 else 0
            paint.color = VisualColors.yuv(0x45, 0x00, 0x4D + k)
            val sinT = sin(teta).toFloat()
            val cosT = cos(teta).toFloat()
            canvas.drawLine(px + 140f * s * sinT, py - 140f * s * cosT, px + 150f * s * sinT, py - 150f * s * cosT, paint)
            teta += 0.01
        }

        // the hand
        val angle = hand / 200f - QUARTER_PI.toFloat()
        paint.color = VisualColors.yuv(0xAD, 0xFC, 0xAC)
        paint.strokeWidth = max(2f, 2f * s)
        canvas.drawLine(px, py, px + 150f * s * sin(angle), py - 150f * s * cos(angle), paint)

        // the base of the hand
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        box.set(px - 10f * s, py - 10f * s, px + 10f * s, py + 10f * s)
        canvas.drawArc(box, 180f, 180f, true, paint)
    }

    private companion object {
        const val QUARTER_PI = PI / 4
        const val MAX_VALUE = 314.15927f // 200 * PI / 2, the highest position of the hand
        const val GRAD_ANGLE_MIN = 0.2
        const val GRAD_INCR = 0.01
    }
}
