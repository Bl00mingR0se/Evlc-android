package org.videolan.vlc.gui.visualizer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs

/**
 * Draws one of the visualizations, as fast as the screen refreshes, from the sound an [AudioCapture] reads.
 * Without a capture (or without sound) the effects get silence and let their bars fall.
 */
class VisualizerView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** The effect drawn */
    var effect: VisualEffect = SpectrumEffect()
        set(value) {
            field = value
            invalidate()
        }

    /** The settings of the effects, a change is seen on the next picture */
    val options = VisualOptions()

    /** Where the sound comes from, null for silence */
    var capture: AudioCapture? = null

    private val frame = VisualFrame()
    private val silence = FloatArray(VisualFft.SIZE)
    private var lastPicture = 0L
    private var animating = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animating = true
        lastPicture = 0L
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        animating = false
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val now = System.nanoTime()
        val elapsed = if (lastPicture == 0L) FIRST_PICTURE else (now - lastPicture) / 1_000_000_000f
        lastPicture = now
        frame.steps = (elapsed * STEPS_PER_SECOND).coerceIn(0.25f, 8f)
        loadSound()
        effect.draw(canvas, width, height, frame, options)
        if (animating) postInvalidateOnAnimation()
    }

    /** Puts the latest sound in the frame given to the effects */
    private fun loadSound() {
        val data = capture?.read()
        if (data == null || data.size < VisualFft.SIZE) {
            java.util.Arrays.fill(frame.samples, 0f)
            frame.wave = silence
            frame.peak = 0f
            return
        }
        // the effects of VLC work on a block of 512 samples, the latest ones
        val offset = data.size - VisualFft.SIZE
        for (i in 0 until VisualFft.SIZE) {
            frame.samples[i] = (((data[offset + i].toInt() and 0xFF) - 128) * 256).toFloat()
        }
        var wave = frame.wave
        if (wave === silence || wave.size != data.size) wave = FloatArray(data.size)
        var peak = 0f
        for (i in data.indices) {
            val value = ((data[i].toInt() and 0xFF) - 128) / 128f
            wave[i] = value
            if (abs(value) > peak) peak = abs(value)
        }
        frame.wave = wave
        frame.peak = peak
    }

    private companion object {
        /** About the number of blocks of sound VLC hands to its effects every second (1024 samples at 44.1 kHz) */
        const val STEPS_PER_SECOND = 43f

        /** The time assumed for the first picture, in seconds */
        const val FIRST_PICTURE = 0.016f
    }
}
