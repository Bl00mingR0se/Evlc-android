package org.videolan.vlc.gui.visualizer.projectm

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.util.Log
import org.videolan.vlc.gui.visualizer.AudioCapture
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.min

/**
 * Draws Milkdrop presets with libprojectM (see [ProjectMNative]) on an OpenGL ES 3 surface.
 *
 * The engine lives on the OpenGL thread of this view, which is the only thread that calls it. It is made when the
 * surface is ready, destroyed (with its OpenGL objects) when the view is paused, and made again, with the same preset,
 * when the view is resumed: Android takes the OpenGL context away on a pause. The preset that is shown is asked for
 * with [showPreset] from the main thread; what came of it is told to the [listener] on the main thread.
 *
 * The caller has to call [onPause] and [onResume] with those of its screen, and [onPause] before the view is removed.
 * Whether the phone does OpenGL ES 3 at all has to be checked before the view is made (a context that can not be made
 * would end the app, not this view alone): see [supported].
 */
class ProjectMView(context: Context) : GLSurfaceView(context) {

    /** What the engine tells the screen; every function is called on the main thread */
    interface Listener {
        /** The engine is running; [version] is the version of libprojectM */
        fun onEngineStarted(version: String)

        /** The engine could not be made, [reason] says why. Nothing is drawn; the screen should show something else. */
        fun onEngineFailed(reason: String)

        /** The preset at [path] was loaded ([error] is null) or refused ([error] says why) */
        fun onPresetResult(path: String, error: String?)
    }

    var listener: Listener? = null

    /** Where the sound comes from, null for silence */
    @Volatile
    var capture: AudioCapture? = null

    /** The folder with the pictures of the presets; set before the first frame */
    @Volatile
    var textureFolder: String = ""

    /** The size of the drawing surface as a part of the size of the view: 1 is the pixels of the screen, less is lighter */
    var detail: Float = 1f
        set(value) {
            field = value
            updateSurfaceSize()
        }

    @Volatile
    private var wantedPath: String? = null

    @Volatile
    private var wantedSmooth = false

    private val renderer = Renderer()

    init {
        setEGLContextClientVersion(3)
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    /** Shows the preset in the file [path] ([smooth]: blend from the one that is shown) */
    fun showPreset(path: String, smooth: Boolean) {
        wantedPath = path
        wantedSmooth = smooth
        queueEvent { renderer.loadWanted() }
    }

    override fun onPause() {
        // Android takes the context away on a pause: the engine goes first, with the context still there to delete its
        // objects (events that are queued run before the pause is handled)
        queueEvent { renderer.destroyEngine() }
        super.onPause()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateSurfaceSize()
    }

    /** A smaller surface is stretched by the system over the view: far fewer pixels for the same picture */
    private fun updateSurfaceSize() {
        if (width <= 0 || height <= 0) return
        if (detail >= 0.99f) {
            holder.setSizeFromLayout()
        } else {
            holder.setFixedSize(max((width * detail).toInt(), 2), max((height * detail).toInt(), 2))
        }
    }

    private inner class Renderer : GLSurfaceView.Renderer {
        private var handle = 0L
        private var width = 0
        private var height = 0

        /** The engine could not be made on this surface: not tried again until there is a new one */
        private var failed = false
        private var lastFrame = 0L

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            // An engine of a context that is gone (it should have been destroyed before, see onPause) is forgotten, not
            // destroyed: its OpenGL objects do not exist any more and their numbers may belong to something else now
            handle = 0L
            failed = false
        }

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
            width = w
            height = h
            if (handle != 0L) {
                ProjectMNative.nativeResize(handle, w, h)
            } else if (!failed) {
                startEngine()
            }
        }

        private fun startEngine() {
            try {
                handle = ProjectMNative.nativeCreate(max(width, 1), max(height, 1), textureFolder, MESH_WIDTH, MESH_HEIGHT, FRAMES_PER_SECOND)
            } catch (e: LinkageError) {
                Log.w(TAG, "The Milkdrop engine does not fit this build", e)
                fail(e.message ?: e.javaClass.simpleName)
                return
            }
            if (handle == 0L) {
                fail("no OpenGL ES 3 engine")
                return
            }
            val version = try {
                ProjectMNative.nativeVersion()
            } catch (e: LinkageError) {
                "?"
            }
            post { listener?.onEngineStarted(version) }
            loadWanted()
        }

        private fun fail(reason: String) {
            failed = true
            post { listener?.onEngineFailed(reason) }
        }

        /** Loads the preset that was asked for last, when the engine is there to get it */
        fun loadWanted() {
            val path = wantedPath ?: return
            if (handle == 0L) return
            val error = ProjectMNative.nativeLoadPreset(handle, path, wantedSmooth)
            post { listener?.onPresetResult(path, error) }
        }

        fun destroyEngine() {
            val old = handle
            handle = 0L
            if (old != 0L) ProjectMNative.nativeDestroy(old)
        }

        override fun onDrawFrame(gl: GL10?) {
            waitForNextFrame()
            val engine = handle
            if (engine == 0L) {
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                return
            }
            feedSound(engine)
            ProjectMNative.nativeRender(engine)
        }

        /** About 30 pictures a second are plenty for a preset, and half the work for the phone of 60 */
        private fun waitForNextFrame() {
            val wait = FRAME_MILLISECONDS - (SystemClock.elapsedRealtime() - lastFrame)
            if (lastFrame != 0L && wait > 0) {
                try {
                    Thread.sleep(wait)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            lastFrame = SystemClock.elapsedRealtime()
        }

        private fun feedSound(engine: Long) {
            val source = capture ?: return
            val samples = source.read() ?: return
            val count = min(source.size, samples.size)
            if (count > 0) ProjectMNative.nativeAddPcm(engine, samples, count)
        }
    }

    companion object {
        private const val TAG = "VLC/ProjectMView"

        /** The grid of the warp mesh: the default of projectM is 32 by 24 */
        private const val MESH_WIDTH = 32
        private const val MESH_HEIGHT = 24

        private const val FRAMES_PER_SECOND = 30
        private const val FRAME_MILLISECONDS = 1000L / FRAMES_PER_SECOND

        /** True when the phone does OpenGL ES 3, which libprojectM needs */
        fun supported(context: Context): Boolean {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return false
            return manager.deviceConfigurationInfo.reqGlEsVersion >= 0x30000
        }
    }
}
