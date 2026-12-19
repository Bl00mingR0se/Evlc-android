/*
 * ************************************************************************
 *  PlaybackController.kt
 * *************************************************************************
 * Copyright © 2026 VLC authors and VideoLAN
 * Author: Nicolas POMEPUY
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
 *
 *
 */

package org.videolan.vlc.media.player

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.core.net.toUri
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.FactoryManager
import org.videolan.libvlc.RendererItem
import org.videolan.libvlc.interfaces.IMediaFactory
import org.videolan.libvlc.util.AndroidUtil
import org.videolan.medialibrary.interfaces.Medialibrary
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.resources.AndroidDevices
import org.videolan.resources.AppContextProvider
import org.videolan.resources.EXIT_PLAYER
import org.videolan.resources.PLAY_FROM_SERVICE
import org.videolan.resources.TV_AUDIOPLAYER_ACTIVITY
import org.videolan.resources.VLCInstance
import org.videolan.resources.VLCOptions
import org.videolan.tools.AUDIO_STOP_AFTER
import org.videolan.tools.AppScope
import org.videolan.tools.DAV1D_THREAD_NUMBER
import org.videolan.tools.HTTP_USER_AGENT
import org.videolan.tools.KEY_AUDIO_FORCE_OPEN_PLAYER
import org.videolan.tools.Settings
import org.videolan.tools.isAppStarted
import org.videolan.tools.putSingle
import org.videolan.vlc.PlaybackService
import org.videolan.vlc.R
import org.videolan.vlc.gui.video.VideoPlayerActivity
import org.videolan.vlc.media.MediaUtils
import org.videolan.vlc.media.PLAYLIST_AUDIO_REPEAT_MODE_KEY
import org.videolan.vlc.media.PLAYLIST_VIDEO_REPEAT_MODE_KEY
import org.videolan.vlc.media.PREVIOUS_LIMIT_DELAY
import org.videolan.vlc.media.PlaybackServiceCallback
import org.videolan.vlc.recording.RecordingManager
import org.videolan.vlc.media.PlayerController
import org.videolan.vlc.media.PlaylistManager
import org.videolan.vlc.media.PlaylistOrchestrator
import org.videolan.vlc.media.WaitConfirmation
import org.videolan.vlc.media.chiptune.ChiptuneAudioRouter
import org.videolan.vlc.media.persistence.ResumeStatus
import org.videolan.vlc.media.queue.PlayQueue
import org.videolan.vlc.media.queue.QueueNavigator
import org.videolan.vlc.util.FileUtils
import org.videolan.vlc.util.FontCache
import org.videolan.vlc.util.IntentGuard
import org.videolan.vlc.util.StreamHeaders
import org.videolan.vlc.util.StreamSafety
import org.videolan.vlc.util.setResumeProgram
import org.videolan.vlc.util.updateNextProgramAfterThumbnailGeneration
import org.videolan.vlc.util.isPodcastEpisode

/**
 * Manages playback lifecycle execution, mode switching, and LibVLC player controls.
 */
class PlaybackController(
    private val playlistManager: PlaylistOrchestrator,
    private val player: PlayerController,
    private val playQueue: PlayQueue,
    private val navigator: QueueNavigator,
    private val eventHandler: PlayerEventHandler,
    private val medialibrary: Medialibrary,
    private val service: PlaybackServiceCallback,
    private val settings: SharedPreferences,
    private val ctx: Context
) {

    private val mediaFactory = FactoryManager.getFactory(IMediaFactory.factoryId) as IMediaFactory

    fun play() {
        if (!playQueue.hasMedia()) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { play() }
            return
        }
        // An audio playback that stayed paused in the background has no player anymore, or a stale one (FreezeGuard):
        // the media is opened again with a new player, at the position where it was paused
        val resumeAt = player.freezeGuard.prepareResume()
        if (resumeAt != null) {
            playlistManager.launch { playIndex(playlistManager.currentIndex, forceResume = true, startTimeOverride = resumeAt) }
        } else {
            player.play()
        }
    }

    fun pause() {
        if (player.pause()) {
            playlistManager.savePosition()
            playlistManager.launch {
                playlistManager.saveCurrentMedia()
                playlistManager.saveMediaList()
            }
            if (playlistManager.getCurrentMedia()?.isPodcastEpisode == true) playlistManager.saveMediaMeta()
        }
    }

    @MainThread
    fun next(force: Boolean = false) {
        playQueue.getMedia(playlistManager.currentIndex)?.let {
            if (it.type == MediaWrapper.TYPE_VIDEO || it.isPodcastEpisode) playlistManager.saveMediaMeta()
        }
        val size = playQueue.size
        if (force || navigator.repeating.value != PlaybackStateCompat.REPEAT_MODE_ONE) {
            navigator.pushPrevious(playlistManager.currentIndex)
            playlistManager.currentIndex = navigator.nextIndex
            if (size == 0 || playlistManager.currentIndex < 0 || playlistManager.currentIndex >= size) {
                Log.w("VLC/PlaybackController", "Warning: invalid next index, aborted !")
                stop()
                return
            }
            playlistManager.videoBackground = playlistManager.videoBackground || (!player.isVideoPlaying() && player.canSwitchToVideo())
        }
        playlistManager.launch { playIndex(playlistManager.currentIndex) }
    }

    fun restart() {
        val isPlaying = player.isPlaying() && playlistManager.isAudioList()
        stop()
        if (isPlaying) service.loadLastAudio()
    }

    fun stop(systemExit: Boolean = false, video: Boolean = false) {
        // E-VLC: a live stream that waits to be asked for again is let go, and its network and silence are not watched anymore
        eventHandler.onPlaybackStopped()
        RecordingManager.finish(ctx)
        playlistManager.clearABRepeat()
        if (playlistManager.stopAfter != -1) settings.putSingle(AUDIO_STOP_AFTER, playlistManager.stopAfter)
        playlistManager.stopAfter = -1
        playlistManager.videoBackground = false
        val currentMedia: MediaWrapper? = playlistManager.getCurrentMedia()
        val job: Job? = if (currentMedia != null) {
            playlistManager.savePosition(video = video)
            playlistManager.launch(start = CoroutineStart.UNDISPATCHED) {
                playlistManager.saveMediaMeta().join()
                if (AndroidDevices.isAndroidTv && AndroidUtil.isOOrLater && video) {
                    setResumeProgram(service.context, currentMedia)
                    updateNextProgramAfterThumbnailGeneration(service.lifecycleOwner, service.context, currentMedia)
                }
            }
        } else null
        service.setSleepTimer(null)
        playQueue.removeEventListener(playlistManager)
        navigator.clearHistory()
        playlistManager.currentIndex = -1
        if (systemExit) player.release() else player.restart()
        playQueue.clear()
        PlaylistManager.showAudioPlayer.value = false
        service.onPlaybackStopped(systemExit)
        LocalBroadcastManager.getInstance(ctx).sendBroadcast(Intent(EXIT_PLAYER))
        if (systemExit) playlistManager.launch(start = CoroutineStart.UNDISPATCHED) {
            job?.join()
            playlistManager.cancel()
            player.cancel()
        }
        PlaylistManager.playingState.value = false
    }

    @MainThread
    fun previous(force: Boolean) {
        playQueue.getMedia(playlistManager.currentIndex)?.let { if (it.type == MediaWrapper.TYPE_VIDEO) playlistManager.saveMediaMeta() }
        if (navigator.hasPrevious() &&
            ((force || !player.seekable || (player.getCurrentTime() < PREVIOUS_LIMIT_DELAY) || (navigator.lastPrevious != -1L && System.currentTimeMillis() - navigator.lastPrevious < PREVIOUS_LIMIT_DELAY)))) {
            val size = playQueue.size
            playlistManager.currentIndex = navigator.prevIndex
            navigator.popPrevious()
            if (size == 0 || navigator.prevIndex < 0 || playlistManager.currentIndex >= size) {
                Log.w("VLC/PlaybackController", "Warning: invalid previous index, aborted !")
                player.stop()
                return
            }
            // The position that was kept to resume the media that is left is not a position of the media that comes
            playlistManager.savedTime = 0L
            playlistManager.launch { playIndex(playlistManager.currentIndex) }
            navigator.lastPrevious = -1L
        } else {
            jumpToStart()
            navigator.lastPrevious = System.currentTimeMillis()
        }
    }

    /**
     * "Previous" on a media that is past its first seconds goes back to its start, 0 ms. The position that was kept to
     * resume the media (the one of the last pause, still there after a long sleep) is not where the media starts: it is
     * dropped, or the next time the media is opened it would go on from there.
     * The time is set, not a part of the length: a player that was released while it was idle ([FreezeGuard]) may not
     * know the length, and then a part of it means nothing.
     */
    @MainThread
    private fun jumpToStart() {
        playlistManager.savedTime = 0L
        val before = player.getCurrentTime()
        // Through the service: it tells the media session, the notification and the widgets about the new position too
        service.setTime(0L)
        // A player that was released only knows where the playback goes on from: that is kept on the disk as well
        if (player.idleSnapshot != null) playlistManager.savePosition()
        confirmRestart(before)
    }

    /** The watch over the last restart to the start of the media, see [confirmRestart] */
    private var restartWatch: Job? = null

    /**
     * The player is asked for 0 ms and does not answer. A seek that comes while the media that was just opened is not ready
     * (the playback that goes on after an idle release opens the media again at the position where it was paused, with a start
     * time) can be dropped: the song then plays on from where it was, and the next press already counts as a second one and goes
     * to the previous song. So the position is looked at again after a short wait. A playback that is still past its first
     * seconds is asked again, and when that does not take either, the media is opened again at 0 ms. Anything else that moves
     * the playback in the meantime (another seek, another media, a stop) ends the watch: it is not its business anymore.
     * Only for audio that plays or is paused: a video, and a playback with an A-B repeat, keep what they did.
     *
     * @param before the position of the playback when "previous" was pressed, in milliseconds
     */
    @MainThread
    private fun confirmRestart(before: Long) {
        restartWatch?.cancel()
        restartWatch = null
        if (before <= RESTART_DONE_MS || player.isVideoPlaying() || player.getVideoTracksCount() > 0 || playlistManager.abRepeat.value != null) return
        val move = player.moveCount
        val wasPlaying = player.isPlaying()
        restartWatch = playlistManager.launch {
            for (attempt in 1..RESTART_TRIES) {
                delay(RESTART_CHECK_MS)
                if (player.moveCount != move) return@launch
                val now = player.getLiveTime()
                // The time cannot be told, or the restart took
                if (now < 0L || now <= RESTART_DONE_MS) return@launch
                Log.w("VLC/PlaybackController", "The restart to 0 ms did not take: the playback is at $now ms (look $attempt of $RESTART_TRIES)")
                if (attempt < RESTART_TRIES) {
                    player.repeatSeek(0L)
                } else if (wasPlaying && player.isPlaying()) {
                    playIndex(playlistManager.currentIndex, forceResume = true, startTimeOverride = 0L, reopen = true)
                }
            }
        }
    }

    @MainThread
    fun shuffle() {
        if (!navigator.isShuffling) navigator.clearHistory()
        navigator.isShuffling = !navigator.isShuffling
        playlistManager.savePosition()
        playlistManager.launch { playlistManager.determinePrevAndNextIndices() }
    }

    private fun setRepeatTypeFromSettings() {
        AppScope.launch {
            navigator.repeating.emit(
                if (playlistManager.getCurrentMedia()?.type == MediaWrapper.TYPE_VIDEO) {
                    settings.getInt(PLAYLIST_VIDEO_REPEAT_MODE_KEY, PlaybackStateCompat.REPEAT_MODE_NONE)
                } else {
                    settings.getInt(PLAYLIST_AUDIO_REPEAT_MODE_KEY, PlaybackStateCompat.REPEAT_MODE_NONE)
                }
            )
        }
    }

    @MainThread
    fun setRepeatType(repeatType: Int) {
        AppScope.launch { navigator.repeating.emit(repeatType) }
        if (playlistManager.getCurrentMedia()?.type == MediaWrapper.TYPE_VIDEO) {
            settings.putSingle(PLAYLIST_VIDEO_REPEAT_MODE_KEY, repeatType)
        } else {
            settings.putSingle(PLAYLIST_AUDIO_REPEAT_MODE_KEY, repeatType)
        }
        playlistManager.savePosition()
        playlistManager.launch { playlistManager.determinePrevAndNextIndices() }
    }

    fun setRenderer(item: RendererItem?) {
        player.setRenderer(item)
        PlaylistManager.showAudioPlayer.value = PlayerController.playbackState != PlaybackStateCompat.STATE_STOPPED && (item !== null || !player.isVideoPlaying())
    }

    /**
     * @param startTimeOverride when it is not negative, the position in milliseconds at which the media starts: the
     * playback goes on where it was paused after the player was released ([FreezeGuard]). It is not a new playback:
     * the play count and the metadata of the media are not handled again.
     * @param reopen the media that plays is opened again after it broke (a live stream that is asked for again): it
     * is a new playback only if the first one never got to play, so that the play count does not go up at each try
     */
    suspend fun playIndex(index: Int, flags: Int = 0, forceResume: Boolean = false, forceRestart: Boolean = false, startTimeOverride: Long = -1L, reopen: Boolean = false) {
        FontCache.await(service.context) {
            service.showToast(service.getString(R.string.font_cache_building), Toast.LENGTH_LONG)
        }

        val wasPlaying = player.isPlaying()
        playlistManager.videoBackground = playlistManager.videoBackground || (!player.isVideoPlaying() && player.canSwitchToVideo())
        if (playQueue.size == 0) {
            Log.w("VLC/PlaybackController", "Warning: empty media list, nothing to play !")
            return
        }
        // A new playback starts: the previous "media ended" marker only exists to protect
        // the end-of-media position of the media that just ended. It must not keep preventing
        // the progress of this media from being saved (e.g. when a shuffle replay selects it again).
        playlistManager.endReachedFor = null
        playlistManager.currentIndex = if (playQueue.isValidPosition(index)) {
            index
        } else {
            Log.w("VLC/PlaybackController", "Warning: index $index out of bounds")
            0
        }

        val mw = playQueue.getMedia(playlistManager.currentIndex) ?: return
        RecordingManager.onPlayback(ctx, mw)
        // The saved position comes from the library: a media that is not indexed (a link from another app) or an entry
        // that cannot be read is played from the start, it must not stop the playback
        val mediaFromMl = IntentGuard.orElse("The library lookup of the media to play", null) { medialibrary.getMedia(mw.uri) }
        if (mediaFromMl != null) {
            mw.time = mediaFromMl.time
            // The length is shown until libvlc tells it, and it is what a saved position is checked against
            if (mw.length <= 0L) mw.length = mediaFromMl.length
        }

        val isInCustomPiP: Boolean = service.isInPiPMode.value ?: false
        if (mw.type == MediaWrapper.TYPE_VIDEO && !isAppStarted() && !isInCustomPiP) playlistManager.videoBackground = true
        val isVideoPlaying = mw.type == MediaWrapper.TYPE_VIDEO && player.isVideoPlaying()
        setRepeatTypeFromSettings()
        if (!playlistManager.videoBackground && isVideoPlaying) mw.addFlags(MediaWrapper.MEDIA_VIDEO)
        if (playlistManager.videoBackground) mw.addFlags(MediaWrapper.MEDIA_FORCE_AUDIO)
        if (playlistManager.isBenchmark) mw.addFlags(MediaWrapper.MEDIA_BENCHMARK)
        playlistManager.parsed = false
        player.switchToVideo = false
        if (mw.uri.scheme == "content") withContext(Dispatchers.IO) { MediaUtils.retrieveMediaTitle(mw) }

        if (mw.type != MediaWrapper.TYPE_VIDEO || isVideoPlaying || player.hasRenderer || mw.hasFlag(MediaWrapper.MEDIA_FORCE_AUDIO)) {
            var uri = withContext(Dispatchers.IO) { FileUtils.getUri(mw.uri) }
            if (uri == null) {
                skipMedia()
                return
            }
            // E-VLC: a MIDI file with no SoundFont set is rendered to a WAV file (off the main thread) that libvlc then plays
            uri = ChiptuneAudioRouter.prepare(ctx, uri) { service.showToast(service.getString(R.string.chiptune_rendering), Toast.LENGTH_LONG) }
            if (!playlistManager.isBenchmark && AndroidDevices.isTv && isVideoPlaying) {
                VideoPlayerActivity.startOpened(ctx, mw.uri, playlistManager.currentIndex)
            }
            val title = mw.getMetaLong(MediaWrapper.META_TITLE)
            if (title > 0) uri = "$uri#$title".toUri()

            val start: Long
            if (isVideoPlaying) {
                start = if (forceRestart || playlistManager.videoResumeStatus == ResumeStatus.NEVER) 0L else playlistManager.getStartTime(mw)
                if (start == 0L && (forceRestart || playlistManager.videoResumeStatus == ResumeStatus.NEVER)) playlistManager.savedTime = 0L
                if (!forceResume && playlistManager.videoResumeStatus == ResumeStatus.ASK && start > 0 && isAppStarted()) {
                    playlistManager.waitForConfirmation.postValue(WaitConfirmation(mw.title, index, flags))
                    return
                }
            } else {
                start = if (startTimeOverride >= 0L) startTimeOverride
                else if (forceRestart || playlistManager.audioResumeStatus == ResumeStatus.NEVER) 0L else playlistManager.getStartTime(mw)
                if (start == 0L && (forceRestart || playlistManager.audioResumeStatus == ResumeStatus.NEVER)) playlistManager.savedTime = 0L
                if (!forceResume && playlistManager.audioResumeStatus == ResumeStatus.ASK && start > 0 && isAppStarted()) {
                    val confirmation = WaitConfirmation(mw.title, index, flags)
                    playlistManager.waitForConfirmationAudio.postValue(confirmation)
                    return
                }
            }

            // E-VLC: Kodi style "url|User-Agent=x&Referer=y" addresses are cut into the address and libvlc options.
            // The address that libvlc gets has no control character (a line break in it could add a line to the request), the options
            // are the user agent, the referrer and the caching only: that is all a playlist may ask for (see StreamSafety.playerSetting)
            val streamHeaders = StreamHeaders.split(uri.toString())
            val media = mediaFactory.getFromUri(VLCInstance.getInstance(service.context), if (streamHeaders.url == uri.toString()) uri else streamHeaders.url.toUri())
            if (playlistManager.shouldDisableCookieForwarding) {
                playlistManager.shouldDisableCookieForwarding = false
                media.addOption(":no-http-forward-cookies")
            }
            // A user agent with a line break in it would add a line to the request: only what can be a header value is sent
            settings.getString(HTTP_USER_AGENT, null)?.trim()?.takeIf { StreamSafety.isSafeHeaderValue(it) }?.let {
                media.addOption(":http-user-agent=$it")
            }
            streamHeaders.options.forEach { media.addOption(it) }
            val dav1dThreadNumber = settings.getString(DAV1D_THREAD_NUMBER, "")?.toIntOrNull() ?: 0
            if (dav1dThreadNumber >= 1) {
                media.addOption(":dav1d-thread-frames=$dav1dThreadNumber")
            }
            // E-VLC: an audio track that goes on from a saved position is opened WHOLE, from 0:00, and the player is moved to the position
            // when the track can seek and its length is known (PlayerEventHandler.moveToResumeTarget). A start time that is given with the
            // media is taken by the demuxer before it knows the track: a track that was reloaded that way (after the app was idle in the
            // background, or after the system ended the app) never told its length, and what is based on the length went wrong with it.
            val openWhole = mw.type != MediaWrapper.TYPE_VIDEO && !player.hasRenderer && start > 0L
            media.addOption(":start-time=${if (openWhole) 0L else start / 1000L}")
            media.addOption(":no-sout-chromecast-video")
            VLCOptions.setMediaOptions(media, ctx, flags or mw.flags, PlaybackService.hasRenderer(), mw.width, mw.height)
            if (!player.hasRenderer) RecordingManager.mediaOptions(mw).forEach { media.addOption(it) }

            if (playlistManager.isBenchmark) {
                media.addOption(":no-audio")
                media.addOption(":no-spu")
                if (playlistManager.isHardware) {
                    media.addOption(":codec=mediacodec_ndk,mediacodec_jni,none")
                    playlistManager.isHardware = false
                }
            }
            media.setEventListener(eventHandler)
            // A remote file may not be able to go to its start time before its index is read (see PlayerController.resumeTarget)
            val scheme = mw.uri.scheme?.lowercase()
            player.resumeTarget = if (openWhole || (start > 0L && (scheme == "http" || scheme == "https"))) start else -1L
            player.resumeWhole = openWhole
            player.startPlayback(media, eventHandler, start, if (openWhole) mw.length else 0L)
            if (openWhole) eventHandler.watchResumeTarget()
            player.setSlaves(media, mw)
            if (browserAudioActive) player.setVolume(0)
            if (!reopen) playlistManager.newMedia = startTimeOverride < 0L
            playlistManager.determinePrevAndNextIndices()
            service.onNewPlayback()
            if (Settings.tvUI && !wasPlaying && settings.getBoolean(KEY_AUDIO_FORCE_OPEN_PLAYER, false)) {
                ctx.startActivity(Intent().setClassName(ctx, TV_AUDIOPLAYER_ACTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        } else {
            if (player.isPlaying()) player.stop()
            // A video is opened by its own player: nothing waits to be moved
            player.resumeWhole = false
            player.resumeTarget = -1L
            VideoPlayerActivity.startOpened(ctx, mw.uri, playlistManager.currentIndex)
        }
    }

    fun skipMedia() {
        if (playlistManager.currentIndex != navigator.nextIndex) next()
        else stop()
    }

    fun onServiceDestroyed() {
        eventHandler.onPlaybackStopped()
        player.freezeGuard.detach()
        player.release()
    }

    private var browserAudioActive = false
    private var preBrowserVolume = -1

    fun setBrowserAudio(enable: Boolean) {
        if (browserAudioActive == enable) return
        browserAudioActive = enable
        if (enable) {
            preBrowserVolume = player.getVolume()
            player.setVolume(0)
        } else {
            player.setVolume(if (preBrowserVolume >= 0) preBrowserVolume else 100)
            preBrowserVolume = -1
        }
    }

    @MainThread
    fun switchToVideo(): Boolean {
        val media: MediaWrapper? = playlistManager.getCurrentMedia()
        if (media === null || media.hasFlag(MediaWrapper.MEDIA_FORCE_AUDIO) || !player.canSwitchToVideo()) {
            return false
        }
        val hasRenderer = player.hasRenderer
        playlistManager.videoBackground = false
        PlaylistManager.showAudioPlayer.postValue(false)
        if (player.isVideoPlaying() && !hasRenderer) {
            player.setVideoTrackEnabled(true)
            LocalBroadcastManager.getInstance(service.context).sendBroadcast(
                VideoPlayerActivity.getIntent(
                    PLAY_FROM_SERVICE,
                    media, false, playlistManager.currentIndex
                )
            )
        } else if (!player.switchToVideo) {
            VideoPlayerActivity.startOpened(AppContextProvider.appContext, media.uri, playlistManager.currentIndex)
            if (!hasRenderer) player.switchToVideo = true
        }
        return true
    }

    fun setVideoTrackEnabled(enabled: Boolean) {
        if (!playQueue.hasMedia()) return
        if (enabled) playlistManager.getCurrentMedia()?.addFlags(MediaWrapper.MEDIA_VIDEO)
        else playlistManager.getCurrentMedia()?.removeFlags(MediaWrapper.MEDIA_VIDEO)
        player.setVideoTrackEnabled(enabled)
    }
}

/** A restart to the start of the media took when the playback is at most this far from it, in milliseconds */
private const val RESTART_DONE_MS = 3_000L

/** How long a restart is given to take before the position is looked at, in milliseconds, and how many looks there are at most */
private const val RESTART_CHECK_MS = 600L
private const val RESTART_TRIES = 3
