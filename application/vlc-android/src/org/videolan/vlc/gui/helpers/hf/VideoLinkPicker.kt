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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.tools.AppScope
import org.videolan.vlc.PlaybackService
import org.videolan.vlc.R
import org.videolan.vlc.media.TrackVideoLinks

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
         * The "Link to video" action for [audio]: opens the video picker or, when the track already has a
         * linked video, offers to choose another one or to remove the link.
         */
        fun FragmentActivity.linkToVideo(audio: MediaWrapper) {
            val appContext = applicationContext
            val audioUri = audio.uri
            lifecycleScope.launch {
                val existing = TrackVideoLinks.forAudio(appContext, audioUri)
                if (existing == null) {
                    startPicker(audioUri)
                } else {
                    val name = withContext(Dispatchers.IO) { displayName(appContext, Uri.parse(existing.videoUri)) }
                    showManageDialog(audioUri, name)
                }
            }
        }

        private fun FragmentActivity.startPicker(audio: Uri) {
            if (isFinishing || isDestroyed) return
            val fragment = VideoLinkPicker().apply { arguments = bundleOf(ARG_AUDIO_URI to audio.toString()) }
            supportFragmentManager.beginTransaction().add(fragment, TAG).commitAllowingStateLoss()
        }

        private fun FragmentActivity.showManageDialog(audio: Uri, videoName: String) {
            if (isFinishing || isDestroyed) return
            AlertDialog.Builder(this)
                    .setTitle(R.string.link_to_video)
                    .setMessage(getString(R.string.link_video_current, videoName))
                    .setPositiveButton(R.string.link_video_choose_another) { _, _ -> startPicker(audio) }
                    .setNegativeButton(R.string.link_video_remove) { _, _ ->
                        val appContext = applicationContext
                        AppScope.launch(Dispatchers.Main) {
                            TrackVideoLinks.unlink(appContext, audio)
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
