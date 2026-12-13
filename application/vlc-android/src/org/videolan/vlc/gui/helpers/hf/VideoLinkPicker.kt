package org.videolan.vlc.gui.helpers.hf

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.tools.AppScope
import org.videolan.vlc.PlaybackService
import org.videolan.vlc.R
import org.videolan.vlc.media.MusicVideoMatcher
import org.videolan.vlc.media.OnlineVideo
import org.videolan.vlc.media.TrackVideoLinks
import org.videolan.vlc.media.YouTubeLookup

/**
 * Lets the user pick the music video that goes with an audio track ("Link to video").
 *
 * The system document picker is started from this headless fragment, so any screen can offer the
 * action through [linkToVideo] without registering a result launcher of its own.
 */
class VideoLinkPicker : BaseHeadlessFragment() {

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { video -> onPicked(video) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            try {
                picker.launch(arrayOf("video/*"))
            } catch (e: ActivityNotFoundException) {
                context?.let { Toast.makeText(it, R.string.link_video_no_picker, Toast.LENGTH_LONG).show() }
                exit()
            }
        }
    }

    private fun onPicked(video: Uri?) {
        val appContext = context?.applicationContext
        val audio = arguments?.getString(ARG_AUDIO_URI)?.let { Uri.parse(it) }
        if (video == null || audio == null || appContext == null) {
            exit()
            return
        }
        try {
            appContext.contentResolver.takePersistableUriPermission(video, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            // Not every provider offers lasting access: the link then works until that access ends.
            Log.w(TAG, "Could not keep access to $video", e)
        }
        AppScope.launch(Dispatchers.Main) {
            TrackVideoLinks.link(appContext, audio, video)
            PlaybackService.instance?.updateLinkedMedia()
            val name = withContext(Dispatchers.IO) { displayName(appContext, video) }
            Toast.makeText(appContext, appContext.getString(R.string.link_video_saved, name), Toast.LENGTH_SHORT).show()
        }
        exit()
    }

    companion object {
        const val TAG = "VLC/VideoLinkPicker"
        private const val ARG_AUDIO_URI = "audio_uri"

        /**
         * The "Link to video" action for [audio]. When the song has no video yet, the user chooses where it comes from: a video of the
         * library that goes with the song ([MusicVideoMatcher], nothing leaves the phone), a lookup on YouTube (only when the user
         * chooses it, see [YouTubeLookup]), or a file of the phone. When the song already has a video, offers to choose another one or
         * to remove the link. "Switch to video" then goes to the source that was chosen, and only to it.
         */
        fun FragmentActivity.linkToVideo(audio: MediaWrapper) {
            val appContext = applicationContext
            lifecycleScope.launch {
                val existing = TrackVideoLinks.forAudio(appContext, audio.uri)
                if (existing == null) {
                    showSourceDialog(audio, MusicVideoMatcher.candidates(audio))
                } else {
                    val address = existing.videoUri
                    val name = if (OnlineVideo.isLink(address)) {
                        appContext.onlineName(address)
                    } else {
                        withContext(Dispatchers.IO) { displayName(appContext, Uri.parse(address)) }
                    }
                    showManageDialog(audio, name)
                }
            }
        }

        /** The name of a YouTube link: its title when it was saved with the link */
        private fun Context.onlineName(address: String): String =
                getString(R.string.evlc_music_video_youtube_name, OnlineVideo.titleOf(address) ?: OnlineVideo.idOf(address).orEmpty())

        private fun FragmentActivity.chooseSource(audio: MediaWrapper) {
            lifecycleScope.launch { showSourceDialog(audio, MusicVideoMatcher.candidates(audio)) }
        }

        private fun FragmentActivity.startPicker(audio: Uri) {
            if (isFinishing || isDestroyed) return
            val fragment = VideoLinkPicker().apply { arguments = bundleOf(ARG_AUDIO_URI to audio.toString()) }
            supportFragmentManager.beginTransaction().add(fragment, TAG).commitAllowingStateLoss()
        }

        /**
         * Where the video comes from: the videos of the library that go with the song (the best first), a lookup on YouTube, or a file.
         * Choosing one makes the link; nothing goes online unless "Look up online" is chosen.
         */
        private fun FragmentActivity.showSourceDialog(audio: MediaWrapper, matches: List<MusicVideoMatcher.Candidate>) {
            if (isFinishing || isDestroyed) return
            val labels = ArrayList<String>()
            for (match in matches) labels.add(getString(R.string.evlc_music_video_local_entry, match.name))
            labels.add(getString(R.string.evlc_music_video_online))
            labels.add(getString(R.string.evlc_music_video_choose_file))
            AlertDialog.Builder(this)
                    .setTitle(R.string.link_to_video)
                    .setItems(labels.toTypedArray()) { _, which ->
                        when {
                            which < matches.size -> saveLink(audio.uri, matches[which])
                            which == matches.size -> lookUpOnline(audio)
                            else -> startPicker(audio.uri)
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
        }

        /** Links the song to a video that the library found for it */
        private fun FragmentActivity.saveLink(audio: Uri, video: MusicVideoMatcher.Candidate) {
            val appContext = applicationContext
            AppScope.launch(Dispatchers.Main) {
                TrackVideoLinks.link(appContext, audio, video.uri)
                PlaybackService.instance?.updateLinkedMedia()
                Toast.makeText(appContext, appContext.getString(R.string.link_video_saved, video.name), Toast.LENGTH_SHORT).show()
            }
        }

        /** Asks YouTube for the official video of the song, which is the only thing that goes online, and shows what it found */
        private fun FragmentActivity.lookUpOnline(audio: MediaWrapper) {
            if (isFinishing || isDestroyed) return
            var lookup: Job? = null
            val progress = AlertDialog.Builder(this)
                    .setMessage(R.string.evlc_music_video_looking)
                    .setNegativeButton(android.R.string.cancel) { _, _ -> lookup?.cancel() }
                    .setOnCancelListener { lookup?.cancel() }
                    .show()
            lookup = lifecycleScope.launch {
                val answer = try {
                    YouTubeLookup.find(YouTubeLookup.songOf(audio))
                } finally {
                    if (!isDestroyed) progress.dismiss()
                }
                if (isFinishing || isDestroyed) return@launch
                when (answer) {
                    is YouTubeLookup.Answer.Found -> showOnlineResults(audio, answer.videos)
                    is YouTubeLookup.Answer.NothingFound -> showOnlineProblem(audio, getString(R.string.evlc_music_video_online_none))
                    is YouTubeLookup.Answer.Failed -> showOnlineProblem(audio, failureText(answer))
                }
            }
        }

        /** The videos that YouTube has for the song, the likeliest first: the user chooses one, or goes on to a file */
        private fun FragmentActivity.showOnlineResults(audio: MediaWrapper, videos: List<YouTubeLookup.Video>) {
            if (isFinishing || isDestroyed) return
            val labels = Array(videos.size) { onlineLabel(videos[it]) }
            AlertDialog.Builder(this)
                    .setTitle(R.string.evlc_music_video_online_results)
                    .setItems(labels) { _, which -> saveOnlineLink(audio.uri, videos[which]) }
                    .setNeutralButton(R.string.evlc_music_video_choose_file) { _, _ -> startPicker(audio.uri) }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
        }

        /** The title, then the channel and the length on a second line */
        private fun onlineLabel(video: YouTubeLookup.Video): String {
            val details = listOfNotNull(video.channel.ifEmpty { null }, video.length).joinToString("  -  ")
            return if (details.isEmpty()) video.title else video.title + "\n" + details
        }

        /** The lookup found nothing or did not work: the user may link a file instead */
        private fun FragmentActivity.showOnlineProblem(audio: MediaWrapper, message: String) {
            if (isFinishing || isDestroyed) return
            AlertDialog.Builder(this)
                    .setTitle(R.string.link_to_video)
                    .setMessage(message)
                    .setPositiveButton(R.string.evlc_music_video_choose_file) { _, _ -> startPicker(audio.uri) }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
        }

        private fun FragmentActivity.failureText(failed: YouTubeLookup.Answer.Failed): String {
            val reason = when (failed.problem) {
                YouTubeLookup.Problem.NETWORK -> getString(R.string.evlc_music_video_reason_network)
                YouTubeLookup.Problem.HTTP -> getString(R.string.evlc_music_video_reason_http, failed.code)
                YouTubeLookup.Problem.UNREADABLE -> getString(R.string.evlc_music_video_reason_unreadable)
            }
            return getString(R.string.evlc_music_video_online_failed, reason)
        }

        /** Links the song to a YouTube video: "Switch to video" then opens it in the app (it needs the internet) */
        private fun FragmentActivity.saveOnlineLink(audio: Uri, video: YouTubeLookup.Video) {
            val appContext = applicationContext
            AppScope.launch(Dispatchers.Main) {
                TrackVideoLinks.link(appContext, audio, Uri.parse(OnlineVideo.linkFor(video.id, video.title)))
                PlaybackService.instance?.updateLinkedMedia()
                Toast.makeText(appContext, appContext.getString(R.string.link_video_saved, video.title), Toast.LENGTH_SHORT).show()
            }
        }

        private fun FragmentActivity.showManageDialog(audio: MediaWrapper, videoName: String) {
            if (isFinishing || isDestroyed) return
            val audioUri = audio.uri
            AlertDialog.Builder(this)
                    .setTitle(R.string.link_to_video)
                    .setMessage(getString(R.string.link_video_current, videoName))
                    .setPositiveButton(R.string.link_video_choose_another) { _, _ -> chooseSource(audio) }
                    .setNegativeButton(R.string.link_video_remove) { _, _ ->
                        val appContext = applicationContext
                        AppScope.launch(Dispatchers.Main) {
                            TrackVideoLinks.unlink(appContext, audioUri)
                            PlaybackService.instance?.updateLinkedMedia()
                            Toast.makeText(appContext, R.string.link_video_removed, Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNeutralButton(android.R.string.cancel, null)
                    .show()
        }

        /** The file name a document provider shows for [uri], falling back to the last part of the URI. */
        private fun displayName(context: Context, uri: Uri): String {
            val name = try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            } catch (e: Exception) {
                null
            }
            return name ?: uri.lastPathSegment ?: uri.toString()
        }
    }
}
