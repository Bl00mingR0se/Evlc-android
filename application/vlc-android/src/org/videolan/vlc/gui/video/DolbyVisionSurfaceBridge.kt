/*
 * ************************************************************************
 *  DolbyVisionSurfaceBridge.kt
 * *************************************************************************
 * E-VLC: plays a single layer Dolby Vision file (profile 5 or 8) through the hardware Dolby Vision decoder of the
 * device, on a plain SurfaceView, so that the Dolby Vision metadata reaches the screen. libvlc cannot do that: it shows
 * the base layer of a profile 8 file and a profile 5 file in wrong colors.
 *
 * It is only ever opened when [PlaybackProfileResolver] resolved tier A: the screen takes Dolby Vision and a hardware
 * decoder takes the profile at that picture size. Whatever goes wrong - an error of the player, a track that has no decoder,
 * no picture on the screen after a few seconds - the file is handed to the standard player at the same position
 * ([fallBack]), so that no black or tinted screen is left behind.
 *
 * The platform MediaPlayer (which drives the hardware MediaCodec) does the decoding. It has no subtitle or audio track
 * menus: the "Standard player" button hands the file to libvlc for those.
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

package org.videolan.vlc.gui.video

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import org.videolan.medialibrary.interfaces.Medialibrary
import org.videolan.resources.DolbyVisionProbe
import org.videolan.resources.MediaVideoInfo
import org.videolan.resources.PLAY_EXTRA_FROM_START
import org.videolan.resources.PLAY_EXTRA_START_TIME
import org.videolan.resources.PlaybackProfileResolver
import org.videolan.resources.ProfileTier
import org.videolan.tools.KEY_INCOGNITO
import org.videolan.tools.Settings
import org.videolan.vlc.R
import java.util.Locale

private const val TAG = "VLC/CompatProfile"

class DolbyVisionSurfaceBridge : AppCompatActivity(), SurfaceHolder.Callback {

    private val handler = Handler(Looper.getMainLooper())

    private lateinit var uri: Uri
    private var startPosition = 0L

    private lateinit var rootView: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var controls: View
    private lateinit var playButton: TextView
    private lateinit var timeView: TextView
    private lateinit var seekBar: SeekBar

    private var player: MediaPlayer? = null
    private var surfaceReady = false
    private var prepared = false
    private var renderingStarted = false
    private var fellBack = false
    private var ended = false
    private var tracking = false
    private var videoWidth = 0
    private var videoHeight = 0
    private var lastPosition = 0L
    private var lastLength = 0L
    private var focusRequest: AudioFocusRequestCompat? = null

    private val progressRunnable = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 500L)
        }
    }
    private val hideControlsRunnable = Runnable { controls.visibility = View.GONE }
    private val prepareWatchdog = Runnable { if (!prepared) fallBack("the file was not ready after $PREPARE_TIMEOUT_MS ms") }
    private val pictureWatchdog = Runnable { if (!renderingStarted) fallBack("no picture after $PICTURE_TIMEOUT_MS ms") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val data = intent?.data
        if (data == null) {
            // nothing to play: nothing to fall back to either
            finish()
            return
        }
        uri = data
        startPosition = intent.getLongExtra(EXTRA_START_TIME, 0L).coerceAtLeast(0L)
        // a fall back before the file is ready still resumes where it was meant to start
        lastPosition = startPosition
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                window.colorMode = ActivityInfo.COLOR_MODE_HDR
            } catch (t: Throwable) {
                Log.w(TAG, "Cannot ask for the HDR color mode", t)
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContentView(buildUi(intent.getStringExtra(EXTRA_TITLE)))
        Log.i(TAG, "Dolby Vision bridge: ${intent.getStringExtra(EXTRA_DV_INFO) ?: "?"}, from ${startPosition / 1000L} s")
    }

    // ---- the screen

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi(title: String?): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        rootView = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surfaceView = SurfaceView(this).also { it.holder.addCallback(this) }
        rootView.addView(surfaceView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))

        val titleView = TextView(this).apply {
            text = title.orEmpty()
            setTextColor(Color.WHITE)
            textSize = 16f
            maxLines = 1
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        playButton = TextView(this).apply {
            text = PAUSE_SYMBOL
            setTextColor(Color.WHITE)
            textSize = 24f
            gravity = Gravity.CENTER
            minWidth = dp(56)
            minHeight = dp(48)
            setOnClickListener { togglePlay() }
        }
        timeView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            text = formatTime(0L, 0L)
        }
        val standardButton = TextView(this).apply {
            setText(R.string.dv_bridge_standard_player)
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener { fallBack("the standard player was asked for") }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(playButton)
            addView(timeView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(standardButton)
        }
        seekBar = SeekBar(this).apply {
            max = 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) timeView.text = formatTime(progress.toLong(), lastLength)
                }

                override fun onStartTrackingTouch(bar: SeekBar) {
                    tracking = true
                    handler.removeCallbacks(hideControlsRunnable)
                }

                override fun onStopTrackingTouch(bar: SeekBar) {
                    tracking = false
                    seekTo(bar.progress.toLong())
                    scheduleHideControls()
                }
            })
        }
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(titleView)
            addView(seekBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        rootView.addView(controls, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        // a tap shows or hides the controls, a double tap on the left or right half skips 10 seconds
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (controls.visibility == View.VISIBLE) controls.visibility = View.GONE else showControls()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val delta = if (e.x < rootView.width / 2f) -SKIP_MS else SKIP_MS
                seekTo(currentPosition() + delta)
                return true
            }
        })
        rootView.setOnTouchListener { _, event -> gestures.onTouchEvent(event) }
        rootView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) fitSurface()
        }
        scheduleHideControls()
        return rootView
    }

    private fun showControls() {
        controls.visibility = View.VISIBLE
        scheduleHideControls()
    }

    private fun scheduleHideControls() {
        handler.removeCallbacks(hideControlsRunnable)
        handler.postDelayed(hideControlsRunnable, CONTROLS_HIDE_MS)
    }

    /** Sizes the surface to the picture, centered, as the platform player does not letterbox by itself */
    private fun fitSurface() {
        val parentWidth = rootView.width
        val parentHeight = rootView.height
        if (parentWidth <= 0 || parentHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val scale = minOf(parentWidth.toFloat() / videoWidth, parentHeight.toFloat() / videoHeight)
        surfaceView.layoutParams = FrameLayout.LayoutParams((videoWidth * scale).toInt(), (videoHeight * scale).toInt(), Gravity.CENTER)
    }

    // ---- the surface

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        if (player == null) startPlayer(holder) else attachSurface(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        try {
            player?.setDisplay(null)
        } catch (ignored: Throwable) {
        }
    }

    private fun attachSurface(holder: SurfaceHolder) {
        try {
            player?.setDisplay(holder)
        } catch (t: Throwable) {
            fallBack("the surface could not be given back: ${t.javaClass.simpleName}")
        }
    }

    // ---- the player

    private fun startPlayer(holder: SurfaceHolder) {
        if (fellBack) return
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build())
            mp.setDisplay(holder)
            mp.setOnPreparedListener { onPrepared(it) }
            mp.setOnVideoSizeChangedListener { _, width, height ->
                videoWidth = width
                videoHeight = height
                fitSurface()
            }
            mp.setOnErrorListener { _, what, extra ->
                fallBack("the player reported an error ($what, $extra)")
                true
            }
            mp.setOnInfoListener { _, what, extra -> onInfo(what, extra) }
            mp.setOnCompletionListener {
                ended = true
                saveResumePosition()
                finish()
            }
            mp.setDataSource(this, uri)
            mp.prepareAsync()
            handler.postDelayed(prepareWatchdog, PREPARE_TIMEOUT_MS)
        } catch (t: Throwable) {
            fallBack("the player could not be started: ${t.javaClass.simpleName}")
        }
    }

    private fun onPrepared(mp: MediaPlayer) {
        if (fellBack) return
        prepared = true
        handler.removeCallbacks(prepareWatchdog)
        try {
            if (!selectPlayableAudio(mp)) {
                fallBack("no audio track of the file can be decoded by this device")
                return
            }
            lastLength = mp.duration.toLong().coerceAtLeast(0L)
            seekBar.max = lastLength.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
            requestAudioFocus()
            if (startPosition > 0L && startPosition < lastLength - 2000L) mp.seekTo(startPosition.toInt())
            mp.start()
            updatePlayButton()
            handler.post(progressRunnable)
            handler.postDelayed(pictureWatchdog, PICTURE_TIMEOUT_MS)
        } catch (t: Throwable) {
            fallBack("the player did not start: ${t.javaClass.simpleName}")
        }
    }

    /**
     * The platform player plays the first audio track it finds. When the device has no decoder for it (DTS, TrueHD...)
     * another track that it can decode is selected; when there is none the file cannot be played here.
     */
    private fun selectPlayableAudio(mp: MediaPlayer): Boolean {
        val tracks = mp.trackInfo
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        var firstAudio = -1
        var playable = -1
        for (i in tracks.indices) {
            if (tracks[i].trackType != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) continue
            if (firstAudio < 0) firstAudio = i
            val format: MediaFormat = tracks[i].format ?: continue
            if (codecs.findDecoderForFormat(format) != null) {
                playable = i
                break
            }
        }
        if (firstAudio < 0) return true // a file without sound
        if (playable < 0) return false
        if (playable != firstAudio) mp.selectTrack(playable)
        return true
    }

    private fun onInfo(what: Int, extra: Int): Boolean {
        when (what) {
            MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                renderingStarted = true
                handler.removeCallbacks(pictureWatchdog)
            }
            INFO_VIDEO_NOT_PLAYING -> fallBack("the video track is not played ($extra)")
            INFO_AUDIO_NOT_PLAYING -> fallBack("the audio track is not played ($extra)")
        }
        return false
    }

    private fun togglePlay() {
        val mp = player ?: return
        try {
            if (mp.isPlaying) mp.pause() else mp.start()
        } catch (ignored: IllegalStateException) {
        }
        updatePlayButton()
        scheduleHideControls()
    }

    private fun updatePlayButton() {
        val playing = try {
            player?.isPlaying == true
        } catch (e: IllegalStateException) {
            false
        }
        playButton.text = if (playing) PAUSE_SYMBOL else PLAY_SYMBOL
    }

    private fun seekTo(position: Long) {
        val mp = player ?: return
        try {
            mp.seekTo(position.coerceIn(0L, maxOf(lastLength, 0L)).toInt())
        } catch (ignored: IllegalStateException) {
        }
    }

    private fun currentPosition(): Long {
        val mp = player
        if (mp == null || !prepared || fellBack) return lastPosition
        return try {
            mp.currentPosition.toLong().also { lastPosition = it }
        } catch (e: IllegalStateException) {
            lastPosition
        }
    }

    private fun updateProgress() {
        if (tracking) return
        val position = currentPosition()
        seekBar.progress = position.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        timeView.text = formatTime(position, lastLength)
    }

    // ---- audio focus

    private fun requestAudioFocus() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val request = AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(AudioAttributesCompat.Builder()
                            .setUsage(AudioAttributesCompat.USAGE_MEDIA)
                            .setContentType(AudioAttributesCompat.CONTENT_TYPE_MOVIE)
                            .build())
                    .setOnAudioFocusChangeListener { change ->
                        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                            handler.post {
                                try {
                                    player?.pause()
                                } catch (ignored: IllegalStateException) {
                                }
                                updatePlayButton()
                            }
                        }
                    }
                    .build()
            focusRequest = request
            AudioManagerCompat.requestAudioFocus(audioManager, request)
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot take the audio focus", t)
        }
    }

    private fun abandonAudioFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        try {
            (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.let { AudioManagerCompat.abandonAudioFocusRequest(it, request) }
        } catch (ignored: Throwable) {
        }
    }

    // ---- leaving

    /** Hands the file to the standard (libvlc) player at the current position and closes this screen */
    private fun fallBack(reason: String) {
        if (fellBack || isFinishing) return
        fellBack = true
        Log.w(TAG, "Dolby Vision bridge: standard player because $reason")
        val position = currentPosition()
        releasePlayer()
        Toast.makeText(this, R.string.dv_bridge_fallback, Toast.LENGTH_LONG).show()
        try {
            startActivity(Intent(this, VideoPlayerActivity::class.java).apply {
                data = uri
                putExtra(PLAY_EXTRA_FROM_START, false)
                putExtra(PLAY_EXTRA_START_TIME, position)
                putExtra(EXTRA_SKIP_BRIDGE, true)
            })
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot open the standard player", t)
        }
        finish()
    }

    override fun onStop() {
        super.onStop()
        if (!fellBack) {
            try {
                player?.pause()
            } catch (ignored: IllegalStateException) {
            }
            saveResumePosition()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        releasePlayer()
        super.onDestroy()
    }

    private fun releasePlayer() {
        handler.removeCallbacks(progressRunnable)
        handler.removeCallbacks(prepareWatchdog)
        handler.removeCallbacks(pictureWatchdog)
        val mp = player ?: return
        player = null
        abandonAudioFocus()
        try {
            mp.setOnErrorListener(null)
            mp.setOnInfoListener(null)
            mp.setOnCompletionListener(null)
            mp.release()
        } catch (ignored: Throwable) {
        }
    }

    /** Keeps the position, like the standard player does, so that the file can be resumed from the library */
    private fun saveResumePosition() {
        if (!::uri.isInitialized || Settings.getInstance(this).getBoolean(KEY_INCOGNITO, false)) return
        val position = currentPosition()
        val length = lastLength
        val finished = ended
        val target = uri
        if (length <= 0L) return
        Thread({
            try {
                val medialibrary = Medialibrary.getInstance()
                val media = medialibrary.getMedia(target) ?: return@Thread
                if (media.id == 0L) return@Thread
                if (media.length <= 0L) media.length = length
                when (medialibrary.setLastTime(media.id, if (finished) length else position)) {
                    Medialibrary.ML_SET_TIME_END, Medialibrary.ML_SET_TIME_BEGIN -> media.time = 0L
                    Medialibrary.ML_SET_TIME_AS_IS -> media.time = position
                    else -> {}
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Cannot keep the position", t)
            }
        }, "EVLC-DvBridgeSave").start()
    }

    private fun formatTime(position: Long, length: Long): String {
        fun format(ms: Long): String {
            val seconds = ms / 1000L
            val hours = seconds / 3600L
            val minutes = (seconds % 3600L) / 60L
            return if (hours > 0L) String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds % 60L)
            else String.format(Locale.ROOT, "%d:%02d", minutes, seconds % 60L)
        }
        return "${format(position)} / ${format(length)}"
    }

    companion object {
        const val EXTRA_START_TIME = "evlc_dv_start_time"
        const val EXTRA_TITLE = "evlc_dv_title"
        const val EXTRA_DV_INFO = "evlc_dv_info"

        /** Set on the intent that opens the standard player, so that the file is not sent back here */
        const val EXTRA_SKIP_BRIDGE = "evlc_skip_dv_bridge"

        private const val PREPARE_TIMEOUT_MS = 15_000L
        private const val PICTURE_TIMEOUT_MS = 8_000L
        private const val CONTROLS_HIDE_MS = 4_000L
        private const val SKIP_MS = 10_000L
        private const val PLAY_SYMBOL = "▶"
        private const val PAUSE_SYMBOL = "❚❚"

        // MediaPlayer.MEDIA_INFO_VIDEO_NOT_PLAYING and MEDIA_INFO_AUDIO_NOT_PLAYING
        private const val INFO_VIDEO_NOT_PLAYING = 805
        private const val INFO_AUDIO_NOT_PLAYING = 804

        /**
         * Opens the bridge for [uri] if it is a single layer Dolby Vision file that this device can show as such, and tells so.
         * False means the file goes the usual way, through libvlc.
         *
         * A player that an app started for a result keeps the standard player: that app is waiting for its answer.
         */
        fun launchIfFit(activity: Activity, uri: Uri, title: String?, startTimeMs: Long, sourceIntent: Intent): Boolean {
            if (sourceIntent.getBooleanExtra(EXTRA_SKIP_BRIDGE, false) || activity.callingActivity != null) return false
            return try {
                val prefs = Settings.getInstance(activity)
                if (!PlaybackProfileResolver.bridgePossible(activity, prefs)) return false
                val dolbyVision = DolbyVisionProbe.probe(uri) ?: return false
                val profile = PlaybackProfileResolver.resolve(activity, MediaVideoInfo(dolbyVision = dolbyVision), prefs)
                if (profile.tier != ProfileTier.DOLBY_VISION_BRIDGE) return false
                activity.startActivity(Intent(activity, DolbyVisionSurfaceBridge::class.java).apply {
                    data = uri
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_START_TIME, startTimeMs)
                    putExtra(EXTRA_DV_INFO, dolbyVision.describe())
                })
                true
            } catch (t: Throwable) {
                Log.w(TAG, "The Dolby Vision bridge could not be opened: the standard player is used", t)
                false
            }
        }
    }
}
