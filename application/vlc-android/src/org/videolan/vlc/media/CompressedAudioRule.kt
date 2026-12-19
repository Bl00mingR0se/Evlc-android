/*
 * E-VLC: tells whether the audio that plays leaves the device as it is. Plain Kotlin on purpose, no Android in here.
 */

package org.videolan.vlc.media

import java.util.Locale

/**
 * Compressed audio (Dolby Digital, Dolby Digital Plus with or without Atmos, TrueHD, DTS, AC-4) that libvlc sends to the
 * sink as it is cannot be touched by an equalizer: the sink decodes it. The equalizer effect of the audio session has to
 * stay off then, and the equalizer filter of libvlc must not be in the way at all (it would make libvlc decode to PCM
 * and the Atmos metadata would be lost).
 *
 * The audio output tells what it does with a track only once it is open, and libvlc does not report it to the app. This is
 * the rule from what the app does know: the route that was asked for ([AtmosRoutePlan]) and the codec of the audio track.
 */
object CompressedAudioRule {
    /** The start of the libvlc output devices that carry compressed audio: "encoded:<flags>" */
    const val ENCODED_DEVICE_PREFIX = "encoded:"

    private val DOLBY_DIGITAL = setOf("a52", "ac3", "ac-3", "eac3", "ec-3", "eac-3")
    private val OTHER_COMPRESSED = setOf("trhd", "truehd", "mlpa", "mlp", "ac4", "ac-4")

    /** The codec of a track (the fourcc of libvlc: "a52 ", "eac3", "trhd") written the way this class compares it, null for none */
    private fun normalize(codec: String?): String? = codec?.trim()?.lowercase(Locale.ENGLISH)?.takeIf { it.isNotEmpty() }

    /** Is it a codec that the sink can take as it is, once the route allows it? */
    fun isCompressedCodec(codec: String?): Boolean {
        val family = normalize(codec) ?: return false
        return family in DOLBY_DIGITAL || family in OTHER_COMPRESSED || family.startsWith("dts")
    }

    /**
     * Does the audio of the track leave the device as it is?
     *
     * @param digitalOutput libvlc follows the formats that the sink takes (the digital output is on and the route can honour
     * it): any compressed codec goes out as it is
     * @param forcedDevice the libvlc output device that is forced, if any: an "encoded:" device carries Dolby Digital and
     * Dolby Digital Plus (Atmos included) and nothing else, anything else ("stereo", "pcm") is decoded
     * @param codec the codec of the audio track in use, null while it is not known: it is taken as compressed when the route
     * can carry compressed audio, so that the effect stays off from the first sound
     */
    fun isCompressed(digitalOutput: Boolean, forcedDevice: String?, codec: String?): Boolean {
        // a forced "stereo" or "pcm" device: libvlc decodes whatever the sink takes
        if (forcedDevice != null && !forcedDevice.startsWith(ENCODED_DEVICE_PREFIX)) return false
        val forcedEncoded = forcedDevice != null
        if (!digitalOutput && !forcedEncoded) return false
        val family = normalize(codec) ?: return true
        return if (forcedEncoded) family in DOLBY_DIGITAL else isCompressedCodec(family)
    }
}
