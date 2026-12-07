/*****************************************************************************
 * VisualFft.kt
 *****************************************************************************
 * Kotlin port of modules/visualization/visual/fft.c and window.c of VLC (the FFT comes from XMMS).
 * Copyright (C) VLC authors and VideoLAN, Richard Boulton, Ralph Loader, Ronald Wright.
 * Both VLC files are GPL version 2 or later, like E-VLC.
 *****************************************************************************/

package org.videolan.vlc.gui.visualizer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Iterative FFT of [SIZE] samples, the one the "visual" module of VLC uses for its spectrum and spectrometer effects.
 */
class VisualFft {
    private val real = FloatArray(SIZE)
    private val imag = FloatArray(SIZE)
    private val bitReverse = IntArray(SIZE)
    private val sinTable = FloatArray(SIZE / 2)
    private val costable = FloatArray(SIZE / 2)

    init {
        for (i in 0 until SIZE) bitReverse[i] = reverseBits(i)
        for (i in 0 until SIZE / 2) {
            val j = 2.0 * PI * i / SIZE
            costable[i] = cos(j).toFloat()
            sinTable[i] = sin(j).toFloat()
        }
    }

    /**
     * Takes [SIZE] samples in the range of a 16 bit sample and gives the intensity of the first [SIZE] / 2 + 1 frequencies,
     * from 0 up to ((SIZE / 2) * 32768) squared.
     *
     * @param input the samples, [SIZE] of them
     * @param output receives the intensities, [SIZE] / 2 + 1 values at least
     */
    fun perform(input: FloatArray, output: FloatArray) {
        for (i in 0 until SIZE) {
            real[i] = input[bitReverse[i]]
            imag[i] = 0f
        }
        calculate()
        for (i in 0..SIZE / 2) output[i] = real[i] * real[i] + imag[i] * imag[i]
        // keep the constant and the highest frequency terms in scale with the other terms
        output[0] = output[0] / 4f
        output[SIZE / 2] = output[SIZE / 2] / 4f
    }

    private fun calculate() {
        var exchanges = 1
        var factfact = SIZE / 2
        var step = SIZE_LOG
        while (step != 0) {
            for (j in 0 until exchanges) {
                val factReal = costable[j * factfact]
                val factImag = sinTable[j * factfact]
                var k = j
                while (k < SIZE) {
                    val k1 = k + exchanges
                    val tmpReal = factReal * real[k1] - factImag * imag[k1]
                    val tmpImag = factReal * imag[k1] + factImag * real[k1]
                    real[k1] = real[k] - tmpReal
                    imag[k1] = imag[k] - tmpImag
                    real[k] = real[k] + tmpReal
                    imag[k] = imag[k] + tmpImag
                    k += exchanges shl 1
                }
            }
            exchanges = exchanges shl 1
            factfact = factfact shr 1
            step--
        }
    }

    private fun reverseBits(initial: Int): Int {
        var value = initial
        var reversed = 0
        for (loop in 0 until SIZE_LOG) {
            reversed = reversed shl 1
            reversed += value and 1
            value = value shr 1
        }
        return reversed
    }

    companion object {
        const val SIZE_LOG = 9
        const val SIZE = 1 shl SIZE_LOG

        /** FFT_MAX_VALUE_OUTPUT of VLC */
        const val MAX_VALUE_OUTPUT = (SIZE / 2) * 32767.0

        /** FFT_SCALING_VALUE of VLC: what the intensities are divided by to get values that fit 16 bits */
        const val SCALING_VALUE = MAX_VALUE_OUTPUT * MAX_VALUE_OUTPUT * 2.0
    }
}

/** The window functions VLC offers for the FFT of its effects (option "effect-fft-window") */
enum class FftWindow(val id: String) {
    NONE("none"),
    HANN("hann"),
    FLAT_TOP("flattop"),
    BLACKMAN_HARRIS("blackmanharris"),
    KAISER("kaiser");

    /** The next window of the list, to cycle through them in the settings */
    fun next(): FftWindow {
        val all = values()
        return all[(ordinal + 1) % all.size]
    }

    companion object {
        fun fromId(id: String?): FftWindow = values().firstOrNull { it.id == id } ?: NONE
    }
}

/** Lookup tables to scale a block of samples by a window function, see window_init in window.c of VLC */
object FftWindows {
    private const val FT_A0 = 1.000f
    private const val FT_A1 = 1.930f
    private const val FT_A2 = 1.290f
    private const val FT_A3 = 0.388f
    private const val FT_A4 = 0.028f

    private const val BH_A0 = 0.35875f
    private const val BH_A1 = 0.48829f
    private const val BH_A2 = 0.14128f
    private const val BH_A3 = 0.01168f

    /** The parameter alpha of the Kaiser window, "effect-kaiser-param" of VLC has the same default */
    const val KAISER_ALPHA = 3.0f

    /** The modified Bessel function I0(x), as in Numerical Recipes in C (chapter 6.6) */
    private fun bessi0(x: Float): Float {
        val ax = abs(x)
        val ans: Double
        if (ax < 3.75f) {
            var y = x / 3.75
            y *= y
            ans = 1.0 + y * (3.5156229 + y * (3.0899424 + y * (1.2067492 +
                    y * (0.2659732 + y * (0.360768e-1 + y * 0.45813e-2)))))
        } else {
            val y = 3.75 / ax
            ans = (exp(ax.toDouble()) / sqrt(ax.toDouble())) * (0.39894228 + y * (0.1328592e-1 +
                    y * (0.225319e-2 + y * (-0.157565e-2 + y * (0.916281e-2 +
                    y * (-0.2057706e-1 + y * (0.2635537e-1 + y * (-0.1647633e-1 +
                    y * 0.392377e-2))))))))
        }
        return ans.toFloat()
    }

    /**
     * @return the table of the window, null for "none" (the samples are used as they are)
     */
    fun create(type: FftWindow, size: Int, kaiserAlpha: Float = KAISER_ALPHA): FloatArray? {
        if (type == FftWindow.NONE || size < 2) return null
        val table = FloatArray(size)
        val last = (size - 1).toFloat()
        val twoPi = 2.0 * PI
        when (type) {
            FftWindow.NONE -> Unit
            FftWindow.HANN -> for (i in 0 until size) {
                val v = i / last
                table[i] = (0.5 - 0.5 * cos(twoPi * v)).toFloat()
            }
            FftWindow.FLAT_TOP -> for (i in 0 until size) {
                val v = i / last
                table[i] = (FT_A0 -
                        FT_A1 * cos(twoPi * v) +
                        FT_A2 * cos(2.0 * twoPi * v) -
                        FT_A3 * cos(3.0 * twoPi * v) +
                        FT_A4 * cos(4.0 * twoPi * v)).toFloat()
            }
            FftWindow.BLACKMAN_HARRIS -> for (i in 0 until size) {
                val v = i / last
                table[i] = (BH_A0 -
                        BH_A1 * cos(twoPi * v) +
                        BH_A2 * cos(2.0 * twoPi * v) -
                        BH_A3 * cos(3.0 * twoPi * v)).toFloat()
            }
            FftWindow.KAISER -> {
                val pialph = (PI * kaiserAlpha).toFloat()
                val bessi0Pialph = bessi0(pialph)
                for (i in 0 until size) {
                    val v = i / last
                    val term = 2.0f * v - 1.0f
                    val root = sqrt(1.0f - term * term)
                    table[i] = bessi0(pialph * root) / bessi0Pialph
                }
            }
        }
        return table
    }
}
