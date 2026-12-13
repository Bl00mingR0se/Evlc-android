package org.videolan.vlc.media

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.MLServiceLocator
import org.videolan.medialibrary.interfaces.Medialibrary
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.vlc.database.MediaDatabase
import org.videolan.vlc.mediadb.models.TrackVideoLink
import java.io.File

/**
 * What the current media can be switched to: the music video linked to a playing audio track
 * ([toVideo] is true), or the audio track linked to a playing music video ([toVideo] is false).
 * [suggested] is true for a link that the user did not make: [MusicVideoMatcher] found the video next to the song. It is saved
 * (see [TrackVideoLinks.link]) when the user switches to it, so that the way back to the song works.
 */
data class LinkedMedia(val link: TrackVideoLink, val toVideo: Boolean, val suggested: Boolean = false) {

    /** The URI of the media that would be played. */
    val targetUri: Uri
        get() = Uri.parse(if (toVideo) link.videoUri else link.audioUri)

    /**
     * The video is a YouTube video ([OnlineVideo]), chosen with "Look up online": the player of the app never opens it,
     * [org.videolan.vlc.gui.video.OnlineVideoActivity] does, and only with the internet. A link to a file never goes online.
     */
    val isOnlineVideo: Boolean
        get() = toVideo && OnlineVideo.isLink(link.videoUri)

    /**
     * Builds the queue item that takes the place of the current media. It starts [positionMs], the position in the
     * current media, shifted by the offset of the link.
     * The audio track comes from the medialibrary when it is there, so the player keeps its cover and tags.
     * Blocking: call it off the main thread.
     */
    fun createCounterpart(positionMs: Long): MediaWrapper {
        val uri = targetUri
        val media = (if (toVideo) null else Medialibrary.getInstance().getMedia(uri))
                ?: MLServiceLocator.getAbstractMediaWrapper(uri).apply {
                    // The type of a document URI cannot be told from its name
                    type = if (toVideo) MediaWrapper.TYPE_VIDEO else MediaWrapper.TYPE_AUDIO
                }
        val shift = if (toVideo) link.offsetMs else -link.offsetMs
        media.time = (positionMs + shift).coerceAtLeast(0L)
        return media
    }

    /** Whether the target can still be opened (the file was not deleted, the access to the document was not revoked). Blocking. */
    fun canOpen(context: Context): Boolean {
        val uri = targetUri
        return try {
            when (uri.scheme) {
                "content" -> context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
                "file" -> uri.path?.let { File(it).exists() } ?: false
                else -> true
            }
        } catch (e: Exception) {
            false
        }
    }
}

/**
 * Reads and writes the links between an audio track and its music video ([TrackVideoLink]).
 * Tracks and videos are identified by their MRL (`Uri.toString()`), the way the playback queue knows them.
 * Every function does its database work on [Dispatchers.IO].
 */
object TrackVideoLinks {

    private fun dao(context: Context) = MediaDatabase.getInstance(context).trackVideoLinkDao()

    /** The link made from this audio track, or null. */
    suspend fun forAudio(context: Context, audio: Uri): TrackVideoLink? = withContext(Dispatchers.IO) {
        dao(context).getByAudio(audio.toString())
    }

    /** A link pointing at this video (the audio track it can switch back to), or null. */
    suspend fun forVideo(context: Context, video: Uri): TrackVideoLink? = withContext(Dispatchers.IO) {
        dao(context).getByVideo(video.toString())
    }

    /**
     * What [current] can be switched to, or null when it is not part of a link.
     * It does not matter whether the media is known as audio or as video: the queue may have been restored
     * from a saved list, which does not remember the type of a document.
     */
    suspend fun find(context: Context, current: Uri): LinkedMedia? {
        forAudio(context, current)?.let { return LinkedMedia(it, toVideo = true) }
        return forVideo(context, current)?.let { LinkedMedia(it, toVideo = false) }
    }

    /** Links [audio] to [video], replacing the video it was linked to before. */
    suspend fun link(context: Context, audio: Uri, video: Uri, offsetMs: Long = 0L) = withContext(Dispatchers.IO) {
        dao(context).insert(TrackVideoLink(audio.toString(), video.toString(), offsetMs))
    }

    /** Removes the link made from [audio]. */
    suspend fun unlink(context: Context, audio: Uri) = withContext(Dispatchers.IO) {
        dao(context).delete(audio.toString())
    }
}
