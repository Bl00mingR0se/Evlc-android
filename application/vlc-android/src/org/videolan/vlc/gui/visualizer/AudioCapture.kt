package org.videolan.vlc.gui.visualizer

import android.media.audiofx.Visualizer
import android.os.Build
import android.util.Log
import kotlin.math.min

/**
 * Reads the sound E-VLC plays, to feed the visualizations.
 *
 * libvlc does not give its sound to the app, but it plays on an audio session that the app chose (see
 * VLCOptions.audiotrackSessionId, the "audiotrack-session-id" option), and Android lets an app capture the waveform of
 * a session of its own with the [Visualizer] effect. That needs the permission to record audio, even if what is read is
 * the sound of the app itself, and nothing is recorded or stored.
 *
 * What comes out is one channel, as 8 bit unsigned samples.
 */
class AudioCapture {
    private var visualizer: Visualizer? = null

    /** The bytes of one capture, 0 until [start] worked */
    var size = 0
        private set

    private var buffer = ByteArray(0)

    /**
     * Starts to read the sound of an audio session.
     *
     * @param sessionId the audio session libvlc plays on
     * @param autoGain true to have Android scale every capture so that the loudest sample is at the top (livelier
     * pictures), false to read the sound as it is played
     * @return null when it works, else why it does not
     */
    fun start(sessionId: Int, autoGain: Boolean): String? {
        stop()
        var created: Visualizer? = null
        return try {
            val effect = Visualizer(sessionId)
            created = effect
            val range = Visualizer.getCaptureSizeRange()
            // the capture size has to be set while the effect is off
            effect.setCaptureSize(min(range[1], CAPTURE_SIZE))
            // before Android 9 the capture is always scaled to its loudest sample (the "automatic gain")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                effect.setScalingMode(if (autoGain) Visualizer.SCALING_MODE_NORMALIZED else Visualizer.SCALING_MODE_AS_PLAYED)
            }
            effect.setEnabled(true)
            size = effect.captureSize
            buffer = ByteArray(size)
            visualizer = effect
            null
        } catch (e: Exception) {
            Log.w(TAG, "The sound can not be captured", e)
            created?.let { release(it) }
            size = 0
            e.message ?: e.javaClass.simpleName
        }
    }

    /**
     * @return the latest capture (the same array every time, [size] bytes of unsigned samples around 128), null when
     * there is none
     */
    fun read(): ByteArray? {
        val effect = visualizer ?: return null
        return try {
            if (effect.getWaveForm(buffer) == Visualizer.SUCCESS) buffer else null
        } catch (e: Exception) {
            null
        }
    }

    fun stop() {
        val effect = visualizer ?: return
        visualizer = null
        size = 0
        release(effect)
    }

    private fun release(effect: Visualizer) {
        try {
            effect.setEnabled(false)
        } catch (ignored: Exception) {
        }
        try {
            effect.release()
        } catch (ignored: Exception) {
        }
    }

    companion object {
        private const val TAG = "VLC/AudioCapture"

        /** The most samples a capture can have in Android is 1024, VLC works on 512 */
        const val CAPTURE_SIZE = 1024
    }
}
