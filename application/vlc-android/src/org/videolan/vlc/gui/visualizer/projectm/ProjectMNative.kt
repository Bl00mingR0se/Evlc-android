package org.videolan.vlc.gui.visualizer.projectm

import android.util.Log

/**
 * The JNI side of libprojectM, the engine that reads and draws Milkdrop style presets (".milk" files).
 *
 * The engine is not part of the build of the APK itself: libevlc_projectm.so (libprojectM and the small bridge in
 * native/projectm/evlc_projectm.cpp, one file per CPU type) is compiled by its own workflow and taken from a release
 * when the APK is built (.github/scripts/fetch-projectm.py). A build without it still works: [available] is false and the
 * visualizer keeps its built-in effects only.
 *
 * Every function but [available] has to be called on the OpenGL thread of the visualizer screen, with the OpenGL ES 3
 * context current (see [ProjectMView]). The names and parameters of the "external" functions are those of the functions
 * in evlc_projectm.cpp (Java_org_videolan_vlc_gui_visualizer_projectm_ProjectMNative_<name>): change both together.
 */
object ProjectMNative {
    private const val TAG = "VLC/ProjectM"

    /** Why the library could not be loaded (it is not in this build, or it does not fit this phone), null when it is loaded */
    @Volatile
    var loadProblem: String? = null
        private set

    /** True when libevlc_projectm.so is in this build and was loaded */
    val available: Boolean by lazy { load() }

    private fun load(): Boolean {
        return try {
            System.loadLibrary("evlc_projectm")
            true
        } catch (e: LinkageError) {
            loadProblem = e.message ?: e.javaClass.simpleName
            Log.i(TAG, "The Milkdrop engine is not available: ${e.message}")
            false
        } catch (e: SecurityException) {
            loadProblem = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "The Milkdrop engine can not be loaded", e)
            false
        }
    }

    /**
     * Makes the engine. Returns its handle, 0 when it could not be made (is the OpenGL ES 3 context current?).
     *
     * @param texturePath the folder that the pictures of the presets are looked for in, may be empty
     * @param meshWidth the size of the grid of the warp mesh (a smaller grid is lighter for a phone)
     * @param fps the frame rate that the engine paces its animation with
     */
    external fun nativeCreate(width: Int, height: Int, texturePath: String, meshWidth: Int, meshHeight: Int, fps: Int): Long

    /** The surface changed its size */
    external fun nativeResize(handle: Long, width: Int, height: Int)

    /** Gives the engine the latest sound: [count] unsigned 8 bit samples around 128 of [samples], one channel */
    external fun nativeAddPcm(handle: Long, samples: ByteArray, count: Int)

    /**
     * Loads a preset file. Returns null when it is loaded, else why it was not (the engine goes on showing the preset it
     * had). [smooth] blends from the preset that is shown.
     */
    external fun nativeLoadPreset(handle: Long, path: String, smooth: Boolean): String?

    /** Draws one frame into the framebuffer that is bound */
    external fun nativeRender(handle: Long)

    /** Destroys the engine; the context that made it has to be current */
    external fun nativeDestroy(handle: Long)

    /** The version of libprojectM that the library holds */
    external fun nativeVersion(): String
}
