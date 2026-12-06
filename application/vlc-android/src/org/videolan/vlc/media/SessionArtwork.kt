package org.videolan.vlc.media

import android.graphics.Bitmap
import android.util.Log
import kotlin.math.roundToInt

/**
 * The cover that the system shows for what is playing.
 *
 * The media notification, the media controls of the lock screen and of the quick settings are drawn by the system,
 * which reads the cover from the media session. It cannot always open the content URI of the cover (it is only
 * served to the callers that the application authorizes), so the picture itself is given to the session, in
 * `METADATA_KEY_ALBUM_ART` and `METADATA_KEY_DISPLAY_ICON`.
 * A picture that is too big is dropped on the way (the metadata travels in a binder transaction), so it is shrunk
 * to [MAX_SIZE] first.
 */
object SessionArtwork {
    private const val TAG = "VLC/SessionArtwork"

    /** The longest side, in pixels, of the cover given to the media session and the notification */
    const val MAX_SIZE = 512

    /**
     * When no cover could be read for the media that is playing, it is looked for again after each of these delays
     * (milliseconds): the file may not be written yet, the network may not be ready, the library may not know the
     * media yet. After the last one the media simply has no cover.
     */
    val RETRY_DELAYS = longArrayOf(3_000L, 10_000L)

    /**
     * The cover that was published for a media.
     *
     * @property mediaKey identifies the media that is playing (its address)
     * @property artKey the address of the cover that the media had when it was read
     * @property bitmap the cover, already shrunk, null when none could be read
     */
    class Published(val mediaKey: String, val artKey: String?, val bitmap: Bitmap?)

    /**
     * True when the cover of the media that is playing arrives late: it was missing at the last publication, or it
     * changed since, and it is available now. The notification built for that media has to be built again then.
     * A media that has just started is not a late change: its notification is built after its metadata anyway.
     */
    fun isLateChange(previous: Published?, mediaKey: String, artKey: String?, found: Boolean): Boolean {
        if (previous == null || previous.mediaKey != mediaKey || !found) return false
        return previous.bitmap == null || previous.artKey != artKey
    }

    /**
     * Shrinks [source] so that none of its sides is longer than [maxSize] pixels, the proportions are kept.
     * The result is never [source] itself: the original belongs to the cache of the images of the application, the
     * session must not share it.
     *
     * @return the cover for the session, null when [source] is null, was recycled or cannot be copied
     */
    fun fit(source: Bitmap?, maxSize: Int = MAX_SIZE): Bitmap? {
        if (source == null || source.isRecycled || source.width <= 0 || source.height <= 0) return null
        return try {
            val longest = maxOf(source.width, source.height)
            if (longest > maxSize) {
                val ratio = maxSize.toFloat() / longest
                Bitmap.createScaledBitmap(
                        source,
                        (source.width * ratio).roundToInt().coerceAtLeast(1),
                        (source.height * ratio).roundToInt().coerceAtLeast(1),
                        true
                )
            } else {
                // In case of a format that cannot be copied the cover is not used
                source.config?.let { source.copy(it, false) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "The cover could not be shrunk", e)
            null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Not enough memory to shrink the cover", e)
            null
        }
    }
}
