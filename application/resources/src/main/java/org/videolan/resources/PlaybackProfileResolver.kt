/*
 * ************************************************************************
 *  PlaybackProfileResolver.kt
 * *************************************************************************
 * E-VLC: decides how a video is played on this device.
 *
 *  - the profile tier: A (Dolby Vision bridge), B (standard libvlc) or C (compatibility GPU profile)
 *  - the hardware acceleration tier: Full, Decoding or Software
 *
 * What the user chose in the settings always wins over what the device would get by default.
 * Every decision is logged under VLC/CompatProfile.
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

package org.videolan.resources

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import org.videolan.tools.KEY_AOUT
import org.videolan.tools.KEY_HARDWARE_ACCELERATION
import org.videolan.tools.KEY_PLAYBACK_PROFILE
import org.videolan.tools.KEY_VIDEO_MATCH_FRAME_RATE
import org.videolan.tools.Settings
import java.util.Locale

/** What the user chose with the "evlc_playback_profile" setting */
enum class PlaybackProfileMode(val prefValue: String) {
    /** The profile follows the device */
    AUTO("auto"),

    /** Plain libvlc, none of the device specific defaults and no Dolby Vision bridge */
    STANDARD("standard"),

    /** The compatibility GPU profile, whatever the device is */
    COMPAT("compat");

    companion object {
        fun fromPref(value: String?) = PlaybackProfileMode.entries.firstOrNull { it.prefValue == value } ?: AUTO
    }
}

enum class ProfileTier(val label: String) {
    DOLBY_VISION_BRIDGE("A/DolbyVisionBridge"),
    STANDARD_LIBVLC("B/StandardLibVlc"),
    COMPAT_GPU("C/CompatGpuProfile")
}

enum class AccelerationTier(val label: String) {
    /** Hardware decoding straight onto the screen surface (zero-copy direct rendering) */
    FULL("Full"),

    /** Hardware decoding, the pictures are not rendered straight by the decoder: steadier on midrange chips */
    DECODING("Decoding"),

    /** Decoded by the CPU */
    SOFTWARE("Software")
}

/** What is known about the video of a media before it plays */
data class MediaVideoInfo(val dolbyVision: DolbyVisionInfo? = null, val width: Int = 0, val height: Int = 0)

/**
 * What the device itself calls for, whatever the media.
 *
 * @property vout libvlc video output modules to default to, null to leave libvlc's choice
 * @property preferredResolution the resolution adaptive streams default to, null to leave it
 */
data class DeviceProfile(
        val tier: ProfileTier,
        val acceleration: AccelerationTier,
        val vout: String?,
        val preferredResolution: Int?,
        val matchRefreshRate: Boolean,
        val reason: String
)

/** What [PlaybackProfileResolver.resolve] decided for one media */
data class PlaybackProfile(val tier: ProfileTier, val device: DeviceProfile, val acceleration: AccelerationTier, val reason: String)

/** How the hardware acceleration of one media is set: [manual] when it comes from the user's settings */
data class AccelerationChoice(val tier: AccelerationTier, val manual: Boolean, val reason: String)

internal enum class GpuFamily { ADRENO, MALI_HIGH, MALI, POWERVR, APPLE, OTHER, UNKNOWN }

object PlaybackProfileResolver {
    const val TAG = "VLC/CompatProfile"

    // MediaCodecInfo.CodecProfileLevel.DolbyVisionProfile* flags, spelled out so that they can be named whatever the API level
    private const val DV_PROFILE_DVHE_STN = 0x20 // profile 5
    private const val DV_PROFILE_DVHE_ST = 0x100 // profile 8

    // the values of the "hardware_acceleration" setting
    private const val HW_AUTOMATIC = -1
    private const val HW_DISABLED = 0
    private const val HW_DECODING = 1
    private const val HW_FULL = 2

    /** Pictures bigger than this (4K and a bit) are not left to direct rendering, whatever the hardware */
    private const val DIRECT_RENDERING_MAX_PIXELS = 4096L * 2304L

    private val IMG_GPU = Regex("\\bimg\\b")
    private val MALI_MODEL = Regex("g(\\d+)")
    private val MEDIATEK_CHIP = Regex("\\bmt\\d{4}")

    private val logged = HashSet<String>()

    // ---- settings

    fun mode(prefs: SharedPreferences): PlaybackProfileMode = PlaybackProfileMode.fromPref(prefs.getString(KEY_PLAYBACK_PROFILE, null))

    // ---- the device

    /** What the device calls for. Cheap enough to be asked at every use. */
    fun deviceProfile(context: Context, prefs: SharedPreferences = Settings.getInstance(context)): DeviceProfile {
        val caps = DeviceCapabilityParser.get(context)
        val mode = mode(prefs)
        val profile = deviceProfile(caps, mode)
        logOnce("device: ${caps.describe()}")
        logOnce("profile=${profile.tier.label} (setting: ${mode.prefValue}) acceleration=${profile.acceleration.label}" +
                " vout=${profile.vout ?: "libvlc default"} resolution=${profile.preferredResolution ?: "libvlc default"}" +
                " refreshMatching=${profile.matchRefreshRate} because ${profile.reason}")
        return profile
    }

    internal fun deviceProfile(caps: DeviceCapabilities, mode: PlaybackProfileMode): DeviceProfile {
        if (mode == PlaybackProfileMode.STANDARD) {
            return DeviceProfile(ProfileTier.STANDARD_LIBVLC, AccelerationTier.FULL, null, null, false, "the standard profile is chosen in the settings")
        }
        val hw = caps.hardware
        val gpu = gpuFamily(hw.glRenderer)
        val mediaTek = isMediaTek(hw)
        val reasons = ArrayList<String>()
        if (mode == PlaybackProfileMode.COMPAT) reasons.add("the compatibility profile is chosen in the settings")
        val powerVr = gpu == GpuFamily.POWERVR
        if (powerVr) reasons.add("PowerVR/IMG GPU (${hw.glRenderer})")
        // a MediaTek chip is a midrange or older one unless it carries one of the big Mali / Immortalis GPUs
        val mediaTekMidrange = mediaTek && gpu != GpuFamily.MALI_HIGH
        if (mediaTekMidrange) reasons.add("MediaTek chip (${hw.socModel.ifBlank { hw.hardware }})")
        // a 1080p panel gains nothing from more, unless the GPU is known to be one that copes (Adreno, big Mali, Apple)
        val panelCap = caps.display.shortSide in 1..1080 && (gpu == GpuFamily.UNKNOWN || gpu == GpuFamily.OTHER || gpu == GpuFamily.MALI)
        if (panelCap) reasons.add("${caps.display.shortSide}p panel")

        if (mode == PlaybackProfileMode.AUTO && !powerVr && !mediaTekMidrange && !panelCap) {
            return DeviceProfile(ProfileTier.STANDARD_LIBVLC, AccelerationTier.FULL, null, null, false,
                    "the hardware copes (GPU: ${hw.glRenderer.ifBlank { "unknown" }})")
        }
        val decoding = mode == PlaybackProfileMode.COMPAT || powerVr || mediaTekMidrange
        return DeviceProfile(
                tier = ProfileTier.COMPAT_GPU,
                acceleration = if (decoding) AccelerationTier.DECODING else AccelerationTier.FULL,
                vout = "gles2,none",
                preferredResolution = 1080,
                matchRefreshRate = true,
                reason = reasons.joinToString(", "))
    }

    internal fun gpuFamily(renderer: String): GpuFamily {
        val r = renderer.lowercase(Locale.ROOT)
        return when {
            r.isBlank() -> GpuFamily.UNKNOWN
            "adreno" in r -> GpuFamily.ADRENO
            "immortalis" in r -> GpuFamily.MALI_HIGH
            "mali" in r -> if (isBigMali(r)) GpuFamily.MALI_HIGH else GpuFamily.MALI
            "apple" in r -> GpuFamily.APPLE
            "powervr" in r || "imagination" in r || IMG_GPU.containsMatchIn(r) -> GpuFamily.POWERVR
            else -> GpuFamily.OTHER
        }
    }

    /** Mali-G76 to G79 and the G610 and later (G710, G715, G720...) are the big ones */
    private fun isBigMali(renderer: String): Boolean {
        val number = MALI_MODEL.find(renderer)?.groupValues?.get(1)?.toIntOrNull() ?: return false
        return number in 76..79 || number >= 610
    }

    internal fun isMediaTek(hw: DeviceHardware): Boolean {
        val text = "${hw.socManufacturer} ${hw.hardware} ${hw.socModel}".lowercase(Locale.ROOT)
        return "mediatek" in text || "dimensity" in text || "helio" in text || MEDIATEK_CHIP.containsMatchIn(text)
    }

    // ---- one media

    /** Which profile tier a media with [info] plays in. A media that is not known (a stream, a file that cannot be read) gets the device's. */
    fun resolve(context: Context, info: MediaVideoInfo?, prefs: SharedPreferences = Settings.getInstance(context)): PlaybackProfile {
        val caps = DeviceCapabilityParser.get(context)
        val profile = resolve(caps, mode(prefs), info)
        Log.i(TAG, "media: tier=${profile.tier.label} acceleration=${profile.acceleration.label}" +
                " dolbyVision=${info?.dolbyVision?.describe() ?: "none"} because ${profile.reason}")
        return profile
    }

    internal fun resolve(caps: DeviceCapabilities, mode: PlaybackProfileMode, info: MediaVideoInfo?): PlaybackProfile {
        val device = deviceProfile(caps, mode)
        val dv = info?.dolbyVision
        if (mode == PlaybackProfileMode.AUTO && dv != null) {
            val why = dolbyVisionBridgeRefusal(caps, info, dv)
            if (why == null) {
                return PlaybackProfile(ProfileTier.DOLBY_VISION_BRIDGE, device, AccelerationTier.FULL,
                        "single layer Dolby Vision ${dv.describe()}, the screen and a hardware decoder take it")
            }
            return PlaybackProfile(device.tier, device, device.acceleration, "Dolby Vision ${dv.describe()} is played as ${device.tier.label}: $why")
        }
        return PlaybackProfile(device.tier, device, device.acceleration, device.reason)
    }

    /**
     * Whether the Dolby Vision bridge can take a media: a single layer profile 5 or 8, a screen that shows Dolby Vision
     * and a hardware Dolby Vision decoder for that profile and picture size.
     *
     * @return null if it can, else why it cannot
     */
    internal fun dolbyVisionBridgeRefusal(caps: DeviceCapabilities, info: MediaVideoInfo, dv: DolbyVisionInfo): String? {
        if (dv.dualLayer) return "it has an enhancement layer (profile ${dv.profile}), libvlc plays its base layer"
        val codecProfile = when (dv.profile) {
            5 -> DV_PROFILE_DVHE_STN
            8 -> DV_PROFILE_DVHE_ST
            else -> return "profile ${dv.profile} is not a single layer profile 5 or 8"
        }
        if (!caps.display.supportsDolbyVision) return "the screen does not take Dolby Vision"
        val width = if (info.width > 0) info.width else dv.maxWidth
        val height = if (info.height > 0) info.height else dv.maxHeight
        if (!caps.hasDolbyVisionDecoder(codecProfile, width, height)) return "no hardware Dolby Vision decoder takes profile ${dv.profile} at ${width}x$height"
        return null
    }

    /** Can this device play any Dolby Vision media through the bridge at all? When not, files are not even probed. */
    fun bridgePossible(context: Context, prefs: SharedPreferences = Settings.getInstance(context)): Boolean {
        if (mode(prefs) != PlaybackProfileMode.AUTO) return false
        val caps = DeviceCapabilityParser.get(context)
        return caps.display.supportsDolbyVision && caps.hasAnyDolbyVisionDecoder
    }

    // ---- hardware acceleration

    /**
     * Full, Decoding or Software for one media. A choice made in the settings is kept as it is; else the device decides:
     * Full where direct rendering is stable (Adreno, Apple, big Mali), Decoding on the midrange MediaTek and PowerVR
     * devices and for pictures beyond what direct rendering is trusted with. Software only when the hardware failed for this media
     * ([noHardware]) or when the user chose it.
     *
     * @param width the picture width if it is known, else 0
     */
    fun accelerationFor(context: Context, prefs: SharedPreferences, noHardware: Boolean, width: Int, height: Int): AccelerationChoice {
        val userValue = try {
            Integer.parseInt(prefs.getString(KEY_HARDWARE_ACCELERATION, "$HW_AUTOMATIC")!!)
        } catch (e: Exception) {
            HW_AUTOMATIC
        }
        val caps = if (noHardware || userValue != HW_AUTOMATIC) null else DeviceCapabilityParser.get(context)
        val choice = accelerationTier(caps, mode(prefs), userValue, noHardware, width, height)
        Log.i(TAG, "acceleration=${choice.tier.label}${if (choice.manual) " (settings)" else ""} because ${choice.reason}")
        return choice
    }

    internal fun accelerationTier(caps: DeviceCapabilities?, mode: PlaybackProfileMode, userValue: Int, noHardware: Boolean, width: Int, height: Int): AccelerationChoice {
        if (noHardware) return AccelerationChoice(AccelerationTier.SOFTWARE, false, "hardware decoding failed or is switched off for this media")
        when (userValue) {
            HW_DISABLED -> return AccelerationChoice(AccelerationTier.SOFTWARE, true, "chosen in the settings")
            HW_DECODING -> return AccelerationChoice(AccelerationTier.DECODING, true, "chosen in the settings")
            HW_FULL -> return AccelerationChoice(AccelerationTier.FULL, true, "chosen in the settings")
        }
        if (caps == null) return AccelerationChoice(AccelerationTier.FULL, false, "the hardware is not known")
        val device = deviceProfile(caps, mode)
        if (device.acceleration == AccelerationTier.FULL && width.toLong() * height.toLong() > DIRECT_RENDERING_MAX_PIXELS) {
            return AccelerationChoice(AccelerationTier.DECODING, false, "a ${width}x$height picture is beyond what direct rendering is trusted with")
        }
        return AccelerationChoice(device.acceleration, false, device.reason)
    }

    // ---- AV1

    /**
     * Why an AV1 stream should be played by software (dav1d) and not by the hardware, or null to leave libvlc's choice.
     * Only for a device that has hardware AV1 decoders (a device without any is already played by dav1d), and when none of them
     * takes this picture size and rate as it declares itself: libvlc opens such a stream with the hardware decoder all the same on
     * some chips, and the picture drops frames. A decoder that declares more than it does cannot be found out from here.
     * The setting of the hardware acceleration wins when it was changed from automatic.
     *
     * @param frameRate the pictures a second, 0 when it is not known
     */
    fun av1SoftwareReason(context: Context, prefs: SharedPreferences, width: Int, height: Int, frameRate: Float): String? {
        val userValue = try {
            Integer.parseInt(prefs.getString(KEY_HARDWARE_ACCELERATION, "$HW_AUTOMATIC")!!)
        } catch (e: Exception) {
            HW_AUTOMATIC
        }
        if (userValue != HW_AUTOMATIC) return null
        val reason = av1SoftwareReason(DeviceCapabilityParser.get(context), width, height, frameRate)
        if (reason != null) Log.i(TAG, "AV1: $reason")
        return reason
    }

    internal fun av1SoftwareReason(caps: DeviceCapabilities, width: Int, height: Int, frameRate: Float): String? {
        val decoders = caps.decoders(DeviceCapabilityParser.MIME_AV1)
        if (decoders.isEmpty()) return null
        // a decoder whose limits could not be read is not held against this stream: libvlc's choice stays
        if (decoders.any { it.maxWidth <= 0 || it.maxHeight <= 0 || (it.supportsSize(width, height) && it.supportsPixelRate(width, height, frameRate)) }) return null
        val best = decoders.maxByOrNull { it.maxWidth.toLong() * it.maxHeight.toLong() }
        return "no hardware AV1 decoder takes ${width}x$height at ${"%.1f".format(Locale.ROOT, frameRate)} fps" +
                (best?.let { " (the biggest, ${it.name}, declares ${it.maxWidth}x${it.maxHeight} at ${it.maxFrameRate} fps)" } ?: "")
    }

    // ---- refresh rate

    /** Should the refresh rate of the screen follow the frame rate of the video? On unless the standard profile is chosen, by default on the compatibility one. */
    fun matchFrameRate(context: Context, prefs: SharedPreferences = Settings.getInstance(context)): Boolean {
        // the box of the settings can only be on if the user ticked it
        if (prefs.getBoolean(KEY_VIDEO_MATCH_FRAME_RATE, false)) return true
        return deviceProfile(context, prefs).matchRefreshRate
    }

    // ---- audio output

    /** The libvlc short name of the AudioTrack audio output */
    const val AOUT_AUDIOTRACK_NAME = "audiotrack"

    /**
     * The libvlc audio output the player is given when the audio output setting was left alone: AudioTrack on Android 13
     * and later, nothing before (libvlc picks: AAudio for PCM, AudioTrack for compressed audio).
     * AudioTrack is the libvlc output that can send compressed audio out, which AAudio cannot. A choice of the user
     * (OpenSL ES) is not decided here, see VLCOptions.getAout.
     *
     * @return the name of the output, null to leave it to libvlc
     */
    fun defaultAudioOutput(sdkInt: Int = Build.VERSION.SDK_INT): String? =
            if (sdkInt >= Build.VERSION_CODES.TIRAMISU) AOUT_AUDIOTRACK_NAME else null

    /** What the settings show for the audio output in use */
    private fun describeAudioOutput(prefs: SharedPreferences): String {
        val aout = VLCOptions.getAout(prefs) ?: return "libvlc automatic (AAudio for PCM, AudioTrack for compressed audio)"
        if (aout != AOUT_AUDIOTRACK_NAME) return aout
        return if (defaultAudioOutput() != null && prefs.getString(KEY_AOUT, "0") != "1") "AudioTrack (default from Android 13)" else "AudioTrack"
    }

    // ---- what the settings show

    /** A line for the video settings that says what was decided for this device, so that it can be checked without a log */
    fun describe(context: Context, prefs: SharedPreferences = Settings.getInstance(context)): String {
        val caps = DeviceCapabilityParser.get(context)
        val mode = mode(prefs)
        val device = deviceProfile(caps, mode)
        val bridge = if (mode == PlaybackProfileMode.AUTO && caps.display.supportsDolbyVision && caps.hasAnyDolbyVisionDecoder) "available" else "not available"
        return "${device.tier.label} (acceleration: ${device.acceleration.label}, " +
                "video output: ${device.vout ?: "libvlc default"}, resolution: ${device.preferredResolution?.let { "${it}p" } ?: "libvlc default"}, " +
                "refresh rate matching: ${if (device.matchRefreshRate) "on" else "off"}, Dolby Vision bridge: $bridge)\n" +
                "GPU: ${caps.hardware.glRenderer.ifBlank { "unknown" }} - chip: ${caps.hardware.socManufacturer} ${caps.hardware.socModel}".trim() +
                "\nScreen: ${caps.display.describe()}" +
                "\nAudio output: ${describeAudioOutput(prefs)}"
    }

    private fun logOnce(message: String) {
        val first = synchronized(logged) { logged.add(message) }
        if (first) Log.i(TAG, message)
    }
}
