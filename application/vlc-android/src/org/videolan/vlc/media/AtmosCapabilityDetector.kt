/*
 * ************************************************************************
 *  AtmosCapabilityDetector.kt
 * *************************************************************************
 * E-VLC: finds out what the audio output in use can do with compressed Dolby audio
 * (E-AC-3 JOC / Atmos, AC-4, TrueHD, MAT) and decides how libvlc should route it.
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 * **************************************************************************
 */

package org.videolan.vlc.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.StringRes
import org.videolan.vlc.R

private const val TAG = "VLC/AtmosDetector"

private const val PROBE_SAMPLE_RATE = 48000

// AudioDeviceInfo types of Android 12 and 13, spelled out so that they can be named whatever the API level
private const val TYPE_BLE_HEADSET = 26
private const val TYPE_BLE_SPEAKER = 27
private const val TYPE_HDMI_EARC = 29
private const val TYPE_BLE_BROADCAST = 30

/** What the user asked for with the "atmos_routing_mode" setting */
enum class AtmosRoutingMode(val prefValue: String) {
    AUTO("auto"),
    HDMI_PASSTHROUGH("hdmi_passthrough"),
    DEVICE_DSP("device_dsp"),
    DISABLED("disabled");

    companion object {
        fun fromPref(value: String?) = AtmosRoutingMode.entries.firstOrNull { it.prefValue == value } ?: AUTO
    }
}

/** The kind of audio output the sound is currently going to */
enum class AudioRouteType(@StringRes val labelRes: Int) {
    HDMI(R.string.atmos_route_hdmi),
    USB(R.string.atmos_route_usb),
    WIRED(R.string.atmos_route_wired),
    BLUETOOTH(R.string.atmos_route_bluetooth),
    SPEAKER(R.string.atmos_route_speaker),
    OTHER(R.string.atmos_route_other)
}

/**
 * What the audio output in use can take as compressed audio. The booleans come from the platform's
 * direct playback support for the current route, which is what decides whether a format can skip libvlc's decoder.
 */
data class AtmosCapabilities(
        val route: AudioRouteType = AudioRouteType.OTHER,
        val routeName: String = "",
        val eac3Joc: Boolean = false,
        val ac4: Boolean = false,
        val trueHd: Boolean = false,
        val mat: Boolean = false,
        val eac3: Boolean = false,
        val ac3: Boolean = false,
        /** The most channels the output in use takes, 0 when the platform does not say */
        val maxChannels: Int = 0,
        /** The output in use takes two channels at most (see [isStereoOnly]) */
        val stereoOnly: Boolean = false
) {
    val isHdmi get() = route == AudioRouteType.HDMI

    /** The output can take, or decode, a compressed format that is able to carry Atmos objects */
    val directAtmos get() = eac3Joc || ac4 || trueHd || mat
}

/** Where libvlc sends the sound in the end */
enum class AtmosOutputPath(@StringRes val labelRes: Int) {
    /** Compressed audio goes out untouched, the sink decodes it (HDMI / ARC / eARC) */
    HDMI_PASSTHROUGH(R.string.atmos_output_hdmi),

    /** Compressed E-AC-3 goes to the decoder of the device itself */
    DEVICE_DECODER(R.string.atmos_output_device),

    /** libvlc decodes it and sends PCM (the device's own audio effects, if any, still apply) */
    PCM(R.string.atmos_output_pcm),

    /** libvlc decodes it and mixes it down to stereo itself: the output takes two channels at most */
    STEREO_DOWNMIX(R.string.atmos_output_stereo)
}

/**
 * Can the output take no more than two channels? Speakers, headphones and Bluetooth audio always do. For the other
 * outputs (HDMI sinks, USB audio, ...) the platform has to say so: an empty list of channel counts says nothing.
 */
internal fun isStereoOnly(route: AudioRouteType, maxChannels: Int): Boolean = when (route) {
    AudioRouteType.SPEAKER, AudioRouteType.WIRED, AudioRouteType.BLUETOOTH -> true
    AudioRouteType.HDMI, AudioRouteType.USB, AudioRouteType.OTHER -> maxChannels in 1..2
}

/**
 * What libvlc has to be told, as chosen by [AtmosRoutingPolicy].
 *
 * @property digitalOutput value for MediaPlayer.setAudioDigitalOutputEnabled: libvlc picks the compressed
 * formats of the HDMI sink by itself.
 * @property forcedDevice a libvlc output device ("encoded:<flags>") to use whatever the sink says, or null
 * to let libvlc follow the audio output.
 * @property unavailable a mode forced by the user that the current audio output cannot honour
 */
data class AtmosRoutePlan(
        val mode: AtmosRoutingMode,
        val path: AtmosOutputPath,
        val digitalOutput: Boolean,
        val forcedDevice: String?,
        val route: AudioRouteType,
        val unavailable: Boolean = false
) {
    /** What the player HUD shows as the active output mode */
    fun label(context: Context): String = context.getString(when {
        unavailable && path == AtmosOutputPath.HDMI_PASSTHROUGH -> R.string.atmos_output_hdmi_no_sink
        unavailable -> R.string.atmos_output_device_unavailable
        else -> path.labelRes
    })
}

/** Turns the user's choice and what the output can do into an [AtmosRoutePlan]. No Android dependency but the string resources. */
object AtmosRoutingPolicy {

    /** The libvlc output device that takes up to 2 channels: libvlc mixes everything else down to stereo itself */
    const val STEREO_DEVICE = "stereo"

    /**
     * @param digitalCapable false when libvlc does not use the AudioTrack output: digital output only exists there
     */
    fun plan(mode: AtmosRoutingMode, caps: AtmosCapabilities, digitalCapable: Boolean = true): AtmosRoutePlan {
        if (!digitalCapable || mode == AtmosRoutingMode.DISABLED) return pcm(mode, caps, unavailable = false, deviceCanBeSet = digitalCapable)
        return when (mode) {
            AtmosRoutingMode.HDMI_PASSTHROUGH -> hdmi(mode, caps, unavailable = !caps.isHdmi)
            AtmosRoutingMode.DEVICE_DSP -> device(mode, caps, forced = true)
            // Automatic: the HDMI sink decodes it, anything else is left to the device
            else -> if (caps.isHdmi) hdmi(mode, caps, unavailable = false) else device(mode, caps, forced = false)
        }
    }

    private fun hdmi(mode: AtmosRoutingMode, caps: AtmosCapabilities, unavailable: Boolean) = AtmosRoutePlan(
            mode, AtmosOutputPath.HDMI_PASSTHROUGH, digitalOutput = true, forcedDevice = null, route = caps.route, unavailable = unavailable)

    /**
     * libvlc decodes and sends PCM. When the output takes two channels at most, libvlc is told to use its "stereo"
     * device: it then mixes 5.1 and 7.1 down to stereo itself, centre channel (the dialogue) included. Left to follow
     * the outputs it can pick its "pcm" device, because another output that is plugged in takes compressed audio, and
     * leave the downmix to the platform, which on some devices keeps the front channels only.
     *
     * @param deviceCanBeSet false when the libvlc output in use has no such devices (OpenSL ES: it only has stereo anyway)
     */
    private fun pcm(mode: AtmosRoutingMode, caps: AtmosCapabilities, unavailable: Boolean, deviceCanBeSet: Boolean = true): AtmosRoutePlan {
        val downmix = deviceCanBeSet && caps.stereoOnly
        return AtmosRoutePlan(mode, if (downmix) AtmosOutputPath.STEREO_DOWNMIX else AtmosOutputPath.PCM,
                digitalOutput = false, forcedDevice = if (downmix) STEREO_DEVICE else null, route = caps.route, unavailable = unavailable)
    }

    /** Raw IEC 61937 framing stays off: the device decoder takes the compressed stream if the platform says it can, else it is PCM */
    private fun device(mode: AtmosRoutingMode, caps: AtmosCapabilities, forced: Boolean): AtmosRoutePlan {
        val flags = deviceEncodingFlags(caps)
        return if (flags != 0L) AtmosRoutePlan(mode, AtmosOutputPath.DEVICE_DECODER, digitalOutput = false,
                forcedDevice = "encoded:$flags", route = caps.route)
        else pcm(mode, caps, unavailable = forced)
    }

    /**
     * The libvlc "encoded:" device id carries a bit per AudioFormat.ENCODING_* the output may be sent as is.
     * libvlc only knows AC-3, E-AC-3 and friends: E-AC-3 JOC (Atmos) travels as E-AC-3.
     */
    internal fun deviceEncodingFlags(caps: AtmosCapabilities): Long {
        var flags = 0L
        if (caps.ac3) flags = flags or (1L shl AudioFormat.ENCODING_AC3)
        if (caps.eac3 || caps.eac3Joc) flags = flags or (1L shl AudioFormat.ENCODING_E_AC3)
        return flags
    }
}

/**
 * Watches the audio outputs (an [AudioDeviceCallback]) and asks the platform what the output in use
 * can play directly via [AudioTrack.isDirectPlaybackSupported] on Android 10+.
 */
class AtmosCapabilityDetector(context: Context) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var onChanged: ((AtmosCapabilities) -> Unit)? = null
    private var callback: AudioDeviceCallback? = null

    @Volatile
    var capabilities = AtmosCapabilities()
        private set

    /**
     * Detects what the current output can do, and keeps doing it whenever an output is plugged or unplugged.
     *
     * @param listener called on the main thread when what the current output can do has changed
     */
    fun start(listener: (AtmosCapabilities) -> Unit) {
        onChanged = listener
        capabilities = detect()
        if (callback != null) return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = refresh()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = refresh()
        }
        try {
            audioManager?.registerAudioDeviceCallback(cb, mainHandler)
            callback = cb
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot watch the audio outputs", t)
        }
    }

    /** Detects what the current output can do once, without watching the outputs */
    fun detectNow(): AtmosCapabilities = detect()

    fun stop() {
        callback?.let {
            try {
                audioManager?.unregisterAudioDeviceCallback(it)
            } catch (t: Throwable) {
                Log.w(TAG, "Cannot stop watching the audio outputs", t)
            }
        }
        callback = null
        onChanged = null
    }

    private fun refresh() {
        val updated = detect()
        if (updated == capabilities) return
        capabilities = updated
        onChanged?.invoke(updated)
    }

    private fun detect(): AtmosCapabilities {
        val am = audioManager ?: return AtmosCapabilities()
        return try {
            val device = currentDevice(am)
            val route = classify(device?.type)
            val maxChannels = device?.channelCounts?.maxOrNull() ?: 0
            AtmosCapabilities(
                    route = route,
                    routeName = device?.productName?.toString()?.trim().orEmpty(),
                    maxChannels = maxChannels,
                    stereoOnly = isStereoOnly(route, maxChannels),
                    eac3Joc = probe(AudioFormat.ENCODING_E_AC3_JOC, AudioFormat.CHANNEL_OUT_5POINT1),
                    ac4 = probe(AudioFormat.ENCODING_AC4, AudioFormat.CHANNEL_OUT_5POINT1),
                    trueHd = probe(AudioFormat.ENCODING_DOLBY_TRUEHD, AudioFormat.CHANNEL_OUT_7POINT1_SURROUND),
                    mat = probe(AudioFormat.ENCODING_DOLBY_MAT, AudioFormat.CHANNEL_OUT_7POINT1_SURROUND),
                    eac3 = probe(AudioFormat.ENCODING_E_AC3, AudioFormat.CHANNEL_OUT_5POINT1),
                    ac3 = probe(AudioFormat.ENCODING_AC3, AudioFormat.CHANNEL_OUT_5POINT1)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot detect the audio output capabilities", t)
            AtmosCapabilities()
        }
    }

    /** The output media sound is going to: the platform says so from Android 13, before that it is the usual priority */
    private fun currentDevice(am: AudioManager): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            am.getAudioDevicesForAttributes(MEDIA_ATTRIBUTES).firstOrNull { it.isSink }?.let { return it }
        }
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isSink }.minByOrNull { priority(it.type) }
    }

    private fun priority(type: Int) = when (classify(type)) {
        AudioRouteType.BLUETOOTH -> 0
        AudioRouteType.WIRED -> 1
        AudioRouteType.USB -> 2
        AudioRouteType.HDMI -> 3
        AudioRouteType.SPEAKER -> 4
        AudioRouteType.OTHER -> 5
    }

    private fun classify(type: Int?): AudioRouteType = when (type) {
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, TYPE_HDMI_EARC -> AudioRouteType.HDMI
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_USB_HEADSET -> AudioRouteType.USB
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE -> AudioRouteType.WIRED
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_HEARING_AID,
        TYPE_BLE_HEADSET, TYPE_BLE_SPEAKER, TYPE_BLE_BROADCAST -> AudioRouteType.BLUETOOTH
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioRouteType.SPEAKER
        else -> AudioRouteType.OTHER
    }

    /** Can the output in use take [encoding] as is (decoded by the output itself, or by the sink behind it)? */
    private fun probe(encoding: Int, channelMask: Int): Boolean = try {
        val format = AudioFormat.Builder()
                .setEncoding(encoding)
                .setSampleRate(PROBE_SAMPLE_RATE)
                .setChannelMask(channelMask)
                .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            AudioTrack.isDirectPlaybackSupported(format, MEDIA_ATTRIBUTES)
        } else {
            false
        }
    } catch (t: Throwable) {
        false
    }

    companion object {
        private val MEDIA_ATTRIBUTES = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
    }
}
