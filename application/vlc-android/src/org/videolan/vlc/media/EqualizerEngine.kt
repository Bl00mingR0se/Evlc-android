/*
 * E-VLC: the equalizer of the audio session.
 *
 * libvlc's own equalizer is a filter in front of its audio output: with it on, libvlc decodes everything to PCM, so
 * compressed audio (Dolby Digital Plus, Atmos, TrueHD) can no longer go to the sink as it is. The equalizer of E-VLC works
 * behind the audio output instead, as an Android audio effect on the audio session that libvlc plays on (the
 * "audiotrack-session-id" option, see VLCOptions.audiotrackSessionId; both libvlc outputs, AudioTrack and AAudio, use it):
 *  - Android 13 and later: DynamicsProcessing, a 15 band equalizer followed by a limiter;
 *  - Android 12 and earlier: the Java Equalizer effect of the platform (a few bands only, the curve is sampled on them);
 *  - the equalizer filter of libvlc only when no effect can be created on the device (and never for compressed audio).
 *
 * DynamicsProcessing is not used before Android 13: VLC itself leaves it alone before Android 12 because it crashed
 * randomly there (videolan/vlc-android#2221), and Android 12 is where it only starts to be used.
 */

package org.videolan.vlc.media

import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import org.videolan.resources.VLCOptions
import org.videolan.vlc.mediadb.models.EqBands
import org.videolan.vlc.mediadb.models.EqState
import kotlin.math.roundToInt

private const val TAG = "VLC/EqualizerEngine"

/**
 * The priority of the effects of E-VLC. libvlc attaches a DynamicsProcessing of its own to the same session (it raises the
 * volume above 100% with it, at priority 0): an effect of a higher priority keeps the control of the shared engine, and the
 * one of libvlc then falls back to its software gain.
 */
private const val EFFECT_PRIORITY = 1

/** An equalizer on the audio session */
internal interface SessionEffect {
    /** Sets the equalizer, only what changed is sent to the effect */
    fun apply(state: EqState)

    /** Turns the effect on or off (off: the audio goes through as it is) */
    fun setActive(active: Boolean)

    fun release()
}

/** 15 bands of DynamicsProcessing (the pre-equalizer stage) and a limiter at the end, the preamp is the input gain */
@RequiresApi(Build.VERSION_CODES.P)
internal class DynamicsProcessingEffect(sessionId: Int) : SessionEffect {
    private val appliedGains = FloatArray(EqBands.COUNT) { Float.NaN }
    private var appliedPreamp = Float.NaN

    // the effect adapts the configuration to the number of channels that it really has
    private val dp = DynamicsProcessing(EFFECT_PRIORITY, sessionId, DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, CHANNELS,
            true, EqBands.COUNT, // pre-equalizer: the 15 bands
            false, 0, // multiband compressor: not used
            false, 0, // post-equalizer: not used
            true // limiter
    ).build())

    init {
        try {
            dp.setLimiterAllChannelsTo(DynamicsProcessing.Limiter(
                    true, true, LIMITER_LINK_GROUP, LIMITER_ATTACK_MS, LIMITER_RELEASE_MS, LIMITER_RATIO, LIMITER_THRESHOLD_DB, 0f))
        } catch (e: RuntimeException) {
            dp.release()
            throw e
        }
    }

    override fun apply(state: EqState) {
        // the effect engine of a session is shared by every effect of its kind on it: it is only ours while we have the control
        check(dp.hasControl()) { "Another DynamicsProcessing has the control of the audio session" }
        if (appliedPreamp != state.preampDb) {
            dp.setInputGainAllChannelsTo(state.preampDb)
            appliedPreamp = state.preampDb
        }
        for (band in 0 until EqBands.COUNT) {
            val gain = state.gainsDb[band]
            if (appliedGains[band] != gain) {
                dp.setPreEqBandAllChannelsTo(band, DynamicsProcessing.EqBand(true, EqBands.CUTOFFS[band], gain))
                appliedGains[band] = gain
            }
        }
    }

    override fun setActive(active: Boolean) {
        dp.setEnabled(active)
    }

    override fun release() {
        dp.release()
    }

    companion object {
        private const val CHANNELS = 2
        private const val LIMITER_LINK_GROUP = 0
        private const val LIMITER_ATTACK_MS = 1f
        private const val LIMITER_RELEASE_MS = 60f
        private const val LIMITER_RATIO = 10f

        /** The limiter stays on, a boosted band must not clip */
        private const val LIMITER_THRESHOLD_DB = -1f
    }
}

/**
 * The Equalizer effect of the platform, for Android 12 and earlier: it has a handful of bands (5 on most devices), so the curve
 * of the 15 bands is taken at the centre of each of them. The effect has no preamp: it is added to the level of every band.
 */
internal class JavaEqualizerEffect(sessionId: Int) : SessionEffect {
    private val eq = Equalizer(EFFECT_PRIORITY, sessionId)
    private var centers = FloatArray(0)
    private var applied = IntArray(0)
    private var minLevel = 0
    private var maxLevel = 0

    init {
        try {
            val count = eq.numberOfBands.toInt()
            val range = eq.bandLevelRange
            minLevel = range[0].toInt()
            maxLevel = range[1].toInt()
            // the platform gives the centre of a band in millihertz
            centers = FloatArray(count) { eq.getCenterFreq(it.toShort()) / 1000f }
            applied = IntArray(count) { Int.MIN_VALUE }
        } catch (e: RuntimeException) {
            eq.release()
            throw e
        }
    }

    override fun apply(state: EqState) {
        check(eq.hasControl()) { "Another Equalizer has the control of the audio session" }
        for (band in centers.indices) {
            // the level of a band is in millibels
            val level = ((state.gainAt(centers[band]) + state.preampDb) * 100f).roundToInt().coerceIn(minLevel, maxLevel)
            if (applied[band] != level) {
                eq.setBandLevel(band.toShort(), level.toShort())
                applied[band] = level
            }
        }
    }

    override fun setActive(active: Boolean) {
        eq.setEnabled(active)
    }

    override fun release() {
        eq.release()
    }
}

/**
 * Keeps the equalizer effect of the audio session: creates it when the equalizer is on, updates it, switches it off while
 * compressed audio plays, drops it when the equalizer is turned off. An engine that fails is left out for good (this engine
 * object lives as long as the player does) and the next one takes over.
 */
class EqualizerEngine {
    /** Who carries the equalizer now */
    enum class Kind {
        /** The equalizer is off */
        NONE,
        DYNAMICS_PROCESSING,
        JAVA_EQUALIZER,

        /** No Android effect can be created: the caller has to give the equalizer to libvlc */
        LIBVLC
    }

    private var effect: SessionEffect? = null
    private var effectKind = Kind.NONE
    private var effectSession = 0
    private var dynamicsProcessingFailed = false
    private var javaEqualizerFailed = false

    /**
     * Puts the equalizer where it belongs.
     *
     * @param state the equalizer, null when it is turned off
     * @param bypass the audio that plays leaves the device as it is (see [CompressedAudioRule]): the effect is switched off
     * @return who carries the equalizer: [Kind.LIBVLC] says that libvlc has to
     */
    @Synchronized
    fun update(state: EqState?, bypass: Boolean): Kind {
        if (state == null) {
            drop()
            return Kind.NONE
        }
        val session = VLCOptions.audiotrackSessionId
        if (effect != null && effectSession != session) drop()
        // an engine that refuses the settings is dropped and the next one is tried, at most the three of them
        for (attempt in 0 until 3) {
            val current = effect ?: create(session) ?: return Kind.LIBVLC
            try {
                current.apply(state)
                current.setActive(!bypass)
                return effectKind
            } catch (e: Exception) {
                Log.w(TAG, "The $effectKind equalizer failed, it is left out", e)
                if (effectKind == Kind.DYNAMICS_PROCESSING) dynamicsProcessingFailed = true else javaEqualizerFailed = true
                drop()
            }
        }
        return Kind.LIBVLC
    }

    private fun create(session: Int): SessionEffect? {
        // 0 is no session: libvlc plays on the global mix then, which an effect must never be put on
        if (session <= 0) return null
        if (!dynamicsProcessingFailed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                return DynamicsProcessingEffect(session).also { keep(it, Kind.DYNAMICS_PROCESSING, session) }
            } catch (e: Exception) {
                Log.w(TAG, "DynamicsProcessing cannot be created on the session $session", e)
                dynamicsProcessingFailed = true
            }
        }
        if (!javaEqualizerFailed) {
            try {
                return JavaEqualizerEffect(session).also { keep(it, Kind.JAVA_EQUALIZER, session) }
            } catch (e: Exception) {
                Log.w(TAG, "The Equalizer effect cannot be created on the session $session", e)
                javaEqualizerFailed = true
            }
        }
        return null
    }

    private fun keep(created: SessionEffect, kind: Kind, session: Int) {
        effect = created
        effectKind = kind
        effectSession = session
        Log.i(TAG, "Equalizer: $kind on the audio session $session")
    }

    private fun drop() {
        val old = effect ?: return
        effect = null
        effectKind = Kind.NONE
        try {
            old.setActive(false)
            old.release()
        } catch (e: Exception) {
            Log.w(TAG, "The equalizer effect did not let go cleanly", e)
        }
    }

    /** Lets go of the effect, the player is over */
    @Synchronized
    fun release() = drop()
}
