/*
 * E-VLC: the 15 band equalizer.
 *
 * Nothing in this file touches Android or libvlc on purpose: the band tables and the conversions are plain Kotlin, so they
 * can be tested on a desktop JVM.
 */

package org.videolan.vlc.mediadb.models

import kotlin.math.ln

/**
 * The bands of the E-VLC equalizer: 15 bands of 2/3 octave from 25 Hz to 16 kHz, every one of them from -12 dB to +12 dB.
 *
 * The equalizers that were saved by earlier versions are written for the 10 bands of libvlc (31 Hz to 16 kHz, one octave
 * each, up to +-20 dB). They are not rewritten in one go: [fromLegacy] turns them into 15 bands when they are read, and
 * the database holds 15 bands for an equalizer from the moment that it is saved again.
 */
object EqBands {
    const val COUNT = 15
    const val LEGACY_COUNT = 10

    const val MIN_DB = -12f
    const val MAX_DB = 12f

    /**
     * The preamp that the equalizer of libvlc takes as "no change": libvlc lowers its input by 12 dB first, and the preamp of
     * +12 dB (the one of its "Flat" preset) puts it back. The preamp is saved that way, the screens and the engines work with
     * the distance to it: 0 dB is "no change" for them.
     */
    const val LIBVLC_NEUTRAL_PREAMP = 12f

    /** The centre of each band in Hz */
    val CENTERS: FloatArray = floatArrayOf(25f, 40f, 63f, 100f, 160f, 250f, 400f, 630f, 1000f, 1600f, 2500f, 4000f, 6300f, 10000f, 16000f)

    /** What the screens write under each band (the unit, Hz, comes after: see [label]) */
    val LABELS: Array<String> = arrayOf("25", "40", "63", "100", "160", "250", "400", "630", "1k", "1.6k", "2.5k", "4k", "6.3k", "10k", "16k")

    /**
     * The upper edge of each band in Hz, the way DynamicsProcessing describes a band: the geometric middle between two
     * centres, 20 kHz for the last one.
     */
    val CUTOFFS: FloatArray = floatArrayOf(31.6f, 50.2f, 79.4f, 126.5f, 200.0f, 316.2f, 502.0f, 793.7f, 1264.9f, 2000.0f, 3162.3f, 5020.0f, 7937.3f, 12649.1f, 20000.0f)

    /** The 10 bands of libvlc (libvlc_audio_equalizer_get_band_frequency): the ones that the saved equalizers are written for */
    val LEGACY_CENTERS: FloatArray = floatArrayOf(31.25f, 62.5f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)

    /** The text of a band for the screens, "25Hz", "1kHz", "1.6kHz" */
    fun label(index: Int): String = LABELS[index] + "Hz"

    /** A gain brought into the range of the sliders; what is not a number is 0 dB */
    fun clampDb(db: Float): Float = if (db.isNaN()) 0f else db.coerceIn(MIN_DB, MAX_DB)

    /**
     * The value of a curve at a frequency, by linear interpolation on the logarithm of the frequency between the two points
     * that surround it. Under the first point and over the last one the curve is flat.
     *
     * @param centers the frequencies of the points, from the lowest to the highest
     * @param gains the value of each point
     */
    fun interpolate(centers: FloatArray, gains: FloatArray, hz: Float): Float {
        val n = minOf(centers.size, gains.size)
        if (n == 0) return 0f
        if (n == 1 || hz <= centers[0]) return gains[0]
        if (hz >= centers[n - 1]) return gains[n - 1]
        var i = 0
        while (i < n - 2 && hz > centers[i + 1]) i++
        val low = centers[i]
        val high = centers[i + 1]
        val t = (ln(hz) - ln(low)) / (ln(high) - ln(low))
        return gains[i] + t * (gains[i + 1] - gains[i])
    }

    /**
     * The 15 gains of an equalizer that was written for the 10 bands of libvlc, limited to the range of the sliders.
     * Anything but 10 gains is not an equalizer that libvlc wrote: it gives a flat one.
     */
    fun fromLegacy(gains10: FloatArray): FloatArray {
        if (gains10.size != LEGACY_COUNT) return FloatArray(COUNT)
        return FloatArray(COUNT) { clampDb(interpolate(LEGACY_CENTERS, gains10, CENTERS[it])) }
    }

    /** The 10 gains for the equalizer of libvlc (the last resort when no Android effect can carry the equalizer) */
    fun toLegacy(gains15: FloatArray): FloatArray = FloatArray(LEGACY_COUNT) { interpolate(CENTERS, gains15, LEGACY_CENTERS[it]) }

    /** The preamp as the screens and the engines have it (0 dB: no change) from the saved one */
    fun fromLegacyPreamp(savedPreamp: Float): Float = clampDb(savedPreamp - LIBVLC_NEUTRAL_PREAMP)

    /** The preamp as it is saved, from the one of the screens and the engines */
    fun toLegacyPreamp(preampDb: Float): Float = clampDb(preampDb) + LIBVLC_NEUTRAL_PREAMP
}

/**
 * What an equalizer engine is given: the preamp (0 dB is "no change") and the 15 gains, all of them in dB and within the
 * range of the sliders.
 */
class EqState(preampDb: Float, gainsDb: FloatArray) {
    val preampDb: Float = EqBands.clampDb(preampDb)
    val gainsDb: FloatArray = FloatArray(EqBands.COUNT) { EqBands.clampDb(if (it < gainsDb.size) gainsDb[it] else 0f) }

    /** The gain of the curve at a frequency, preamp not included */
    fun gainAt(hz: Float): Float = EqBands.interpolate(EqBands.CENTERS, gainsDb, hz)
}
