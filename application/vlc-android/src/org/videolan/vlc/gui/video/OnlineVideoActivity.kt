package org.videolan.vlc.gui.video

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.videolan.vlc.PlaybackService
import org.videolan.vlc.R
import org.videolan.vlc.media.LinkedMedia
import org.videolan.vlc.media.OnlineVideo
import org.videolan.vlc.media.player.isOnline
import java.util.Locale

/**
 * Plays the YouTube video that the user linked to the current song, inside the app ("Switch to video" for a link that was made with
 * "Look up online"). The video starts at the moment where the song is, and "Switch to audio" (or Back) takes the song to the moment
 * where the video is: both ways go by the time of the media, the same as the switch between a song and a video file.
 *
 * YouTube hands out no video file, so the video is played by YouTube's own embedded player in a web view. It starts at once, with sound, at the
 * exact moment of the song; nothing on the screen leads to YouTube or the YouTube app, and there are no buttons to move the video against the
 * song (the sync is exact). Only when the owner of a video does not let it play outside YouTube is its YouTube page shown here in place of the
 * embedded player, so that the video still plays in the app.
 *
 * It needs the internet; the song is paused while the video plays. Only [PlaybackService] is touched: nothing is sent to anyone but YouTube.
 */
class OnlineVideoActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var titleView: TextView
    private lateinit var statusView: TextView

    private val handler = Handler(Looper.getMainLooper())

    private var audioUri = ""
    private var videoUri = ""
    private var videoId = ""

    /** Where the video starts, in milliseconds of the video: the moment of the song plus the sync saved in its link (none unless an older version of the app made one) */
    private var startMs = 0L

    /** The video is this much ahead of the song: a moment of the song is this much later in the video. Not changed on this screen any more. */
    private var offsetMs = 0L

    /** The last moment of the video that the player reported */
    private var lastMs = 0L

    /** The YouTube page is shown in place of the embedded player */
    private var page = false

    /** The player is up and has a video */
    private var ready = false
    private var problemShown = false
    private var leaving = false
    private var returned = false
    private var startedAt = 0L

    /** What the web view said when the player or its page did not load */
    private var loadError: String? = null

    /** What the player says: a moment of the video in milliseconds, its state (see [parse]), an error code and whether it is up */
    private class State(val ms: Long, val state: Int, val error: Int, val up: Boolean)

    private val poll = object : Runnable {
        override fun run() {
            if (leaving || isFinishing) return
            web.evaluateJavascript(stateScript()) { raw -> onState(parse(raw)) }
            handler.postDelayed(this, POLL_MS)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioUri = intent.getStringExtra(EXTRA_AUDIO_URI).orEmpty()
        videoUri = intent.getStringExtra(EXTRA_VIDEO_URI).orEmpty()
        val id = OnlineVideo.idOf(videoUri)
        if (audioUri.isEmpty() || id == null) {
            finish()
            return
        }
        videoId = id
        offsetMs = intent.getLongExtra(EXTRA_OFFSET_MS, 0L)
        startMs = (intent.getLongExtra(EXTRA_POSITION_MS, 0L) + offsetMs).coerceAtLeast(0L)
        lastMs = startMs
        if (savedInstanceState != null) {
            // The screen was made again: the video goes on from where it was
            lastMs = savedInstanceState.getLong(STATE_LAST, lastMs)
            startMs = lastMs
            page = savedInstanceState.getBoolean(STATE_PAGE, false)
        }
        setContentView(buildUi())
        window.decorView.setBackgroundColor(Color.BLACK)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                leave()
            }
        })
        startPlayer()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildUi(): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()
        fun button(textId: Int, onClick: () -> Unit): Button = Button(this).apply {
            setText(textId)
            setAllCaps(false)
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { onClick() }
        }
        val panel = Color.parseColor("#1B1B1B")

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(panel)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        bar.addView(button(R.string.switch_to_audio) { leave() })

        titleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setBackgroundColor(panel)
            setPadding(dp(12), dp(4), dp(12), dp(8))
            text = OnlineVideo.titleOf(videoUri) ?: videoUri
            visibility = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) View.GONE else View.VISIBLE
        }

        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            setBackgroundColor(panel)
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }

        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    if (request == null || !request.isForMainFrame) return false
                    // Nothing leads away from the video: a tap on the logo of the player must not load another page over it.
                    // The YouTube page may go on within YouTube.
                    val host = request.url?.host.orEmpty()
                    return !(page && host.endsWith("youtube.com"))
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    val url = request?.url?.toString().orEmpty()
                    if (request?.isForMainFrame == true || url.contains("iframe_api") || url.contains("/embed/")) {
                        loadError = error?.description?.toString()
                    }
                }
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        root.addView(bar)
        root.addView(titleView)
        root.addView(statusView)
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        return root
    }

    /** Starts the player, or starts it again with the YouTube page when the embedded player may not play the video */
    private fun startPlayer() {
        ready = false
        problemShown = false
        loadError = null
        startedAt = SystemClock.elapsedRealtime()
        statusView.setText(R.string.evlc_music_video_starting)
        statusView.visibility = View.VISIBLE
        if (page) {
            web.loadUrl("https://m.youtube.com/watch?v=" + videoId + "&t=" + (startMs / 1000L) + "s")
        } else {
            val origin = embedOrigin()
            val html = EMBED_PAGE
                    .replace("@ID@", videoId)
                    .replace("@START@", (startMs / 1000L).toString())
                    .replace("@STARTF@", number(startMs / 1000.0))
                    .replace("@ORIGIN@", Uri.encode(origin))
            web.loadDataWithBaseURL(origin, html, "text/html", "utf-8", null)
        }
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, POLL_MS)
    }

    /**
     * The address of the page that holds the embedded player: "https://" and the id of this app (its package name). That is how YouTube
     * asks an app to say who embeds its player: the page is loaded with it as its base address, and the player gets the Referer of the
     * page from it. A page that claims to be youtube.com itself is refused by the player with the error 152, a page without any address
     * with the error 153.
     */
    private fun embedOrigin() = "https://$packageName"

    // ---- What the player says ----

    private fun stateScript() = if (page) PAGE_STATE else "evlcState()"

    private fun pauseScript() = if (page) PAGE_PAUSE else "evlcPause()"

    private fun number(value: Double): String = String.format(Locale.ENGLISH, "%.3f", value)

    /** The answer of [stateScript]: `seconds|state|error|duration|up`, handed back by the web view as a quoted text */
    private fun parse(raw: String?): State? {
        val text = raw?.trim('"') ?: return null
        if (text.isEmpty() || text == "null") return null
        val parts = text.split('|')
        if (parts.size < 5) return null
        val seconds = parts[0].toDoubleOrNull() ?: return null
        if (seconds.isNaN() || seconds.isInfinite() || seconds < 0.0) return null
        val state = parts[1].toIntOrNull() ?: return null
        return State((seconds * 1000.0).toLong(), state, parts[2].toIntOrNull() ?: 0, parts[4] == "1")
    }

    private fun onState(state: State?) {
        if (leaving) return
        if (state != null) {
            // 0 ended, 1 playing, 2 paused, 3 buffering: the other states (not started, cued) have no moment worth keeping
            if (state.up && state.state in 0..3) lastMs = state.ms
            if (state.up && !ready) {
                // The player came up after all (a slow start): the message goes
                ready = true
                problemShown = false
                onReady()
            }
            // Only the embedded player reports errors; an answer of it that arrives after the switch to the YouTube page is left alone
            if (state.error != 0 && !problemShown && !page) {
                onPlayerError(state.error)
                return
            }
        }
        if (!ready && !problemShown && SystemClock.elapsedRealtime() - startedAt > LOAD_TIMEOUT_MS) {
            val reason = loadError
            showProblem(if (reason != null) getString(R.string.evlc_music_video_err_load, reason) else getString(R.string.evlc_music_video_err_slow))
        }
    }

    private fun onReady() {
        statusView.visibility = View.GONE
        // The page of YouTube starts at a whole second; the player is moved to the exact moment
        if (page) web.evaluateJavascript(PAGE_SEEK_TO.replace("@T@", number(startMs / 1000.0)), null)
    }

    /** An error of the embedded player: when it may not play the video here, the YouTube page of the video is shown instead */
    private fun onPlayerError(code: Int) {
        when (code) {
            // The owner of the video does not let it play outside YouTube (or YouTube does not accept this app as the page that shows it:
            // 152 is the error of a page that does not say who it is, see [embedOrigin])
            101, 150, 152, 153 -> {
                Toast.makeText(this, R.string.evlc_music_video_err_embed, Toast.LENGTH_LONG).show()
                playPage()
            }
            100 -> showProblem(getString(R.string.evlc_music_video_err_gone))
            else -> showProblem(getString(R.string.evlc_music_video_err_player, code))
        }
    }

    /** Tells why the video does not play. The way out is "Switch to audio": nothing here leads to YouTube. */
    private fun showProblem(text: String) {
        problemShown = true
        statusView.text = text
        statusView.visibility = View.VISIBLE
    }

    /** Shows the YouTube page of the video here, from the moment that the video reached */
    private fun playPage() {
        page = true
        startMs = lastMs
        startPlayer()
    }

    // ---- Back to the song ----

    /** "Switch to audio": the song goes on from the moment that the video has reached */
    private fun leave() {
        if (leaving) return
        leaving = true
        handler.removeCallbacks(poll)
        // The player is asked once more, so the moment is the one of this tap and not of the last look
        try {
            web.evaluateJavascript(stateScript()) { raw ->
                val state = parse(raw)
                returnToAudio(if (state != null && state.up && state.state in 0..3) state.ms else lastMs)
            }
        } catch (e: RuntimeException) {
            returnToAudio(lastMs)
            return
        }
        // When the page does not answer, the last moment that it reported is used
        handler.postDelayed({ returnToAudio(lastMs) }, ANSWER_WAIT_MS)
    }

    /** The song goes on at [videoMs] of the video, less the sync, and plays */
    private fun returnToAudio(videoMs: Long) {
        if (returned) return
        returned = true
        handler.removeCallbacksAndMessages(null)
        val audioMs = (videoMs - offsetMs).coerceAtLeast(0L)
        val service = PlaybackService.instance
        // Another song may have started meanwhile: only the song that this video belongs to is moved
        if (service != null && service.currentMediaWrapper?.uri?.toString() == audioUri) {
            service.seek(audioMs)
            service.play()
        }
        finish()
    }

    // ---- The screen ----

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The title makes room for the video when the phone lies on its side
        if (::titleView.isInitialized) {
            titleView.visibility = if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) View.GONE else View.VISIBLE
        }
    }

    override fun onStart() {
        super.onStart()
        if (::web.isInitialized) {
            web.onResume()
            if (!leaving) {
                handler.removeCallbacks(poll)
                handler.postDelayed(poll, POLL_MS)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (::web.isInitialized) {
            handler.removeCallbacks(poll)
            // Leaving the screen stops the video: the sound must not go on behind another app
            if (!leaving) web.evaluateJavascript(pauseScript(), null)
            web.onPause()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_LAST, lastMs)
        outState.putBoolean(STATE_PAGE, page)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::web.isInitialized) {
            (web.parent as? ViewGroup)?.removeView(web)
            web.stopLoading()
            web.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_AUDIO_URI = "audio_uri"
        private const val EXTRA_VIDEO_URI = "video_uri"
        private const val EXTRA_POSITION_MS = "position_ms"
        private const val EXTRA_OFFSET_MS = "offset_ms"
        private const val STATE_LAST = "last"
        private const val STATE_PAGE = "page"

        private const val POLL_MS = 500L
        private const val ANSWER_WAIT_MS = 800L
        private const val LOAD_TIMEOUT_MS = 20_000L

        /**
         * The page of the embedded player. `@ID@` is the video, `@START@` the whole second and `@STARTF@` the exact second where it starts,
         * `@ORIGIN@` the address of the page (see [embedOrigin], it is written the way a value of a web address is).
         * The functions at the bottom are what the app asks: where the video is (`seconds|state|error|duration|up`) and to pause it.
         * The states are those of YouTube: 0 ended, 1 playing, 2 paused, 3 buffering, 5 cued, -1 not started.
         */
        private const val EMBED_PAGE = """<!DOCTYPE html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}iframe{border:0;width:100%;height:100%}</style></head>
<body>
<iframe id="evlc" src="https://www.youtube.com/embed/@ID@?enablejsapi=1&amp;playsinline=1&amp;fs=0&amp;rel=0&amp;autoplay=1&amp;start=@START@&amp;origin=@ORIGIN@" referrerpolicy="strict-origin-when-cross-origin" allow="autoplay; encrypted-media; picture-in-picture" allowfullscreen></iframe>
<script>
var evlcPlayer=null,evlcUp=0,evlcError=0,evlcStart=@STARTF@;
function evlcInit(){evlcPlayer=new YT.Player('evlc',{events:{'onReady':evlcOnReady,'onError':evlcOnError}});}
function evlcOnReady(e){evlcUp=1;try{e.target.unMute();e.target.seekTo(evlcStart,true);e.target.playVideo();}catch(x){}}
function evlcOnError(e){evlcError=e.data;}
window.onYouTubeIframeAPIReady=evlcInit;
function evlcState(){try{if(!evlcUp){return '0|-1|'+evlcError+'|0|0';}return [evlcPlayer.getCurrentTime(),evlcPlayer.getPlayerState(),evlcError,evlcPlayer.getDuration(),1].join('|');}catch(x){return '0|-1|'+evlcError+'|0|0';}}
function evlcPause(){try{evlcPlayer.pauseVideo();}catch(x){}}
</script>
<script src="https://www.youtube.com/iframe_api"></script>
</body></html>"""

        /** The same questions for the YouTube page: its video is a plain `video` element. `@T@` is seconds. */
        private const val PAGE_STATE = "(function(){var v=document.querySelector('video');if(!v){return '0|-1|0|0|0';}return [v.currentTime,v.paused?2:1,0,v.duration||0,v.readyState>=1?1:0].join('|');})()"
        private const val PAGE_SEEK_TO = "(function(){var v=document.querySelector('video');if(v&&v.readyState>=1){v.currentTime=@T@;v.muted=false;v.play();}})()"
        private const val PAGE_PAUSE = "(function(){var v=document.querySelector('video');if(v){v.pause();}})()"

        /** Opening the video twice (a double tap) would stack two screens */
        private var lastShown = 0L

        /**
         * "Switch to video" for a song whose link is a YouTube video: opens the video at the moment where the song is and pauses the song.
         * Nothing happens (and the song goes on) when there is no internet: a link to YouTube only ever works online.
         */
        fun show(context: Context, service: PlaybackService, linked: LinkedMedia) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastShown < 1500L) return
            val current = service.currentMediaWrapper ?: return
            if (!isOnline(context)) {
                Toast.makeText(context, R.string.evlc_music_video_needs_internet, Toast.LENGTH_LONG).show()
                return
            }
            lastShown = now
            val position = service.getTime()
            service.pause()
            context.startActivity(Intent(context, OnlineVideoActivity::class.java)
                    .putExtra(EXTRA_AUDIO_URI, current.uri.toString())
                    .putExtra(EXTRA_VIDEO_URI, linked.link.videoUri)
                    .putExtra(EXTRA_POSITION_MS, position)
                    .putExtra(EXTRA_OFFSET_MS, linked.link.offsetMs))
        }
    }
}
