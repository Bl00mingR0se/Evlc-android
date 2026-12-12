/*
 * ************************************************************************
 *  DeviceCapabilityParser.kt
 * *************************************************************************
 * E-VLC: finds out what the phone (or TV), its screen and its video decoders can do.
 * The slow part (the GPU and the list of decoders) is read once per Android build and kept
 * in the preferences, keyed by Build.FINGERPRINT. The screen is read each time, as it can change
 * (another display, another resolution, an HDMI sink that does or does not take Dolby Vision).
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
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import android.util.Log
import android.view.Display
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

private const val TAG = "VLC/CompatProfile"

/** One mode (size and refresh rate) the screen can be set to */
data class DisplayModeInfo(val width: Int, val height: Int, val refreshRate: Float)

/** What the screen in use can show */
data class DisplayCapabilities(
        val width: Int = 0,
        val height: Int = 0,
        val refreshRate: Float = 60f,
        val modes: List<DisplayModeInfo> = emptyList(),
        /** Display.HdrCapabilities.HDR_TYPE_* the screen takes */
        val hdrTypes: Set<Int> = emptySet()
) {
    val supportsDolbyVision get() = DeviceCapabilityParser.HDR_TYPE_DOLBY_VISION in hdrTypes
    val supportsHdr10 get() = DeviceCapabilityParser.HDR_TYPE_HDR10 in hdrTypes
    val supportsHdr10Plus get() = DeviceCapabilityParser.HDR_TYPE_HDR10_PLUS in hdrTypes
    val supportsHlg get() = DeviceCapabilityParser.HDR_TYPE_HLG in hdrTypes

    /** The shorter side of the panel, 1080 for a Full HD one whatever its orientation */
    val shortSide get() = if (width > 0 && height > 0) minOf(width, height) else 0
    val maxRefreshRate get() = modes.maxOfOrNull { it.refreshRate } ?: refreshRate

    /** The distinct refresh rates of the modes that have the size of the current one, lowest first */
    val refreshRates: List<Float>
        get() = modes.filter { it.width == width && it.height == height }.map { it.refreshRate }.distinct().sorted()

    fun describe(): String = "${width}x$height@${"%.1f".format(Locale.ROOT, refreshRate)}Hz" +
            " modes=${modes.size} maxRate=${"%.1f".format(Locale.ROOT, maxRefreshRate)}Hz hdr=${hdrTypes.sorted()}"
}

/** One video decoder of the device, for one of the media types the profile resolver cares about */
data class VideoDecoderInfo(
        val name: String,
        val mime: String,
        val hardware: Boolean,
        /** MediaCodecInfo.CodecProfileLevel profile and level pairs the decoder lists */
        val profileLevels: List<Pair<Int, Int>>,
        val maxWidth: Int,
        val maxHeight: Int,
        val maxFrameRate: Int,
        val maxBitrate: Int
) {
    fun supportsProfile(profile: Int) = profileLevels.any { it.first == profile }

    /** Is a picture of that size inside what the decoder was found to take (in either orientation)? */
    fun supportsSize(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return true
        val longSide = maxOf(width, height)
        val shortSide = minOf(width, height)
        return longSide <= maxOf(maxWidth, maxHeight) && shortSide <= minOf(maxWidth, maxHeight)
    }

    /**
     * Does the decoder declare enough speed for [frameRate] pictures a second of that size? It declares its frame rate for its
     * biggest picture ([maxWidth] x [maxHeight] at [maxFrameRate]): what a second of that picture costs is what it can do in a
     * second of smaller pictures too. A size or a rate that is not known (0) is not held against the decoder.
     */
    fun supportsPixelRate(width: Int, height: Int, frameRate: Float): Boolean {
        if (width <= 0 || height <= 0 || frameRate <= 0f || maxWidth <= 0 || maxHeight <= 0 || maxFrameRate <= 0) return true
        val wanted = width.toDouble() * height.toDouble() * frameRate.toDouble()
        val offered = maxWidth.toDouble() * maxHeight.toDouble() * maxFrameRate.toDouble()
        return wanted <= offered
    }
}

/** The part of the device that does not change until the next Android update: kept in the preferences */
data class DeviceHardware(
        val fingerprint: String = "",
        val sdkInt: Int = 0,
        val socManufacturer: String = "",
        val socModel: String = "",
        val hardware: String = "",
        val glRenderer: String = "",
        val glVendor: String = "",
        val glVersion: String = "",
        val decoders: List<VideoDecoderInfo> = emptyList()
)

/** Everything [DeviceCapabilityParser] found out */
data class DeviceCapabilities(val hardware: DeviceHardware, val display: DisplayCapabilities) {

    /** The hardware decoders for [mime], the software ones as well when [hardwareOnly] is false */
    fun decoders(mime: String, hardwareOnly: Boolean = true): List<VideoDecoderInfo> =
            hardware.decoders.filter { it.mime.equals(mime, ignoreCase = true) && (it.hardware || !hardwareOnly) }

    /**
     * Is there a hardware Dolby Vision decoder that takes [profile] (a MediaCodecInfo.CodecProfileLevel.DolbyVisionProfile*
     * flag) for a picture of that size? A size of 0 is not known and not held against the decoder.
     */
    fun hasDolbyVisionDecoder(profile: Int, width: Int = 0, height: Int = 0): Boolean =
            decoders(DeviceCapabilityParser.MIME_DOLBY_VISION).any { it.supportsProfile(profile) && it.supportsSize(width, height) }

    /** Is there any hardware Dolby Vision decoder at all? */
    val hasAnyDolbyVisionDecoder get() = decoders(DeviceCapabilityParser.MIME_DOLBY_VISION).isNotEmpty()

    fun describe(): String = "sdk=${hardware.sdkInt} soc=${hardware.socManufacturer}/${hardware.socModel} hw=${hardware.hardware}" +
            " gl=\"${hardware.glRenderer}\" display=${display.describe()}" +
            " dvDecoders=${decoders(DeviceCapabilityParser.MIME_DOLBY_VISION).size}" +
            " hevcDecoders=${decoders(DeviceCapabilityParser.MIME_HEVC).size}" +
            " av1Decoders=${decoders(DeviceCapabilityParser.MIME_AV1).size}"
}

object DeviceCapabilityParser {
    const val MIME_DOLBY_VISION = "video/dolby-vision"
    const val MIME_HEVC = "video/hevc"
    const val MIME_AV1 = "video/av01"

    // Display.HdrCapabilities.HDR_TYPE_*, spelled out so that they can be used whatever the API level
    const val HDR_TYPE_DOLBY_VISION = 1
    const val HDR_TYPE_HDR10 = 2
    const val HDR_TYPE_HLG = 3
    const val HDR_TYPE_HDR10_PLUS = 4

    private const val PREFS = "evlc_device_capabilities"
    private const val KEY_VERSION = "version"
    private const val KEY_FINGERPRINT = "fingerprint"
    private const val KEY_JSON = "hardware"
    private const val KEY_GL_PROBE = "gl_probe_fingerprint"
    private const val CACHE_VERSION = 1

    private val WANTED_MIMES = setOf(MIME_DOLBY_VISION, MIME_HEVC, MIME_AV1)

    /** The sizes tried, biggest first, to find out the biggest picture a decoder takes */
    private val PROBE_SIZES = listOf(7680 to 4320, 4096 to 2304, 3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720)

    private val lock = Any()

    @Volatile
    private var hardwareCache: DeviceHardware? = null

    /** What the device can do. Never throws: what cannot be found out is left empty. */
    fun get(context: Context): DeviceCapabilities {
        val app = context.applicationContext ?: context
        return DeviceCapabilities(hardware(app), readDisplay(app))
    }

    /** Reads (or loads) the part that is kept in the preferences. Meant for a background thread at the first start. */
    fun warmUp(context: Context) {
        try {
            hardware(context.applicationContext ?: context)
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot read the device capabilities", t)
        }
    }

    private fun hardware(context: Context): DeviceHardware {
        hardwareCache?.let { return it }
        return synchronized(lock) { hardwareLocked(context) }
    }

    private fun hardwareLocked(context: Context): DeviceHardware {
        hardwareCache?.let { return it }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        loadCached(prefs)?.let {
            hardwareCache = it
            return it
        }
        val read = try {
            readHardware(prefs)
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot read the hardware", t)
            DeviceHardware(fingerprint = Build.FINGERPRINT.orEmpty(), sdkInt = Build.VERSION.SDK_INT)
        }
        try {
            prefs.edit()
                    .putInt(KEY_VERSION, CACHE_VERSION)
                    .putString(KEY_FINGERPRINT, read.fingerprint)
                    .putString(KEY_JSON, hardwareToJson(read).toString())
                    .apply()
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot keep the hardware in the preferences", t)
        }
        Log.i(TAG, "Device read: ${DeviceCapabilities(read, DisplayCapabilities()).describe()}")
        hardwareCache = read
        return read
    }

    private fun loadCached(prefs: android.content.SharedPreferences): DeviceHardware? = try {
        if (prefs.getInt(KEY_VERSION, 0) != CACHE_VERSION || prefs.getString(KEY_FINGERPRINT, null) != Build.FINGERPRINT.orEmpty()) null
        else prefs.getString(KEY_JSON, null)?.let { hardwareFromJson(JSONObject(it)) }
    } catch (t: Throwable) {
        null
    }

    private fun readHardware(prefs: android.content.SharedPreferences): DeviceHardware {
        val fingerprint = Build.FINGERPRINT.orEmpty()
        var socManufacturer = ""
        var socModel = ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            socManufacturer = Build.SOC_MANUFACTURER.orEmpty()
            socModel = Build.SOC_MODEL.orEmpty()
        }
        val gl = readGles(prefs, fingerprint)
        return DeviceHardware(
                fingerprint = fingerprint,
                sdkInt = Build.VERSION.SDK_INT,
                socManufacturer = socManufacturer,
                socModel = socModel,
                hardware = Build.HARDWARE.orEmpty(),
                glRenderer = gl[0],
                glVendor = gl[1],
                glVersion = gl[2],
                decoders = readDecoders()
        )
    }

    /**
     * The GL renderer string needs a GL context. A throw-away one is made on a pixel buffer. A vendor driver that
     * takes the process down while doing so would do it at every start: the attempt is marked in the preferences before
     * it is made, and not tried again for this build of Android if the mark is still there.
     *
     * @return renderer, vendor and version, empty strings when they could not be read
     */
    private fun readGles(prefs: android.content.SharedPreferences, fingerprint: String): Array<String> {
        val none = arrayOf("", "", "")
        if (prefs.getString(KEY_GL_PROBE, null) == fingerprint) {
            Log.w(TAG, "The GL probe did not finish at an earlier start: not tried again")
            return none
        }
        prefs.edit().putString(KEY_GL_PROBE, fingerprint).commit()
        val result = queryGles() ?: none
        prefs.edit().remove(KEY_GL_PROBE).commit()
        return result
    }

    private fun queryGles(): Array<String>? {
        var display = EGL14.EGL_NO_DISPLAY
        var surface = EGL14.EGL_NO_SURFACE
        var eglContext = EGL14.EGL_NO_CONTEXT
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return null
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null
            val configAttributes = intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE)
            val configs = arrayOfNulls<EGLConfig>(1)
            val configCount = IntArray(1)
            if (!EGL14.eglChooseConfig(display, configAttributes, 0, configs, 0, 1, configCount, 0) || configCount[0] <= 0) return null
            val config = configs[0] ?: return null
            surface = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            eglContext = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            if (surface == EGL14.EGL_NO_SURFACE || eglContext == EGL14.EGL_NO_CONTEXT) return null
            if (!EGL14.eglMakeCurrent(display, surface, surface, eglContext)) return null
            return arrayOf(
                    GLES20.glGetString(GLES20.GL_RENDERER).orEmpty(),
                    GLES20.glGetString(GLES20.GL_VENDOR).orEmpty(),
                    GLES20.glGetString(GLES20.GL_VERSION).orEmpty())
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot read the GL renderer", t)
            return null
        } finally {
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext)
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                    // the display is not terminated: it is shared with whatever else in the process uses EGL
                }
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun readDecoders(): List<VideoDecoderInfo> {
        val result = ArrayList<VideoDecoderInfo>()
        val infos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot list the codecs", t)
            return result
        }
        for (info in infos) {
            if (info.isEncoder || info.name.endsWith(".secure")) continue
            for (type in info.supportedTypes) {
                val mime = type.lowercase(Locale.ROOT)
                if (mime !in WANTED_MIMES) continue
                try {
                    result.add(readDecoder(info, type, mime))
                } catch (t: Throwable) {
                    Log.w(TAG, "Cannot read the decoder ${info.name} for $mime", t)
                }
            }
        }
        return result
    }

    private fun readDecoder(info: MediaCodecInfo, type: String, mime: String): VideoDecoderInfo {
        val capabilities = info.getCapabilitiesForType(type)
        val profileLevels = capabilities.profileLevels.map { it.profile to it.level }.distinct()
        var maxWidth = 0
        var maxHeight = 0
        var maxFrameRate = 0
        var maxBitrate = 0
        val video = capabilities.videoCapabilities
        if (video != null) {
            for ((w, h) in PROBE_SIZES) {
                if (video.isSizeSupported(w, h)) {
                    maxWidth = w
                    maxHeight = h
                    break
                }
            }
            if (maxWidth > 0) {
                maxFrameRate = try {
                    video.getSupportedFrameRatesFor(maxWidth, maxHeight).upper.toInt()
                } catch (e: IllegalArgumentException) {
                    0
                }
            }
            maxBitrate = try {
                video.bitrateRange.upper
            } catch (e: Exception) {
                0
            }
        }
        return VideoDecoderInfo(info.name, mime, isHardware(info), profileLevels, maxWidth, maxHeight, maxFrameRate, maxBitrate)
    }

    private fun isHardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return info.isHardwareAccelerated && !info.isSoftwareOnly
        val name = info.name.lowercase(Locale.ROOT)
        return !(name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.startsWith("omx.ffmpeg.") || name.contains(".sw."))
    }

    /** The screen as it is now. Not kept: it follows the display or the TV that is connected. */
    @Suppress("DEPRECATION")
    private fun readDisplay(context: Context): DisplayCapabilities {
        return try {
            val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return DisplayCapabilities()
            val display = manager.getDisplay(Display.DEFAULT_DISPLAY) ?: return DisplayCapabilities()
            val mode = display.mode
            val modes = display.supportedModes.map { DisplayModeInfo(it.physicalWidth, it.physicalHeight, it.refreshRate) }
            val hdr = HashSet<Int>()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                display.hdrCapabilities?.supportedHdrTypes?.forEach { hdr.add(it) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                mode?.supportedHdrTypes?.forEach { hdr.add(it) }
            }
            DisplayCapabilities(
                    width = mode?.physicalWidth ?: 0,
                    height = mode?.physicalHeight ?: 0,
                    refreshRate = mode?.refreshRate ?: display.refreshRate,
                    modes = modes,
                    hdrTypes = hdr)
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot read the display", t)
            DisplayCapabilities()
        }
    }

    // ---- what is kept in the preferences

    private fun hardwareToJson(hw: DeviceHardware): JSONObject = JSONObject().apply {
        put("fingerprint", hw.fingerprint)
        put("sdk", hw.sdkInt)
        put("socManufacturer", hw.socManufacturer)
        put("socModel", hw.socModel)
        put("hardware", hw.hardware)
        put("glRenderer", hw.glRenderer)
        put("glVendor", hw.glVendor)
        put("glVersion", hw.glVersion)
        put("decoders", JSONArray().also { array ->
            hw.decoders.forEach { d ->
                array.put(JSONObject().apply {
                    put("name", d.name)
                    put("mime", d.mime)
                    put("hw", d.hardware)
                    put("levels", JSONArray().also { levels -> d.profileLevels.forEach { levels.put(JSONArray().put(it.first).put(it.second)) } })
                    put("w", d.maxWidth)
                    put("h", d.maxHeight)
                    put("fps", d.maxFrameRate)
                    put("bps", d.maxBitrate)
                })
            }
        })
    }

    private fun hardwareFromJson(json: JSONObject): DeviceHardware {
        val decoders = ArrayList<VideoDecoderInfo>()
        val array = json.optJSONArray("decoders") ?: JSONArray()
        for (i in 0 until array.length()) {
            val d = array.getJSONObject(i)
            val levels = ArrayList<Pair<Int, Int>>()
            val levelArray = d.optJSONArray("levels") ?: JSONArray()
            for (j in 0 until levelArray.length()) {
                val pair = levelArray.getJSONArray(j)
                levels.add(pair.getInt(0) to pair.getInt(1))
            }
            decoders.add(VideoDecoderInfo(
                    name = d.getString("name"),
                    mime = d.getString("mime"),
                    hardware = d.getBoolean("hw"),
                    profileLevels = levels,
                    maxWidth = d.optInt("w"),
                    maxHeight = d.optInt("h"),
                    maxFrameRate = d.optInt("fps"),
                    maxBitrate = d.optInt("bps")))
        }
        return DeviceHardware(
                fingerprint = json.optString("fingerprint"),
                sdkInt = json.optInt("sdk"),
                socManufacturer = json.optString("socManufacturer"),
                socModel = json.optString("socModel"),
                hardware = json.optString("hardware"),
                glRenderer = json.optString("glRenderer"),
                glVendor = json.optString("glVendor"),
                glVersion = json.optString("glVersion"),
                decoders = decoders)
    }
}
