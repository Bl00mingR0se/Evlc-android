/*
 * ************************************************************************
 *  PlayerEventHandler.kt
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

import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.AndroidUtil
import org.videolan.medialibrary.interfaces.Medialibrary
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.resources.AndroidDevices
import org.videolan.resources.PlaybackProfileResolver
import org.videolan.resources.VLCOptions
import org.videolan.tools.KEY_ALWAYS_FAST_SEEK
import org.videolan.tools.KEY_HARDWARE_ACCELERATION
import org.videolan.vlc.BuildConfig
import org.videolan.vlc.PlaybackService
import org.videolan.vlc.R
import org.videolan.vlc.media.MediaPlayerEventListener
import org.videolan.vlc.media.PlaybackServiceCallback
import org.videolan.vlc.media.PlayerController
import org.videolan.vlc.media.PlaylistManager
import org.videolan.vlc.media.PlaylistOrchestrator
import org.videolan.vlc.recording.RecordingManager
import org.videolan.vlc.util.StreamSafety
import org.videolan.vlc.util.setResumeProgram
import org.videolan.vlc.util.updateNextProgramAfterThumbnailGeneration

/**
 * Encapsulates [IMedia.EventListener] and [MediaPlayerEventListener] handling for media player events.
 */
class PlayerEventHandler(
    private val service: PlaybackServiceCallback,
    private val playlistManager: PlaylistOrchestrator,
    private val player: PlayerController,
    private val medialibrary: Medialibrary,
    private val settings: SharedPreferences
) : IMedia.EventListener, MediaPlayerEventListener {

    private var lastTimeMetaSaved = 0L

    // E-VLC: live streams that break are asked for again (see ReconnectPolicy). All of it runs on the main thread.
    private val reconnectPolicy = ReconnectPolicy()
    private var reconnectJob: Job? = null
    private var reconnectAddress: String? = null
    private var watchdog: Job? = null
    private var networkWatcher: NetworkHandoffWatcher? = null
    private var lastEventAt = 0L

    /** How long the media that plays is, 0 while it is not known: a live stream has none */
    private var knownLength = 0L

    /** libvlc has told that the media that is open can seek: it tells it once the media is read, and a seek before that may be dropped */
    private var seekableReported = false

    /** The address of the media that plays, to count its tries */
    private var liveKey: String? = null

    /** The update of the tags that is waiting for its moment, see [scheduleMetaUpdate] */
    private var metaJob: Job? = null

    /** What the tags that changed since the last update asked for: the kind of change that counts most, see [metaRank] */
    private var pendingMetaId = IMedia.Meta.Publisher

    override fun onEvent(event: IMedia.Event) {
        var update = true
        when (event.type) {
            IMedia.Event.MetaChanged -> {
                if (BuildConfig.DEBUG) Log.i("VLC/PlayerEventHandler", "Media.Event.MetaChanged: ${event.metaId}")
                if (playlistManager.parsed) {
                    // The tags of a stream change one after the other: they are read and shown once, see scheduleMetaUpdate
                    scheduleMetaUpdate(event.metaId)
                    service.onMediaEvent(event)
                    return
                }
            }
            IMedia.Event.ParsedChanged -> {
                if (BuildConfig.DEBUG) Log.i("VLC/PlayerEventHandler", "Media.Event.ParsedChanged")
                player.updateCurrentMeta(-1, playlistManager.getCurrentMedia())
                playlistManager.parsed = true
            }
            else -> update = false
        }
        if (update) {
            service.onMediaEvent(event)
            if (playlistManager.parsed) {
                service.notifyTrackChanged()
                service.showNotification()
            }
        }
    }

    override suspend fun onEvent(event: MediaPlayer.Event) {
        lastEventAt = now()
        when (event.type) {
            MediaPlayer.Event.Opening -> {
                // a new media is opened: nothing is known about it yet
                knownLength = 0L
                seekableReported = false
                liveKey = null
            }
            MediaPlayer.Event.LengthChanged -> {
                knownLength = event.lengthChanged
                moveToResumeTarget()
            }
            MediaPlayer.Event.Buffering -> watchLiveStream()
            MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> stopWatching()
            MediaPlayer.Event.Playing -> {
                watchLiveStream()
                moveToResumeTarget()
                val mw: MediaWrapper? = withContext(Dispatchers.IO) {
                    playlistManager.getCurrentMedia()?.let { media ->
                        medialibrary.findMedia(media).apply {
                            if (type == -1) type = media.type
                        }
                    }
                }
                if (mw == null) return
                if (playlistManager.newMedia) {
                    playlistManager.loadMediaMeta(mw)
                    mw.length = player.getLength()
                    playlistManager.saveMediaList()
                    playlistManager.savePosition()
                    playlistManager.saveCurrentMedia()
                    playlistManager.newMedia = false
                    if (player.hasRenderer || (!player.isVideoPlaying() && (mw.hasFlag(MediaWrapper.MEDIA_FORCE_AUDIO) || !player.canSwitchToVideo()))) {
                        PlaylistManager.showAudioPlayer.value = true
                    }
                    playlistManager.savePlaycount(mw)
                    if (mw.title == mw.fileName || (mw.type == MediaWrapper.TYPE_STREAM && (mw.title != player.currentTag(IMedia.Meta.Title, true) || mw.artistName != player.currentTag(IMedia.Meta.Artist, true)))) {
                        refreshTrackMeta(mw)
                    }
                }
                PlaylistManager.playingState.value = true
            }
            MediaPlayer.Event.EndReached -> {
                // A channel of the guide that ends is a channel that broke: it is asked for again, the playback does not go on to the next media
                if (isReconnectPending() || reconnectLiveStream("the stream ended", channelOnly = true)) return
                playlistManager.clearABRepeat()
                // A media that ended has no position to resume: what was kept for it must not become the start of the one that comes
                playlistManager.savedTime = 0L
                playlistManager.getCurrentMedia()?.addFlags(MediaWrapper.MEDIA_FROM_START)
                if (playlistManager.currentIndex != playlistManager.nextIndex) {
                    playlistManager.endReachedFor = playlistManager.getCurrentMedia()?.uri.toString()
                    playlistManager.saveMediaMeta(true)
                    if (playlistManager.isBenchmark) player.setPreviousStats()
                    if (playlistManager.nextIndex == -1) playlistManager.savePosition(reset = true)
                }
                if (playlistManager.stopAfter == playlistManager.currentIndex) {
                    if (BuildConfig.DEBUG) Log.d("AUDIO_STOP_AFTER", "reset")
                    playlistManager.stopAfter = -1
                    playlistManager.stop()
                } else {
                    if (playlistManager.isBenchmark) player.setCurrentStats()
                    playlistManager.determinePrevAndNextIndices(true)
                    if (!playlistManager.hasNext()) playlistManager.getCurrentMedia()?.let {
                        if (AndroidDevices.isAndroidTv && AndroidUtil.isOOrLater && !playlistManager.isAudioList()) {
                            setResumeProgram(service.context, it)
                            updateNextProgramAfterThumbnailGeneration(service.lifecycleOwner, service.context, it)
                        }
                    }
                    playlistManager.next()
                }
            }
            MediaPlayer.Event.EncounteredError -> {
                // A live stream that broke while its recording was working goes on with the recording: the file is opened in append mode
                // when the stream is asked for again. A recording that wrote nothing may be what the stream could not play with.
                if (!recordingSurvivesBreak() && RecordingManager.abandon(service.context)) {
                    // The recording may be what the stream could not play with: try once more without it
                    service.showToast(service.getString(R.string.recording_failed), Toast.LENGTH_LONG, true)
                    val flags = if (player.isVideoPlaying()) MediaWrapper.MEDIA_VIDEO else 0
                    playlistManager.playIndex(playlistManager.currentIndex, flags, forceResume = true, forceRestart = true)
                    return
                }
                // E-VLC: a video that cannot be decoded by the hardware is tried once more with software decoding
                if (retryWithSoftwareDecoding()) return
                // E-VLC: a live stream that the provider refused (403, 404, 5xx) or that dropped is asked for again, a few times
                if (reconnectLiveStream("the player reported an error")) return
                failCurrentMedia()
            }
            MediaPlayer.Event.TimeChanged -> {
                noteProgress()
                moveToResumeTarget()
                playlistManager.abRepeat.value?.let {
                    val fastSeek = settings.getBoolean(KEY_ALWAYS_FAST_SEEK, false)
                    if (it.stop != -1L && player.getCurrentTime() > it.stop) service.setTime(it.start, false)
                    if ((fastSeek && player.getCurrentTime() < it.start - 30000L) || (!fastSeek && player.getCurrentTime() < it.start))
                        service.setTime(it.start, false)
                }
                if (player.getCurrentTime() % 10 == 0L) playlistManager.savePosition()
                val now = System.currentTimeMillis()
                if (now - lastTimeMetaSaved > 5000L) {
                    lastTimeMetaSaved = now
                    playlistManager.saveMediaMeta()
                }
            }
            MediaPlayer.Event.SeekableChanged -> {
                seekableReported = event.seekable
                if (event.seekable) {
                    playlistManager.getCurrentMedia()?.let { media ->
                        playlistManager.restoreSpeed(media)
                    }
                    if (player.resumeWhole) moveToResumeTarget() else checkResumePosition()
                }
            }
            MediaPlayer.Event.ESSelected -> {
                if (event.esChangedType == IMedia.Track.Type.Video) checkAv1Hardware()
                playlistManager.getCurrentMedia()?.let { media ->
                    if (player.isPlaying()) {
                        if (media.type == MediaWrapper.TYPE_STREAM && (media.title != player.currentTag(IMedia.Meta.Title, true) || media.artistName != player.currentTag(IMedia.Meta.Artist, true))) {
                            refreshTrackMeta(media)
                        }
                    }
                }
            }
        }
        service.onMediaPlayerEvent(event)
    }

    /**
     * The player can seek now. A remote file that was opened with a start time (the position where it was left, from the
     * history) may have dropped it, because its index was not read when the start time was asked for: the playback then
     * starts at 0:00. After a short wait, which lets the start time take effect when it can, a playback that is still
     * at the start is put where it was left.
     */
    private fun checkResumePosition() {
        val target = player.resumeTarget
        if (target <= 0L || player.resumeWhole) return
        player.resumeTarget = -1L
        val index = playlistManager.currentIndex
        val move = player.moveCount
        playlistManager.launch {
            delay(RESUME_CHECK_MS)
            // The playback was stopped, another media was opened, or the position was set (a restart, a seek) during the wait
            if (playlistManager.currentIndex != index || !player.seekable || player.moveCount != move) return@launch
            if (player.getCurrentTime() < RESUME_NEAR_START_MS) {
                Log.i(TAG, "The playback is at the start although it was left at $target ms: going there")
                player.setTime(target, false)
            }
        }
    }

    /**
     * Called when a track is opened whole ([PlayerController.resumeWhole]). The events move it to its position when they tell that it
     * can seek and what its length is ([moveToResumeTarget]); when no length comes (a track that has none that libvlc can tell) it is
     * moved with what is known after [RESUME_LENGTH_WAIT_MS], and a track that cannot seek plays from where it is after [RESUME_GIVE_UP_MS].
     */
    fun watchResumeTarget() {
        val index = playlistManager.currentIndex
        val move = player.moveCount
        playlistManager.launch {
            delay(RESUME_LENGTH_WAIT_MS)
            if (isWaitingToResume(index, move)) moveToResumeTarget(lengthKnown = false)
            delay(RESUME_GIVE_UP_MS - RESUME_LENGTH_WAIT_MS)
            if (isWaitingToResume(index, move)) {
                Log.w(TAG, "The track did not become able to seek: it plays from where it is, not from the saved position")
                player.resumeWhole = false
                player.resumeTarget = -1L
            }
        }
    }

    private fun isWaitingToResume(index: Int, move: Int) =
            player.resumeWhole && player.resumeTarget > 0L && playlistManager.currentIndex == index && player.moveCount == move

    /**
     * A track that was opened whole ([PlayerController.resumeWhole]) is moved to the position where it was left, as soon as it can
     * seek and its length is known: the whole track is loaded then, its beginning, its index and its length, and only then is the
     * position set. The events that tell it call this.
     *
     * @param lengthKnown false when the wait for the length is over: the track is moved with what is known
     */
    private fun moveToResumeTarget(lengthKnown: Boolean = true) {
        val target = player.resumeTarget
        if (!player.resumeWhole || target <= 0L || !seekableReported) return
        val length = knownLength
        if (lengthKnown && length <= 0L) return
        player.resumeWhole = false
        player.resumeTarget = -1L
        // A position at the very end is not a place to go on from: the last moments of the track are what is left of it
        val goTo = if (length > 0L) target.coerceIn(0L, maxOf(0L, length - RESUME_END_MARGIN_MS)) else target
        val index = playlistManager.currentIndex
        Log.i(TAG, "The whole track is loaded (length $length ms): going to the saved position $goTo ms")
        player.setTime(goTo, false)
        val moveAfter = player.moveCount
        playlistManager.launch { verifyResume(index, goTo, moveAfter) }
    }

    /** The seek to the saved position is looked at again after a moment: when the player is not where it was sent, it is sent again, a few times */
    private suspend fun verifyResume(index: Int, goTo: Long, moveAfter: Int) {
        var expectedMove = moveAfter
        var sentAt = SystemClock.elapsedRealtime()
        repeat(RESUME_RETRIES) {
            delay(RESUME_CHECK_MS)
            // The playback was stopped, another media was opened, or the position was set by someone else during the wait
            if (playlistManager.currentIndex != index || !player.seekable || player.moveCount != expectedMove) return
            val live = player.getLiveTime()
            if (live < 0L) return
            val elapsed = if (player.isPlaying()) SystemClock.elapsedRealtime() - sentAt else 0L
            if (live >= goTo - RESUME_TOLERANCE_MS && live <= goTo + elapsed + RESUME_TOLERANCE_MS) return
            Log.w(TAG, "The track is at $live ms, not at the saved $goTo ms: going there again")
            player.setTime(goTo, false)
            expectedMove = player.moveCount
            sentAt = SystemClock.elapsedRealtime()
        }
    }

    /**
     * The tags of a stream change one after the other (the title, the artist and what is playing, for one song, a radio
     * does it every few seconds): reading all of them, and building the notification, the widgets and the media session
     * again, for each of them is work that the next change makes useless. The first change opens a short window, the
     * ones that come in it are merged, and the tags are read once when it is over. A stream that never stops sending
     * changes is still shown: the window does not move.
     *
     * @param id the kind of tag that changed
     */
    private fun scheduleMetaUpdate(id: Int) {
        if (metaRank(id) >= metaRank(pendingMetaId)) pendingMetaId = id
        if (metaJob?.isActive == true) return
        metaJob = playlistManager.launch {
            delay(META_WINDOW_MS)
            metaJob = null
            val kind = pendingMetaId
            pendingMetaId = IMedia.Meta.Publisher
            // Nothing is shown for a playback that was stopped during the window
            val current = playlistManager.getCurrentMedia() ?: return@launch
            if (!playlistManager.parsed) return@launch
            if (player.updateCurrentMeta(kind, current)) service.onMediaListChanged()
            service.notifyTrackChanged()
            service.showNotification()
        }
    }

    /** The publisher is not shown, what is playing is shown when there is something to show, the other tags always: the last of them wins */
    private fun metaRank(id: Int) = when (id) {
        IMedia.Meta.Publisher -> 0
        IMedia.Meta.NowPlaying -> 1
        else -> 2
    }

    fun refreshTrackMeta(mw: MediaWrapper) {
        // read through the guard of the player, see PlayerController.updateCurrentMeta
        player.updateCurrentMeta(-1, mw)
        service.onMediaListChanged()
        service.showNotification()
    }

    /**
     * Hardware decoding is the default, software decoding only comes after it failed (or when the user chose it).
     * The media gets the "no hardware acceleration" flag and is started again at the same place, once.
     *
     * @return true if the media was started again
     */
    private suspend fun retryWithSoftwareDecoding(): Boolean {
        val media = try {
            playlistManager.getCurrentMedia()
        } catch (e: NullPointerException) {
            null
        } ?: return false
        // only a video that was started as a video: a background audio playback of it has no picture to decode
        if (media.type != MediaWrapper.TYPE_VIDEO || !media.hasFlag(MediaWrapper.MEDIA_VIDEO) || media.hasFlag(MediaWrapper.MEDIA_NO_HWACCEL)) return false
        if (settings.getString(KEY_HARDWARE_ACCELERATION, "-1") == "0") return false
        media.addFlags(MediaWrapper.MEDIA_NO_HWACCEL)
        Log.w(PlaybackProfileResolver.TAG, "Playback failed with hardware decoding: trying again with software decoding")
        service.showToast(service.getString(R.string.hardware_decoding_failed_software), Toast.LENGTH_SHORT, true)
        playlistManager.playIndex(playlistManager.currentIndex, MediaWrapper.MEDIA_VIDEO, forceResume = true, forceRestart = true)
        return true
    }

    /**
     * An AV1 picture that no hardware decoder of the device takes (see [PlaybackProfileResolver.av1SoftwareReason]) is opened again with
     * software decoding (dav1d), once: the hardware decoder that libvlc may pick for it drops frames. Nothing happens for another
     * codec, when the hardware acceleration was chosen in the settings, or when the media already is in software.
     */
    private suspend fun checkAv1Hardware() {
        val media = try {
            playlistManager.getCurrentMedia()
        } catch (e: NullPointerException) {
            null
        } ?: return
        if (media.type != MediaWrapper.TYPE_VIDEO || !media.hasFlag(MediaWrapper.MEDIA_VIDEO) || media.hasFlag(MediaWrapper.MEDIA_NO_HWACCEL)) return
        val track = player.currentVideoTrack() ?: return
        if (!"av01".equals(track.codec, ignoreCase = true) && !"av01".equals(track.originalCodec, ignoreCase = true)) return
        val frameRate = if (track.frameRateDen > 0) track.frameRateNum.toFloat() / track.frameRateDen.toFloat() else 0f
        val why = PlaybackProfileResolver.av1SoftwareReason(service.context, settings, track.width, track.height, frameRate) ?: return
        media.addFlags(MediaWrapper.MEDIA_NO_HWACCEL)
        Log.w(PlaybackProfileResolver.TAG, "AV1 playback with software decoding because $why")
        service.showToast(service.getString(R.string.av1_software_decoding), Toast.LENGTH_SHORT, true)
        playlistManager.playIndex(playlistManager.currentIndex, MediaWrapper.MEDIA_VIDEO, forceResume = true, forceRestart = true)
    }

    /** The media cannot be played: the user is told, and the playback goes on to the next media, or stops */
    private fun failCurrentMedia() {
        val location: String? = try {
            playlistManager.getCurrentMedia()?.location
        } catch (e: NullPointerException) {
            null
        }
        // The address of a stream can hold the account of the user (providers of IPTV put it in the path): only its host is shown and written
        val shown = location?.let { readable(it) }
        Log.w(TAG, "Invalid location $shown")

        service.showToast(
            if (location != null && location.toUri().scheme == "missing") service.getString(R.string.missing_location)
            else service.getString(R.string.invalid_location, shown ?: ""),
            Toast.LENGTH_SHORT,
            true
        )
        // the whole address goes back to the field of the network stream screen, where the user can correct it
        if (location != null) PlaybackService.lastError.postValue(location)
        if (playlistManager.currentIndex != playlistManager.nextIndex) playlistManager.next() else playlistManager.stop()
    }

    /** [location] as it is shown and written to the log: a web address keeps its host only */
    private fun readable(location: String): String {
        val uri = location.toUri()
        if (!VLCOptions.isNetworkStream(uri)) return location
        val host = StreamSafety.hostOf(location) ?: return uri.scheme.orEmpty() + "://"
        return uri.scheme.orEmpty() + "://" + host + "/..."
    }

    private fun now() = SystemClock.uptimeMillis()

    /** The media that plays, null when there is none (the queue was cleared) */
    private fun currentMedia(): MediaWrapper? = try {
        playlistManager.getCurrentMedia()
    } catch (e: NullPointerException) {
        null
    }

    /**
     * A live stream is a network stream that has no length: an IPTV channel, a radio. It has no end, so a stream that
     * stops is a stream that broke, and what it plays can not be asked for again at the same place.
     */
    private fun isLiveStream(media: MediaWrapper?): Boolean =
            media != null && media.type == MediaWrapper.TYPE_STREAM && VLCOptions.isNetworkStream(media.uri) && knownLength <= 0L

    /** The playback of a live stream moved forward: it works, the tries that were used up are given back after a while */
    private fun noteProgress() {
        if (knownLength > 0L) return
        val key = liveKey ?: currentMedia()?.uri?.toString()?.also { liveKey = it } ?: return
        reconnectPolicy.onProgress(key, now())
    }

    /** The recording of a live stream that broke is not what broke it when something was written: it goes on with the stream */
    private fun recordingSurvivesBreak(): Boolean {
        val media = currentMedia() ?: return false
        return isLiveStream(media) && RecordingManager.isRecordingFor(media) && RecordingManager.isWorking()
    }

    /**
     * A live stream plays or fills its buffer: its network and its silence are watched, so that a connection that
     * died without any error is noticed too.
     */
    private fun watchLiveStream() {
        if (!isLiveStream(currentMedia())) return
        val watcher = networkWatcher ?: NetworkHandoffWatcher(service.context) { onNetworkHandoff() }.also { networkWatcher = it }
        watcher.start()
        if (watchdog?.isActive != true) watchdog = playlistManager.launch { watchForSilence() }
    }

    private fun stopWatching() {
        watchdog?.cancel()
        watchdog = null
        networkWatcher?.stop()
    }

    /**
     * Looks every few seconds whether the player still tells something (the time, the buffer, anything). A live stream
     * that sends nothing for [SILENT_AFTER_MS] is dead: the connection dropped without an error, or the provider stopped
     * sending. It is asked for again.
     */
    private suspend fun watchForSilence() {
        while (true) {
            delay(WATCH_INTERVAL_MS)
            if (!isLiveStream(currentMedia())) {
                stopWatching()
                return
            }
            if (now() - lastEventAt < SILENT_AFTER_MS) continue
            // Nothing for a long time. Look once more a moment later: the events of the player may be waiting to be handled
            delay(RECHECK_MS)
            if (now() - lastEventAt < SILENT_AFTER_MS) continue
            watchdog = null
            Log.w(TAG, "The live stream sent nothing for ${SILENT_AFTER_MS / 1000} s")
            if (!reconnectLiveStream("the stream went silent")) failCurrentMedia()
            return
        }
    }

    /** The device uses another network now: a connection that was open on the old one is dead, whatever the stream says */
    private fun onNetworkHandoff() {
        playlistManager.launch { reconnectLiveStream("the network changed", countsAsTry = false) }
    }

    /**
     * Asks for the live stream again after a wait that gets longer at each try (see [ReconnectPolicy]), and when there
     * is a network again. The playback is restarted like the playback of a media that the user starts, except that the
     * play count and the saved information of the media are not handled twice.
     *
     * @param countsAsTry false for a change of network: the stream did not fail, its connection is dead, so the tries
     * are not used up and the wait is short
     * @param channelOnly only a channel of the guide is asked for again (see [LiveChannels])
     * @return true when the stream is asked for again, or already is. False when it is not a live stream or it has been
     * tried enough: the caller goes on as it did before.
     */
    private fun reconnectLiveStream(reason: String, countsAsTry: Boolean = true, channelOnly: Boolean = false): Boolean {
        val media = currentMedia() ?: return false
        if (!isLiveStream(media)) return false
        if (channelOnly && !LiveChannels.contains(media.uri)) return false
        val address = media.uri.toString()
        val index = playlistManager.currentIndex
        val pending = reconnectJob
        if (pending != null && pending.isActive) {
            // It already waits to ask for the same stream again
            if (reconnectAddress == address && countsAsTry) return true
            // Another stream, or a network that came back: the wait starts again
            pending.cancel()
        }
        val wait: Long = if (countsAsTry) {
            reconnectPolicy.nextWait(address) ?: return false
        } else {
            HANDOFF_WAIT_MS
        }
        if (countsAsTry && reconnectPolicy.isFirstTry()) {
            service.showToast(service.getString(R.string.stream_reconnecting), Toast.LENGTH_SHORT)
        }
        // The address is not written: it can hold the account of the user
        Log.w(TAG, "Live stream: $reason, asking for it again in $wait ms")
        reconnectAddress = address
        val flags = if (player.isVideoPlaying()) MediaWrapper.MEDIA_VIDEO else 0
        reconnectJob = playlistManager.launch {
            try {
                delay(wait)
                if (!waitForNetwork()) {
                    // there was no network for too long
                    if (stillCurrent(index, address)) failCurrentMedia()
                    return@launch
                }
                // The user may have stopped, or started another media, during the wait
                if (!stillCurrent(index, address)) return@launch
                // From here a new break is a new reconnection
                reconnectJob = null
                playlistManager.playIndex(index, flags, forceResume = true, forceRestart = true, reopen = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Could not ask for the stream again", e)
                if (stillCurrent(index, address)) failCurrentMedia()
            }
        }
        return true
    }

    private fun stillCurrent(index: Int, address: String) =
            playlistManager.currentIndex == index && currentMedia()?.uri?.toString() == address

    /** A new try of the media that plays waits for its turn: what the player says about the break that started it is not news */
    private fun isReconnectPending(): Boolean {
        val pending = reconnectJob ?: return false
        return pending.isActive && reconnectAddress == currentMedia()?.uri?.toString()
    }

    /** @return false when there is still no network after [OFFLINE_LIMIT_MS] */
    private suspend fun waitForNetwork(): Boolean {
        var waited = 0L
        while (!isOnline(service.context)) {
            if (waited >= OFFLINE_LIMIT_MS) return false
            delay(OFFLINE_POLL_MS)
            waited += OFFLINE_POLL_MS
        }
        return true
    }

    /**
     * The playback is stopped (by the user, or because the service goes away): nothing is asked for again, nothing is
     * watched, the tries start from the beginning with the next stream.
     */
    fun onPlaybackStopped() {
        metaJob?.cancel()
        metaJob = null
        pendingMetaId = IMedia.Meta.Publisher
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAddress = null
        stopWatching()
        reconnectPolicy.reset()
        knownLength = 0L
        liveKey = null
    }

    private companion object {
        const val TAG = "VLC/PlayerEventHandler"

        /** The changes of tags that come within this time are shown together */
        const val META_WINDOW_MS = 250L

        /** How long a remote file that can seek is given to go to its start time by itself, and how near the start a playback has to be to be put there */
        const val RESUME_CHECK_MS = 1_500L
        const val RESUME_NEAR_START_MS = 3_000L

        /**
         * A track that was opened whole waits this long for its length before it is moved with what is known, and this long for being
         * able to seek before it plays from where it is. The position it is moved to is at least [RESUME_END_MARGIN_MS] from its end,
         * the player has to be within [RESUME_TOLERANCE_MS] of it a moment later, and is sent again [RESUME_RETRIES] times at most.
         */
        const val RESUME_LENGTH_WAIT_MS = 4_000L
        const val RESUME_GIVE_UP_MS = 12_000L
        const val RESUME_END_MARGIN_MS = 500L
        const val RESUME_TOLERANCE_MS = 2_000L
        const val RESUME_RETRIES = 3

        /** How often the silence of a live stream is looked at */
        const val WATCH_INTERVAL_MS = 5_000L

        /** A live stream that told nothing for this long is dead (the buffer of 60 s is empty by then, the player still tells its time while it plays) */
        const val SILENT_AFTER_MS = 30_000L

        /** The second look at a silent stream */
        const val RECHECK_MS = 2_000L

        /** The wait before a stream is asked for again after a change of network */
        const val HANDOFF_WAIT_MS = 500L

        /** How often there is looked for a network, and how long before it is given up */
        const val OFFLINE_POLL_MS = 2_000L
        const val OFFLINE_LIMIT_MS = 120_000L
    }
}
