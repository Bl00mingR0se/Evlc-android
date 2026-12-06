/*
 * ************************************************************************
 *  AtmosCapabilityDetector.kt
 * *************************************************************************
 * E-VLC: finds out what the audio output in use can do (compressed Dolby audio: E-AC-3 JOC / Atmos, AC-4,
 * TrueHD, MAT; how many channels; the platform spatializer) and decides how libvlc should route the sound.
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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.Spatializer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import org.videolan.resources.util.registerReceiverCompat
import org.videolan.vlc.R

private const val TAG = "VLC/AtmosRouter"

private const val PROBE_SAMPLE_RATE = 48000

/** Plug events come in bursts, and the platform needs a moment to settle the route: what the output can do is read again after this */
private const val REFRESH_DELAY_MS = 350L

// AudioDeviceInfo types of Android 12 and 13, spelled out so that they can be named whatever the API level
private const val TYPE_BLE_HEADSET = 26
private const val TYPE_BLE_SPEAKER = 27
private const val TYPE_HDMI_EARC = 29
private const val TYPE_BLE_BROADCAST = 30

// How the platform takes a compressed format directly (AudioManager.DIRECT_PLAYBACK_* of Android 13, spelled out the same way)
/** The audio DSP of the device decodes it (offload) */
private const val DIRECT_OFFLOAD = 1

/** It is sent on to the sink as it is (HDMI / ARC / eARC) */
private const val DIRECT_BITSTREAM = 4

/** Before Android 13 the platform only says yes or no */
private const val DIRECT_ANY = 8

/** What the user asked for with the "atmos_routing_mode" setting */
enum class AtmosRoutingMode(val prefValue: String) {
    /** Route-aware: what is done depends on the output in use (see [AtmosRoutingPolicy]) */
    AUTO("auto"),

    /** Compressed audio goes out untouched, whatever the output */
    HDMI_PASSTHROUGH("hdmi_passthrough"),

    /** Compressed E-AC-3 goes to the decoder of the device itself */
    DEVICE_DSP("device_dsp"),

    /** libvlc decodes everything and sends it as stereo PCM, whatever the output */
    STEREO_PCM("stereo_pcm"),

    /** libvlc decodes everything: no compressed audio goes out */
    DISABLED("disabled");

    companion object {
        fun fromPref(value: String?) = AtmosRoutingMode.entries.firstOrNull { it.prefValue == value } ?: AUTO
    }
}

/** The kind of audio output the sound is currently going to */
enum class AudioRouteType(@StringRes val labelRes: Int) {
    /** HDMI, ARC, eARC and digital line outputs */
    HDMI(R.string.atmos_route_hdmi),
    USB(R.string.atmos_route_usb),
    WIRED(R.string.atmos_route_wired),
    BLUETOOTH(R.string.atmos_route_bluetooth),
    SPEAKER(R.string.atmos_route_speaker),
    OTHER(R.string.atmos_route_other)
}

/**
 * What the audio output in use can do. The booleans for the compressed formats say whether the platform takes the format
 * directly on the current route (that is what decides whether it can skip libvlc's decoder) or, for an HDMI sink, whether
 * the sink says that it supports it.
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
        val stereoOnly: Boolean = false,
        /** The platform spatializer is on and can virtualize 5.1 PCM on the output in use */
        val spatializer: Boolean = false,
        /** What the platform answered for each compressed format, for the logs and the settings */
        val support: String = ""
) {
    val isHdmi get() = route == AudioRouteType.HDMI

    /** The output can take, or decode, a compressed format that is able to carry Atmos objects */
    val directAtmos get() = eac3Joc || ac4 || trueHd || mat

    fun describe(): String = "$route${if (routeName.isEmpty()) "" else " ($routeName)"} channels=${if (maxChannels == 0) "?" else maxChannels} " +
            "stereoOnly=$stereoOnly spatializer=$spatializer [$support]"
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
    STEREO_DOWNMIX(R.string.atmos_output_stereo),

    /** libvlc decodes it and sends 5.1 PCM: the platform spatializer virtualizes it for the headphones */
    SPATIAL_PCM(R.string.atmos_output_spatial)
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
 * @property digitalOutput value for MediaPlayer.setAudioDigitalOutputEnabled (the runtime form of --spdif / --no-spdif):
 * libvlc picks the compressed formats of the HDMI sink by itself.
 * @property forcedDevice a libvlc output device ("encoded:<flags>", "stereo", "pcm") to use whatever the sink says,
 * or null to let libvlc follow the audio output.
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

/**
 * Turns the user's choice and what the output can do into an [AtmosRoutePlan]. No Android dependency but the string resources.
 *
 * Automatic routing, by the output in use:
 *  - HDMI / digital: an Atmos-capable sink gets compressed audio as is (passthrough, libvlc follows what the sink takes);
 *    a sink that takes E-AC-3 only gets Dolby Digital Plus (DD+ 5.1); anything else gets PCM, multi-channel if the sink takes it.
 *  - Device speaker: the device decoder (on-device DSP) when the platform takes E-AC-3 directly, else a clean stereo downmix.
 *  - Wired, USB and Bluetooth: never compressed audio; 5.1 PCM when the platform spatializer is on, else stereo PCM.
 */
object AtmosRoutingPolicy {

    /** The libvlc output device that takes up to 2 channels: libvlc mixes everything else down to stereo itself */
    const val STEREO_DEVICE = "stereo"

    /** The libvlc output device that takes up to 8 channels of PCM */
    const val MULTICHANNEL_DEVICE = "pcm"

    /**
     * @param digitalCapable false when libvlc does not use the AudioTrack output: digital output only exists there
     */
    fun plan(mode: AtmosRoutingMode, caps: AtmosCapabilities, digitalCapable: Boolean = true): AtmosRoutePlan {
        if (!digitalCapable) return pcm(mode, caps, unavailable = false, deviceCanBeSet = false)
        return when (mode) {
            AtmosRoutingMode.DISABLED -> pcm(mode, caps, unavailable = false)
            AtmosRoutingMode.STEREO_PCM -> stereo(mode, caps)
            AtmosRoutingMode.HDMI_PASSTHROUGH -> hdmi(mode, caps, unavailable = !caps.isHdmi)
            AtmosRoutingMode.DEVICE_DSP -> device(mode, caps, forced = true)
            AtmosRoutingMode.AUTO -> auto(mode, caps)
        }
    }

    private fun auto(mode: AtmosRoutingMode, caps: AtmosCapabilities): AtmosRoutePlan = when (caps.route) {
        AudioRouteType.HDMI -> hdmiAuto(mode, caps)
        AudioRouteType.WIRED, AudioRouteType.USB, AudioRouteType.BLUETOOTH -> pcm(mode, caps, unavailable = false)
        AudioRouteType.SPEAKER, AudioRouteType.OTHER -> device(mode, caps, forced = false)
    }

    /** HDMI: Atmos sink, passthrough; E-AC-3 sink, DD+; else PCM */
    private fun hdmiAuto(mode: AtmosRoutingMode, caps: AtmosCapabilities): AtmosRoutePlan = when {
        caps.directAtmos -> hdmi(mode, caps, unavailable = false)
        caps.eac3 -> AtmosRoutePlan(mode, AtmosOutputPath.HDMI_PASSTHROUGH, digitalOutput = false,
                forcedDevice = "encoded:${dolbyDigitalFlags()}", route = caps.route)
        else -> pcm(mode, caps, unavailable = false)
    }

    /** Compressed audio goes out as is, libvlc takes the formats the sink says that it takes */
    private fun hdmi(mode: AtmosRoutingMode, caps: AtmosCapabilities, unavailable: Boolean) = AtmosRoutePlan(
            mode, AtmosOutputPath.HDMI_PASSTHROUGH, digitalOutput = true, forcedDevice = null, route = caps.route, unavailable = unavailable)

    /** Stereo PCM whatever the output: libvlc mixes down to stereo itself */
    private fun stereo(mode: AtmosRoutingMode, caps: AtmosCapabilities) = AtmosRoutePlan(
            mode, AtmosOutputPath.STEREO_DOWNMIX, digitalOutput = false, forcedDevice = STEREO_DEVICE, route = caps.route)

    /**
     * libvlc decodes and sends PCM, and the libvlc output device is chosen for the output in use:
     *  - an output that takes two channels at most gets the "stereo" device: libvlc mixes 5.1 and 7.1 down to stereo
     *    itself, centre channel (the dialogue) included. Left to follow the outputs, libvlc picks its "pcm" device
     *    (up to 8 channels) as soon as ANY connected output reports compressed codecs, and the downmix is then left to the
     *    platform, which on some devices keeps the front channels only;
     *  - the same output gets the "pcm" device, and 5.1, when the platform spatializer can virtualize it;
     *  - an HDMI sink that takes more than two channels gets the "pcm" device, so that 5.1 / 7.1 PCM reaches it;
     *  - anything else is left to libvlc.
     *
     * @param deviceCanBeSet false when the libvlc output in use has no such devices (OpenSL ES: it only has stereo anyway)
     */
    private fun pcm(mode: AtmosRoutingMode, caps: AtmosCapabilities, unavailable: Boolean, deviceCanBeSet: Boolean = true): AtmosRoutePlan {
        val path: AtmosOutputPath
        val device: String?
        when {
            !deviceCanBeSet -> {
                path = AtmosOutputPath.PCM
                device = null
            }
            caps.stereoOnly && caps.spatializer -> {
                path = AtmosOutputPath.SPATIAL_PCM
                device = MULTICHANNEL_DEVICE
            }
            caps.stereoOnly -> {
                path = AtmosOutputPath.STEREO_DOWNMIX
                device = STEREO_DEVICE
            }
            caps.isHdmi && caps.maxChannels > 2 -> {
                path = AtmosOutputPath.PCM
                device = MULTICHANNEL_DEVICE
            }
            else -> {
                path = AtmosOutputPath.PCM
                device = null
            }
        }
        return AtmosRoutePlan(mode, path, digitalOutput = false, forcedDevice = device, route = caps.route, unavailable = unavailable)
    }

    /**
     * Raw IEC 61937 framing stays off: the device decoder takes the compressed stream if the platform says it can, else it is PCM
     * (as [pcm] decides).
     */
    private fun device(mode: AtmosRoutingMode, caps: AtmosCapabilities, forced: Boolean): AtmosRoutePlan {
        val flags = deviceEncodingFlags(caps)
        return if (flags != 0L) AtmosRoutePlan(mode, AtmosOutputPath.DEVICE_DECODER, digitalOutput = false,
                forcedDevice = "encoded:$flags", route = caps.route)
        else pcm(mode, caps, unavailable = forced)
    }

    /** Dolby Digital and Dolby Digital Plus, the two formats that an E-AC-3 sink takes: the libvlc "encoded:" flags */
    internal fun dolbyDigitalFlags(): Long = (1L shl AudioFormat.ENCODING_AC3) or (1L shl AudioFormat.ENCODING_E_AC3)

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
 * Watches the audio outputs and asks the platform what the output in use can do. It is read again when an output is
 * plugged or unplugged (an [AudioDeviceCallback]), when the HDMI audio plug state changes and when the platform
 * spatializer is switched, and every time the result is logged under the VLC/AtmosRouter tag.
 *
 * Which output the media sound goes to is the platform's answer on Android 13+ (getAudioDevicesForAttributes, the
 * same answer as AudioTrack.getRoutedDevice for a media track, which only exists once libvlc plays), before that the
 * usual priority of the system (Bluetooth, wired, USB, HDMI, speaker) over getDevices(GET_DEVICES_OUTPUTS).
 */
class AtmosCapabilityDetector(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var onChanged: ((AtmosCapabilities) -> Unit)? = null
    private var callback: AudioDeviceCallback? = null
    private var hdmiReceiver: BroadcastReceiver? = null

    /** The Spatializer.OnSpatializerStateChangedListener, an Any so that this class loads whatever the API level */
    private var spatializerListener: Any? = null
    private var pendingReason = "audio outputs changed"
    private val refreshRunnable = Runnable { refresh(pendingReason) }

    @Volatile
    var capabilities = AtmosCapabilities()
        private set

    /**
     * Detects what the current output can do, and keeps doing it whenever an output is plugged or unplugged, the HDMI
     * audio plug state changes or the spatializer is switched.
     *
     * @param listener called on the main thread when what the current output can do has changed
     */
    fun start(listener: (AtmosCapabilities) -> Unit) {
        onChanged = listener
        capabilities = detect()
        Log.i(TAG, "Audio output: ${capabilities.describe()}")
        if (callback != null) return
        val am = audioManager ?: return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = scheduleRefresh("output plugged: ${names(addedDevices)}")
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = scheduleRefresh("output unplugged: ${names(removedDevices)}")
        }
        try {
            am.registerAudioDeviceCallback(cb, mainHandler)
            callback = cb
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot watch the audio outputs", t)
        }
        watchHdmiPlug()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) watchSpatializer(am)
    }

    /** Detects what the current output can do once, without watching the outputs */
    fun detectNow(): AtmosCapabilities = detect()

    fun stop() {
        mainHandler.removeCallbacks(refreshRunnable)
        callback?.let {
            try {
                audioManager?.unregisterAudioDeviceCallback(it)
            } catch (t: Throwable) {
                Log.w(TAG, "Cannot stop watching the audio outputs", t)
            }
        }
        callback = null
        hdmiReceiver?.let {
            try {
                appContext.unregisterReceiver(it)
            } catch (t: Throwable) {
                Log.w(TAG, "Cannot stop watching the HDMI audio plug", t)
            }
        }
        hdmiReceiver = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) unwatchSpatializer()
        onChanged = null
    }

    private fun names(devices: Array<out AudioDeviceInfo>?): String =
            devices?.filter { it.isSink }?.joinToString { "${it.productName} (type ${it.type})" }.orEmpty().ifEmpty { "none" }

    private fun scheduleRefresh(reason: String) {
        pendingReason = reason
        mainHandler.removeCallbacks(refreshRunnable)
        mainHandler.postDelayed(refreshRunnable, REFRESH_DELAY_MS)
    }

    private fun refresh(reason: String) {
        val updated = detect()
        if (updated == capabilities) {
            Log.i(TAG, "Re-evaluated after: $reason, nothing changed")
            return
        }
        Log.i(TAG, "Re-evaluated after: $reason -> ${updated.describe()}")
        capabilities = updated
        onChanged?.invoke(updated)
    }

    /** The HDMI audio plug broadcast also tells when the sink changes what it takes without an output coming or going (ARC, eARC) */
    private fun watchHdmiPlug() {
        if (hdmiReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent == null || intent.action != AudioManager.ACTION_HDMI_AUDIO_PLUG) return
                val plugged = intent.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 0) == 1
                val state = if (plugged) "plugged, channels ${intent.getIntExtra(AudioManager.EXTRA_MAX_CHANNEL_COUNT, 0)}, " +
                        "encodings ${intent.getIntArrayExtra(AudioManager.EXTRA_ENCODINGS)?.joinToString(",") ?: "none"}" else "unplugged"
                scheduleRefresh("HDMI audio $state")
            }
        }
        try {
            appContext.registerReceiverCompat(receiver, IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG), exported = false)
            hdmiReceiver = receiver
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot watch the HDMI audio plug", t)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S_V2)
    private fun watchSpatializer(am: AudioManager) {
        if (spatializerListener != null) return
        try {
            val listener = object : Spatializer.OnSpatializerStateChangedListener {
                override fun onSpatializerEnabledChanged(spat: Spatializer, enabled: Boolean) =
                        scheduleRefresh("spatializer ${if (enabled) "enabled" else "disabled"}")

                override fun onSpatializerAvailableChanged(spat: Spatializer, available: Boolean) =
                        scheduleRefresh("spatializer ${if (available) "available" else "unavailable"}")
            }
            am.spatializer.addOnSpatializerStateChangedListener(appContext.mainExecutor, listener)
            spatializerListener = listener
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot watch the spatializer", t)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S_V2)
    private fun unwatchSpatializer() {
        val listener = spatializerListener as? Spatializer.OnSpatializerStateChangedListener ?: return
        try {
            audioManager?.spatializer?.removeOnSpatializerStateChangedListener(listener)
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot stop watching the spatializer", t)
        }
        spatializerListener = null
    }

    private fun detect(): AtmosCapabilities {
        val am = audioManager ?: return AtmosCapabilities()
        return try {
            val device = currentDevice(am)
            val route = classify(device?.type)
            val maxChannels = device?.channelCounts?.maxOrNull() ?: 0
            // an HDMI sink lists what it takes (its EDID): that counts as much as the platform saying that it can play it directly
            val reported = if (route == AudioRouteType.HDMI) reportedEncodings(device) else emptySet()
            val joc = directSupport(AudioFormat.ENCODING_E_AC3_JOC, AudioFormat.CHANNEL_OUT_5POINT1)
            val ac4 = directSupport(AudioFormat.ENCODING_AC4, AudioFormat.CHANNEL_OUT_5POINT1)
            val trueHd = directSupport(AudioFormat.ENCODING_DOLBY_TRUEHD, AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
            val mat = directSupport(AudioFormat.ENCODING_DOLBY_MAT, AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
            val eac3 = directSupport(AudioFormat.ENCODING_E_AC3, AudioFormat.CHANNEL_OUT_5POINT1)
            val ac3 = directSupport(AudioFormat.ENCODING_AC3, AudioFormat.CHANNEL_OUT_5POINT1)
            AtmosCapabilities(
                    route = route,
                    routeName = device?.productName?.toString()?.trim().orEmpty(),
                    maxChannels = maxChannels,
                    stereoOnly = isStereoOnly(route, maxChannels),
                    eac3Joc = joc != 0 || AudioFormat.ENCODING_E_AC3_JOC in reported,
                    ac4 = ac4 != 0 || AudioFormat.ENCODING_AC4 in reported,
                    trueHd = trueHd != 0 || AudioFormat.ENCODING_DOLBY_TRUEHD in reported,
                    mat = mat != 0 || AudioFormat.ENCODING_DOLBY_MAT in reported,
                    eac3 = eac3 != 0 || AudioFormat.ENCODING_E_AC3 in reported,
                    ac3 = ac3 != 0 || AudioFormat.ENCODING_AC3 in reported,
                    spatializer = spatializerActive(am),
                    support = "E-AC-3 JOC ${supportName(joc)}, AC-4 ${supportName(ac4)}, TrueHD ${supportName(trueHd)}, MAT ${supportName(mat)}, " +
                            "E-AC-3 ${supportName(eac3)}, AC-3 ${supportName(ac3)}" + if (reported.isEmpty()) "" else ", sink says $reported"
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
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, TYPE_HDMI_EARC, AudioDeviceInfo.TYPE_LINE_DIGITAL -> AudioRouteType.HDMI
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_USB_HEADSET -> AudioRouteType.USB
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_AUX_LINE -> AudioRouteType.WIRED
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_HEARING_AID,
        TYPE_BLE_HEADSET, TYPE_BLE_SPEAKER, TYPE_BLE_BROADCAST -> AudioRouteType.BLUETOOTH
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioRouteType.SPEAKER
        else -> AudioRouteType.OTHER
    }

    /** The encodings that [device] lists: getEncodings, and from Android 12 the audio profiles (the audio descriptors of an HDMI sink) */
    private fun reportedEncodings(device: AudioDeviceInfo?): Set<Int> {
        if (device == null) return emptySet()
        val encodings = HashSet<Int>()
        try {
            for (encoding in device.encodings) encodings.add(encoding)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                for (profile in device.audioProfiles) encodings.add(profile.format)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot read the encodings of the audio output", t)
        }
        return encodings
    }

    /**
     * How the platform takes [encoding] on the output in use: 0 not at all, else [DIRECT_OFFLOAD] (the audio DSP of the
     * device decodes it) and / or [DIRECT_BITSTREAM] (it goes on to the sink as it is), or [DIRECT_ANY] before Android 13.
     */
    private fun directSupport(encoding: Int, channelMask: Int): Int {
        return try {
            val format = AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(PROBE_SAMPLE_RATE)
                    .setChannelMask(channelMask)
                    .build()
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> directSupportApi33(format)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> directSupportApi29(format)
                else -> 0
            }
        } catch (t: Throwable) {
            0
        }
    }

    /** AudioManager.getDirectPlaybackSupport is a static method (Android 13 and later) */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun directSupportApi33(format: AudioFormat): Int =
            AudioManager.getDirectPlaybackSupport(format, MEDIA_ATTRIBUTES) and (DIRECT_OFFLOAD or DIRECT_BITSTREAM)

    /** AudioTrack.isDirectPlaybackSupported (Android 10 to 12; deprecated since Android 13 for the method above) */
    @RequiresApi(Build.VERSION_CODES.Q)
    @Suppress("DEPRECATION")
    private fun directSupportApi29(format: AudioFormat): Int =
            if (AudioTrack.isDirectPlaybackSupported(format, MEDIA_ATTRIBUTES)) DIRECT_ANY else 0

    private fun supportName(flags: Int): String {
        if (flags == 0) return "no"
        val parts = ArrayList<String>()
        if ((flags and DIRECT_BITSTREAM) != 0) parts.add("bitstream")
        if ((flags and DIRECT_OFFLOAD) != 0) parts.add("offload")
        if ((flags and DIRECT_ANY) != 0) parts.add("yes")
        return parts.joinToString("+")
    }

    /** Is the platform spatializer on, and able to virtualize 5.1 PCM media sound on the output in use? (Android 12L and later) */
    private fun spatializerActive(am: AudioManager): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S_V2) return false
        return try {
            spatializerCanVirtualize(am)
        } catch (t: Throwable) {
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.S_V2)
    private fun spatializerCanVirtualize(am: AudioManager): Boolean {
        val spatializer = am.spatializer
        if (!spatializer.isAvailable || !spatializer.isEnabled) return false
        val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(PROBE_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
                .build()
        return spatializer.canBeSpatialized(MEDIA_ATTRIBUTES, format)
    }

    companion object {
        private val MEDIA_ATTRIBUTES = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
    }
}
