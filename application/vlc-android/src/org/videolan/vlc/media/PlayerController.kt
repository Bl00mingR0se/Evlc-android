package org.videolan.vlc.media

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.core.net.toUri
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.videolan.BuildConfig
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.RendererItem
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.interfaces.IMediaList
import org.videolan.libvlc.interfaces.IVLCVout
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.resources.VLCInstance
import org.videolan.resources.VLCOptions
import org.videolan.tools.KEY_EQUALIZER_ENABLED
import org.videolan.tools.*
import org.videolan.vlc.*
import org.videolan.vlc.gui.dialogs.VideoTracksDialog
import org.videolan.vlc.gui.dialogs.adapters.VlcTrack
import org.videolan.vlc.mediadb.models.EqBands
import org.videolan.vlc.mediadb.models.EqState
import org.videolan.vlc.recording.RecordingManager
import org.videolan.vlc.repository.EqualizerRepository
import org.videolan.vlc.repository.SlaveRepository
import org.videolan.vlc.util.EntryTitle
import org.videolan.vlc.util.TagText
import java.util.WeakHashMap
import kotlin.math.absoluteValue

private const val TAG = "VLC/PlayerController"

/** How long the release of a libvlc player waits for the calls that are running on it, see [NativeReleaseGuard.awaitIdle] */
private const val NATIVE_CALLS_WAIT_MS = 500L

class PlayerController(val context: Context) : IVLCVout.Callback, MediaPlayer.EventListener, CoroutineScope {
    override val coroutineContext = Dispatchers.Main.immediate + SupervisorJob()

    //    private val exceptionHandler by lazy(LazyThreadSafetyMode.NONE) { CoroutineExceptionHandler { _, _ -> onPlayerError() } }
    private val playerContext by lazy(LazyThreadSafetyMode.NONE) { newSingleThreadContext("vlc-player") }
    private val settings by lazy(LazyThreadSafetyMode.NONE) { Settings.getInstance(context) }
    val progress by lazy(LazyThreadSafetyMode.NONE) { MutableLiveData<Progress>().apply { value = Progress() } }
    val speed by lazy(LazyThreadSafetyMode.NONE) { MutableLiveData<Float>().apply { value = 1.0F } }
    private val slaveRepository by lazy { SlaveRepository.getInstance(context) }

    /**
     * Gives up the audio output of an audio playback that stays paused in the background, so that it is not open in a
     * process that the system freezes, and takes it up again when the playback goes on.
     */
    val freezeGuard = FreezeGuard(context, this)

    /**
     * What it takes to open again the media of a player that was released while paused ([releaseForIdle]).
     *
     * @property uri the address of the media that was loaded in the player
     * @property timeMs the position of the playback, in milliseconds, at which it goes on
     * @property length the length of the media, in milliseconds
     * @property rate the playback speed
     */
    class IdleSnapshot(val uri: String, timeMs: Long, val length: Long, val rate: Float) {
        @Volatile var timeMs: Long = timeMs
    }

    /** Not null from the release of an idle player ([releaseForIdle]) until the playback is opened again or stopped */
    @Volatile var idleSnapshot: IdleSnapshot? = null
        private set

    /** How compressed Dolby audio has to be routed ([AtmosRoutingPolicy]). Kept so that a new libvlc player gets it too. */
    @Volatile var audioRoutePlan: AtmosRoutePlan? = null
        private set
    /** The libvlc output device [applyAudioRoute] forced on the current libvlc player, if any */
    private var forcedAudioDevice: String? = null

    /** The equalizer of the audio session, see [EqualizerEngine] */
    private val equalizerEngine = EqualizerEngine()

    /** The equalizer that the user turned on, null when it is off. Kept to put it where it belongs again when the route or the audio track changes. */
    @Volatile private var equalizerState: EqState? = null

    /** Is the equalizer switched off for now, because the audio that plays leaves the device as it is? */
    @Volatile private var equalizerBypassed = false

    /** Is an equalizer of libvlc set on the current libvlc player? */
    @Volatile private var libvlcEqualizerSet = false

    /** One guard per libvlc player: it tells the release of that player when the calls that change it are over, see [NativeReleaseGuard] */
    private val nativeGuards = WeakHashMap<MediaPlayer, NativeReleaseGuard>()

    var mediaplayer = newMediaPlayer()
        private set
    var switchToVideo = false

    /**
     * Where the media that was just opened has to be, in milliseconds, -1 for none. A remote file (an HTTP Matroska file whose
     * index is not read yet) may not seek when it is opened: the start time that it is opened with is dropped and the
     * playback starts at 0:00. [PlayerEventHandler] looks at it again once the player says that it can seek.
     *
     * While [resumeWhole] is set it is the position of a track that was opened WHOLE: until the player has been moved there the
     * position that is shown and saved is this one (see [getRealTime]), and a seek by anyone else cancels it.
     */
    @Volatile var resumeTarget = -1L

    /**
     * The media was opened from its start, without a start time, and [resumeTarget] is where it goes on. A start time that is given
     * with the media is taken by the demuxer before it knows the media (its index, its length): a track that was opened that way,
     * as it is after the app was idle in the background or after the system ended the app, never told its length, and a seek in
     * milliseconds was then read as a part of the track and sent it to its end. The whole track is loaded first and the player is
     * moved to the position when the track can seek and its length is known ([PlayerEventHandler.moveToResumeTarget]).
     */
    @Volatile var resumeWhole = false

    /**
     * Counts what moves the playback: a seek, a media that is opened, a stop, a new player. A watch over a position that was
     * asked for (the restart of "previous", the start time of a remote file) is only valid while the count stays the same, or it
     * would undo what the user did in the meantime.
     */
    @Volatile var moveCount = 0
        private set
    var seekable = false
    var pausable = false
    var previousMediaStats: IMedia.Stats? = null
        private set
    @Volatile var hasRenderer = false
        private set

    fun getVout(): IVLCVout? = mediaplayer.vlcVout

    private fun guardOf(player: MediaPlayer): NativeReleaseGuard = synchronized(nativeGuards) {
        nativeGuards.getOrPut(player) { NativeReleaseGuard() }
    }

    /**
     * Runs [block] on the current libvlc player, unless it is released or its release has started: checking
     * `isReleased` and making the call are one step as far as the release is concerned, see [NativeReleaseGuard].
     * Used for the calls that change the player while the user is working with a slider, and that can come
     * while the player is replaced.
     *
     * @param fallback what to return when there is no player to call
     */
    private fun <T> withPlayer(fallback: T, block: (MediaPlayer) -> T): T {
        val player = mediaplayer
        return guardOf(player).use(fallback) { if (player.isReleased) fallback else block(player) }
    }

    fun canDoPassthrough() = mediaplayer.hasMedia() && !mediaplayer.isReleased && mediaplayer.canDoPassthrough()

    fun getMedia(): IMedia? = mediaplayer.media

    fun play() {
        if (mediaplayer.hasMedia() && !mediaplayer.isReleased) mediaplayer.play()
    }

    fun pause(): Boolean {
        if (isPlaying() && mediaplayer.hasMedia() && pausable) {
            mediaplayer.pause()
            return true
        }
        return false
    }

    fun stop() {
        cancelResume()
        if (mediaplayer.hasMedia() && !mediaplayer.isReleased) mediaplayer.stop()
        setPlaybackStopped()
    }

    private fun releaseMedia() = mediaplayer.media?.let {
        it.setEventListener(null)
        it.release()
    }

    private var mediaplayerEventListener: MediaPlayerEventListener? = null
    /**
     * @param time where the playback is shown at (the saved position when the media goes on from it)
     * @param lengthHint the length of the media from the library, shown until libvlc tells the real one
     */
    internal suspend fun startPlayback(media: IMedia, listener: MediaPlayerEventListener, time: Long, lengthHint: Long = 0L) {
        mediaplayerEventListener = listener
        moveCount++
        // A media is opened: whatever was idle is not anymore
        idleSnapshot = null
        freezeGuard.onPlaying()
        resetPlaybackState(time, if (media.duration > 0L) media.duration else lengthHint)
        mediaplayer.setEventListener(null)
        withContext(Dispatchers.IO) { if (!mediaplayer.isReleased) mediaplayer.media = media.apply { if (hasRenderer) parse() } }
        mediaplayer.setEventListener(this@PlayerController)
        if (!mediaplayer.isReleased) {
            if (Settings.getInstance(context).getBoolean(KEY_EQUALIZER_ENABLED, false)) withContext(Dispatchers.IO) {
                val repository = EqualizerRepository.getInstance(context)
                setEqualizer(repository.getCurrentEqualizer(context).toEqState())
            } else {
                setEqualizer(null)
            }
            mediaplayer.setVideoTitleDisplay(MediaPlayer.Position.Disable, 0)
            mediaplayer.play()
        }
    }

    private fun resetPlaybackState(time: Long, duration: Long) {
        seekable = true
        pausable = true
        lastTime = time
        updateProgress(time, duration)
    }

    @MainThread
    fun restart() {
        moveCount++
        val mp = mediaplayer
        val volume:Int? = if (!mp.isReleased) mp.volume else null
        mediaplayer = newMediaPlayer()
        volume?.let {
            if (it > 100) {
                mediaplayer.volume = it
            }
        }
        release(mp)
    }

    /**
     * Releases the player of an audio playback that is paused and gives it a new, empty one, while what the user
     * sees stays: the playback is still paused, at the same position. [FreezeGuard] does it when the audio stayed
     * paused in the background, because a process that the system freezes must not hold an open audio output.
     * [PlaybackController.play][org.videolan.vlc.media.player.PlaybackController.play] opens the media again at
     * [IdleSnapshot.timeMs] when the playback goes on.
     *
     * @return what it takes to open the media again, null when the player is not in a state to be released
     */
    @MainThread
    fun releaseForIdle(): IdleSnapshot? {
        val old = mediaplayer
        if (!canReleaseForIdle()) return null
        val uri = old.media?.uri?.toString() ?: return null
        val time = try {
            old.time
        } catch (e: Exception) {
            -1L
        }
        // A track that was opened whole and was not moved to its saved position yet is still at its beginning: it goes on from the
        // saved position, which is the one that is shown
        val position = if (resumeWhole && resumeTarget > 0L) resumeTarget else if (time > 0L) time else getCurrentTime()
        cancelResume()
        val snapshot = IdleSnapshot(uri, position, getLength(), getRate())
        val volume = old.volume
        val state = playbackState
        disposePlayer(old)
        mediaplayer = newMediaPlayer()
        if (volume > 100) mediaplayer.volume = volume
        // The playback is released, not stopped: it stays paused, at the same position
        playbackState = state
        lastTime = position
        updateProgress(position, snapshot.length)
        idleSnapshot = snapshot
        return snapshot
    }

    /** True for an audio playback that is paused and can be opened again where it was: not a video, a stream that cannot seek, a cast or a recording. */
    private fun canReleaseForIdle() = isPaused() && !mediaplayer.isReleased && mediaplayer.hasMedia() && seekable
            && !hasRenderer && !RecordingManager.isRecording && !isVideoPlaying() && getVideoTracksCount() == 0

    /**
     * A change of the position has to reach what the playback goes on from. When the audio stayed paused in the background
     * for long and nobody released the player (see [FreezeGuard.releaseIfLate]) it is released first, or the change would be
     * made on a player that may not take it, and the playback would go on from the old position.
     */
    private fun releaseIfLate() {
        if (Looper.myLooper() == Looper.getMainLooper()) freezeGuard.releaseIfLate("the position was changed")
    }

    /** A seek while the player is released: it changes where the playback goes on, nothing else. */
    private fun seekIdle(snapshot: IdleSnapshot, time: Long) {
        // The length that was kept only cuts a seek when it is believable: a length that ends where the track was paused (it was
        // 0 or a part of the track) says nothing about the end, and a seek that it cut would send the track to its end
        val trusted = snapshot.length > snapshot.timeMs + SEEK_TRUST_MS
        val target = if (trusted) time.coerceIn(0L, snapshot.length) else time.coerceAtLeast(0L)
        snapshot.timeMs = target
        lastTime = target
        updateProgress(newTime = target)
    }

    /** A position was set by someone else: the position that a track that was opened whole was waiting to be moved to is not wanted anymore */
    private fun cancelResume() {
        if (resumeWhole) {
            resumeWhole = false
            resumeTarget = -1L
        }
    }

    fun setPosition(position: Float) {
        moveCount++
        cancelResume()
        releaseIfLate()
        idleSnapshot?.let {
            // Without a length a position in percent means nothing
            if (it.length > 0L) seekIdle(it, (position * it.length).toLong())
            return
        }
        if (seekable && mediaplayer.hasMedia() && !mediaplayer.isReleased) mediaplayer.position = position
    }

    fun setTime(time: Long, fast:Boolean = false) {
        moveCount++
        cancelResume()
        releaseIfLate()
        idleSnapshot?.let {
            seekIdle(it, time)
            return
        }
        if (seekable && mediaplayer.hasMedia() && !mediaplayer.isReleased) mediaplayer.setTime(time, fast)
    }

    /**
     * Asks for the same position again, because the first seek did not take (the watch of "previous" that goes back to the
     * start). It does not count as a move: the watch that asks for it is still the one that waits for the answer.
     */
    fun repeatSeek(time: Long) {
        cancelResume()
        idleSnapshot?.let {
            seekIdle(it, time)
            return
        }
        if (seekable && mediaplayer.hasMedia() && !mediaplayer.isReleased) mediaplayer.setTime(time, false)
    }

    /** The time at which the libvlc player really is, in milliseconds: -1 when it cannot be told (no media, a player that is released) */
    fun getLiveTime(): Long = idleSnapshot?.timeMs ?: withPlayer(-1L) { if (it.hasMedia()) it.time else -1L }

    fun isPlaying() = playbackState == PlaybackStateCompat.STATE_PLAYING

    fun isPaused() = playbackState == PlaybackStateCompat.STATE_PAUSED

    fun isVideoPlaying() = !mediaplayer.isReleased && mediaplayer.vlcVout.areViewsAttached()

    fun canSwitchToVideo() = getVideoTracksCount() > 0

    fun getVideoTracksCount() = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getVideoTracksCount() else 0

    fun getVideoTracks(): Array<out VlcTrack> = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getAllVideoTracks() else emptyArray()

    fun getVideoTrack():String = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getSelectedVideoTrack()?.getId() ?: "-1" else "-1"

    fun getCurrentVideoTrack(): VlcTrack? = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getSelectedVideoTrack() else null

    fun getAudioTracksCount() = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getAudioTracksCount() else 0

    fun getAudioTracks(): Array<out VlcTrack>? = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getAllAudioTracks() else emptyArray()

    fun getAudioTrack():String = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getSelectedAudioTrack()?.getId() ?: "-1" else "-1"

    fun setVideoTrack(index: String) = !mediaplayer.isReleased && mediaplayer.hasMedia() && mediaplayer.setVideoTrack(index)

    fun setAudioTrack(index: String) = !mediaplayer.isReleased && mediaplayer.hasMedia() && mediaplayer.setAudioTrack(index)

    fun unselectTrackType(trackType: VideoTracksDialog.TrackType) {
        val vlcTrackType = when(trackType) {
            VideoTracksDialog.TrackType.VIDEO -> 1
            VideoTracksDialog.TrackType.AUDIO -> 0
            VideoTracksDialog.TrackType.SPU -> 2
        }
        if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.unselectTrackType(vlcTrackType)
    }

    fun setAudioDigitalOutputEnabled(enabled: Boolean) = !mediaplayer.isReleased && mediaplayer.setAudioDigitalOutputEnabled(enabled)

    /**
     * Tells libvlc how to route the audio, now and for the players created later. libvlc is only touched when
     * it is not set up that way already, so this can be called on every change.
     *
     * libvlc has two ways to send compressed audio out: by itself, following the audio outputs (digital output
     * enabled), or to a device that is forced. Forcing a device stops libvlc from following the outputs and
     * from accepting a change of the digital output until the device is given back, hence the order of the calls.
     *
     * @return false if libvlc did not accept the change
     */
    @MainThread
    fun applyAudioRoute(plan: AtmosRoutePlan): Boolean {
        val accepted = applyAudioRouteToPlayer(plan)
        // a route that sends compressed audio out untouched (or no longer does) changes what the equalizer may do
        refreshEqualizerBypass()
        return accepted
    }

    @MainThread
    private fun applyAudioRouteToPlayer(plan: AtmosRoutePlan): Boolean {
        audioRoutePlan = plan
        val player = mediaplayer
        if (player.isReleased) return false
        val forced = plan.forcedDevice
        if (forced != null) {
            if (forcedAudioDevice == forced) return true
            val accepted = player.setAudioOutputDevice(forced)
            forcedAudioDevice = if (accepted) forced else null
            // a refused device makes libvlc stop following the audio outputs: give them back
            if (!accepted) player.setAudioOutputDevice(null)
            return accepted
        }
        if (forcedAudioDevice != null) {
            player.setAudioOutputDevice(null)
            forcedAudioDevice = null
        }
        return player.setAudioDigitalOutputEnabled(plan.digitalOutput)
    }

    /** Is the audio track in use a Dolby Atmos one? */
    fun isAtmosAudioSelected() = !mediaplayer.isReleased && mediaplayer.hasMedia() && mediaplayer.getSelectedAudioTrack()?.isAtmos() == true

    fun getAudioDelay() = withPlayer(0L) { if (it.hasMedia()) it.audioDelay else 0L }

    fun getSpuDelay() = if (mediaplayer.hasMedia() && !mediaplayer.isReleased) mediaplayer.spuDelay else 0L

    fun getRate() = idleSnapshot?.rate ?: withPlayer(1.0f) { if (it.hasMedia() && playbackState != PlaybackStateCompat.STATE_STOPPED) it.rate else 1.0f }

    fun setSpuDelay(delay: Long) = withPlayer(false) { it.hasMedia() && it.setSpuDelay(delay) }

    fun setVideoTrackEnabled(enabled: Boolean) = mediaplayer.setVideoTrackEnabled(enabled)

    fun addSubtitleTrack(path: String, select: Boolean) = mediaplayer.addSlave(IMedia.Slave.Type.Subtitle, path, select)

    fun addSubtitleTrack(uri: Uri, select: Boolean) = mediaplayer.addSlave(IMedia.Slave.Type.Subtitle, uri, select)

    fun getSpuTracks(): Array<out VlcTrack>? = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getAllSpuTracks() else emptyArray()

    fun getSpuTrack() = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getSelectedSpuTrack()?.getId() ?: "-1" else "-1"

    fun setSpuTrack(index: String) = !mediaplayer.isReleased && mediaplayer.hasMedia() && mediaplayer.setSpuTrack(index)

    fun getSpuTracksCount() = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getSpuTracksCount() else 0

    fun setAudioDelay(delay: Long) = withPlayer(false) { it.setAudioDelay(delay) }

    /**
     * Puts the equalizer where it belongs: on the audio session behind libvlc's audio output (see [EqualizerEngine]) or, only
     * when no audio effect can be created on the device, in libvlc. The equalizer filter of libvlc makes libvlc decode to PCM:
     * it never runs for compressed audio, which goes to the sink as it is.
     *
     * @param state the equalizer, null to turn it off
     */
    fun setEqualizer(state: EqState?) {
        equalizerState = state
        applyEqualizer()
    }

    private fun applyEqualizer() {
        val state = equalizerState
        val bypass = state != null && isCompressedAudioOutput()
        equalizerBypassed = bypass
        val kind = equalizerEngine.update(state, bypass)
        val libvlcEqualizer = if (state != null && kind == EqualizerEngine.Kind.LIBVLC && !bypass) libvlcEqualizerOf(state) else null
        // nothing to take out of libvlc when it never had one
        if (libvlcEqualizer == null && !libvlcEqualizerSet) return
        withPlayer(false) {
            val accepted = it.setEqualizer(libvlcEqualizer)
            libvlcEqualizerSet = libvlcEqualizer != null
            accepted
        }
    }

    /** The audio that plays changed (its route, its track): the equalizer goes off for compressed audio and on again for PCM */
    private fun refreshEqualizerBypass() {
        if (equalizerState != null && isCompressedAudioOutput() != equalizerBypassed) applyEqualizer()
    }

    /** Does the audio that plays leave the device as it is, see [CompressedAudioRule] */
    private fun isCompressedAudioOutput(): Boolean {
        val plan = audioRoutePlan
        val digitalOutput = if (plan != null) plan.digitalOutput && !plan.unavailable else VLCOptions.isAudioDigitalOutputEnabled(settings)
        return CompressedAudioRule.isCompressed(digitalOutput, plan?.forcedDevice, selectedAudioCodec())
    }

    /** The codec of the audio track in use, null while libvlc does not tell */
    private fun selectedAudioCodec(): String? =
            if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getSelectedAudioTrack()?.getCodecName() else null

    /** The libvlc equalizer for the last resort, the one of libvlc has 10 bands */
    private fun libvlcEqualizerOf(state: EqState): MediaPlayer.Equalizer {
        val equalizer = MediaPlayer.Equalizer.create()
        equalizer.preAmp = EqBands.toLegacyPreamp(state.preampDb)
        val gains = EqBands.toLegacy(state.gainsDb)
        for (band in gains.indices) equalizer.setAmp(band, gains[band])
        return equalizer
    }

    @MainThread
    fun setVideoScale(scale: Float) {
        mediaplayer.scale = scale
    }

    fun setVideoAspectRatio(aspect: String?) {
        mediaplayer.aspectRatio = aspect
    }

    fun setRenderer(renderer: RendererItem?) {
        if (!mediaplayer.isReleased) mediaplayer.setRenderer(renderer)
        hasRenderer = renderer !== null
    }

    fun release(player: MediaPlayer = mediaplayer) {
        disposePlayer(player)
        setPlaybackStopped()
    }

    /** Releases [player] and the media that it plays, the state of the playback is left as it is. */
    private fun disposePlayer(player: MediaPlayer) {
        // No call that changes this player starts from now on; the ones that are running are waited for before the release
        val nativeGuard = guardOf(player)
        nativeGuard.close()
        player.setEventListener(null)
        if (isVideoPlaying()) player.vlcVout.detachViews()
        releaseMedia()
        launch(Dispatchers.IO) {
            nativeGuard.awaitIdle(NATIVE_CALLS_WAIT_MS)
            if (BuildConfig.DEBUG) { // Warn if player release is blocking
                try {
                    withTimeout(5000) { player.release() }
                } catch (exception: TimeoutCancellationException) {
                    launch { Toast.makeText(context, "media stop has timeouted!", Toast.LENGTH_LONG).show() }
                }
            } else player.release()
        }
    }

    fun setSlaves(media: IMedia, mw: MediaWrapper) = launch {
        if (mediaplayer.isReleased) {
            // The player went away before it took the media: nobody else lets go of it
            media.release()
            return@launch
        }
        val slaves = mw.slaves
        slaves?.let { it.forEach { slave -> media.addSlave(slave) } }
        media.release()
        slaveRepository.getSlaves(mw.location).forEach { slave ->
            if (!slaves.contains(slave)) mediaplayer.addSlave(slave.type, slave.uri.toUri(), false)
        }
        slaves?.let { slaveRepository.saveSlaves(mw) }
    }

    private fun newMediaPlayer() : MediaPlayer {
        return MediaPlayer(VLCInstance.getInstance(context)).apply {
            val plan = audioRoutePlan
            setAudioDigitalOutputEnabled(plan?.digitalOutput ?: VLCOptions.isAudioDigitalOutputEnabled(settings))
            VLCOptions.getAout(settings)?.let { setAudioOutput(it) }
            // a forced device goes after the output module, the plan is applied to the new player from scratch
            forcedAudioDevice = null
            libvlcEqualizerSet = false
            plan?.forcedDevice?.let { if (setAudioOutputDevice(it)) forcedAudioDevice = it }
            setRenderer(PlaybackService.renderer.value)
            this.vlcVout.addCallback(this@PlayerController)
        }
    }

    override fun onSurfacesCreated(vlcVout: IVLCVout?) {}

    override fun onSurfacesDestroyed(vlcVout: IVLCVout?) {
        switchToVideo = false
    }

    fun getCurrentTime() = progress.value?.time ?: 0L

    /** The position of the player in milliseconds, the one where the playback goes on when the player was released while idle */
    fun getRealTime(): Long = idleSnapshot?.timeMs ?: if (resumeWhole && resumeTarget > 0L) resumeTarget else mediaplayer.time

    fun getLength() = progress.value?.length ?: 0L

    fun setRate(rate: Float, save: Boolean) {
        val applied = withPlayer(false) {
            it.rate = rate
            true
        }
        if (applied) speed.postValue(rate)
    }

    /**
     * Update current media meta and return true if player needs to be updated
     *
     * @param id of the Meta event received, -1 for none
     * @return true if UI needs to be updated
     */
    internal fun updateCurrentMeta(id: Int, mw: MediaWrapper?): Boolean {
        if (id == IMedia.Meta.Publisher) return false
        // The tags are read from the media that the player holds, through JNI: the release of that player waits until the read is over,
        // and no read starts on a player that is being released (the title of a radio changes at any time, also while it is replaced)
        if (mw != null) withPlayer(Unit) {
            try {
                mw.updateMeta(it)
            } catch (e: RuntimeException) {
                // libvlc throws when the media was released while its tags were read: they are read again at the next change
                Log.w(TAG, "Unable to read the tags of the media", e)
            }
        }
        // the tags bring back the address as the title of an entry of a playlist file that has none
        if (mw != null) EntryTitle.keep(mw)
        return id != IMedia.Meta.NowPlaying || mw?.nowPlaying !== null
    }

    /** The video track that plays now, null when there is none or when it is not known */
    internal fun currentVideoTrack(): IMedia.VideoTrack? = withPlayer<IMedia.VideoTrack?>(null) { mp ->
        try {
            mp.getSelectedTrack(IMedia.Track.Type.Video) as? IMedia.VideoTrack
        } catch (e: RuntimeException) {
            null
        }
    }

    /**
     * A tag of the media that the player holds, to tell whether what is shown is still up to date. It is read the way
     * [updateCurrentMeta] reads the tags (the release of the player waits for it, the text is cleaned), and the reference
     * to the media that the player hands out at each call is let go: a media that is never let go is never freed.
     *
     * @param id the kind of tag, see [IMedia.Meta]
     * @param trim true for the tags that are shown without the spaces around them
     * @return the text, null when there is none or when the media can not be read
     */
    internal fun currentTag(id: Int, trim: Boolean): String? = withPlayer<String?>(null) { mp ->
        val media = mp.media ?: return@withPlayer null
        try {
            val text = TagText.clean(media.getMeta(id, true))
            if (trim) text?.trim() else text
        } catch (e: RuntimeException) {
            null
        } finally {
            media.release()
        }
    }

    /**
     * When changing current media, setPreviousStats is called to store statistics related to the
     * media. SetCurrentStats is called in the case where repeating is set to
     * PlaybackStateCompat.REPEAT_MODE_ONE, and the current media should not be released, as
     * it is still in use.
     */
    fun setCurrentStats() {
        val media = mediaplayer.media ?: return
        previousMediaStats = media.stats
    }

    fun setPreviousStats() {
        val media = mediaplayer.media ?: return
        previousMediaStats = media.stats
        media.release()
    }

    fun updateViewpoint(yaw: Float, pitch: Float, roll: Float, fov: Float, absolute: Boolean) = mediaplayer.updateViewpoint(yaw, pitch, roll, fov, absolute)

    fun navigate(where: Int) = mediaplayer.navigate(where)

    fun getChapters(title: Int): Array<out MediaPlayer.Chapter>? = if (!mediaplayer.isReleased) mediaplayer.getChapters(title) else emptyArray()

    fun getTitles(): Array<out MediaPlayer.Title>? = if (!mediaplayer.isReleased) mediaplayer.titles else emptyArray()

    fun getChapterIdx() = if (!mediaplayer.isReleased) mediaplayer.chapter else -1

    fun setChapterIdx(chapter: Int) {
        if (!mediaplayer.isReleased) mediaplayer.chapter = chapter
    }

    fun getTitleIdx() = if (!mediaplayer.isReleased) mediaplayer.title else -1

    fun setTitleIdx(title: Int) {
        if (!mediaplayer.isReleased)  mediaplayer.title = title
    }

    fun getVolume() = if (!mediaplayer.isReleased) mediaplayer.volume else 100

    fun setVolume(volume: Int) = if (!mediaplayer.isReleased) mediaplayer.setVolume(volume) else -1

    suspend fun expand(): IMediaList? {
        return mediaplayer.media?.let {
            return withContext(playerContext) {
                mediaplayer.setEventListener(null)
                val items = it.subItems()
                it.release()
                mediaplayer.setEventListener(this@PlayerController)
                items
            }
        }
    }

    private var lastTime = 0L
    var lastPosition = 0F
    private val eventChannel = Channel<MediaPlayer.Event>(capacity = Channel.UNLIMITED)

    init {
        coroutineContext.job.invokeOnCompletion {
            eventChannel.close()
            equalizerEngine.release()
        }
        launch(Dispatchers.Main.immediate) {
            for (event in eventChannel) {
                when (event.type) {
                    MediaPlayer.Event.Playing -> {
                        playbackState = PlaybackStateCompat.STATE_PLAYING
                        freezeGuard.onPlaying()
                    }
                    MediaPlayer.Event.Paused -> {
                        playbackState = PlaybackStateCompat.STATE_PAUSED
                        freezeGuard.onPaused()
                    }
                    MediaPlayer.Event.EncounteredError -> setPlaybackStopped()
                    // the audio track in use tells whether the audio leaves the device compressed: the equalizer follows
                    MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESSelected ->
                        if (event.esChangedType == IMedia.Track.Type.Audio) refreshEqualizerBypass()
                    MediaPlayer.Event.PausableChanged -> pausable = event.pausable
                    MediaPlayer.Event.SeekableChanged -> seekable = event.seekable
                    MediaPlayer.Event.LengthChanged -> updateProgress(newLength = event.lengthChanged)
                    MediaPlayer.Event.TimeChanged -> {
                        val time = event.timeChanged
                        // A track that was opened whole waits to be moved to its saved position: that position stays on the screen
                        // (the player is at 0:00 meanwhile)
                        if (!(resumeWhole && resumeTarget > 0L) && (time - lastTime).absoluteValue > 950L) {
                            updateProgress(newTime = time)
                            lastTime = time
                        }
                    }
                    MediaPlayer.Event.PositionChanged -> {
                        lastPosition = event.positionChanged
                    }
                }
                mediaplayerEventListener?.onEvent(event)
            }
        }
    }

    @JvmOverloads
    fun updateProgress(newTime: Long = progress.value?.time ?: 0L, newLength: Long = progress.value?.length ?: 0L) {
        progress.value = progress.value?.apply { time = newTime; length = newLength }
    }

    override fun onEvent(event: MediaPlayer.Event?) {
        if (event != null) eventChannel.trySend(event)
    }

    private fun setPlaybackStopped() {
        moveCount++
        idleSnapshot = null
        freezeGuard.onStopped()
        playbackState = PlaybackStateCompat.STATE_STOPPED
        updateProgress(0L, 0L)
        lastTime = 0L
    }

    //    private fun onPlayerError() {
//        launch(UI) {
//            restart()
//            Toast.makeText(context, context.getString(R.string.feedback_player_crashed), Toast.LENGTH_LONG).show()
//        }
//    }
    companion object {
        @Volatile var playbackState = PlaybackStateCompat.STATE_NONE
            private set
    }
}

const val NO_LENGTH_PROGRESS_MAX = 1000

/** A length that is not longer than the position by this much is not believed to be the end of a track (see [PlayerController.releaseForIdle]) */
private const val SEEK_TRUST_MS = 1_000L
class Progress(var time: Long = 0L, var length: Long = 0L)

internal interface MediaPlayerEventListener {
    suspend fun onEvent(event: MediaPlayer.Event)
}

private fun Array<IMedia.Slave>?.contains(item: IMedia.Slave) : Boolean {
    if (this == null) return false
    for (slave in this) if (slave.uri == item.uri) return true
    return false
}