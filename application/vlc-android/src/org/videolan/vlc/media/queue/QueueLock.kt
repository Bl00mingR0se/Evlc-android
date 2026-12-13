/*
 * ************************************************************************
 *  QueueLock.kt
 * *************************************************************************
 * E-VLC: the lock of the play queue.
 *
 * With the lock on, a new request to play music (a tap in the library or in a folder of the file browser, another app that
 * opens a music file) does not replace the queue that is playing: what was asked for is put at the end of the queue and a
 * short message says so. The queue is only held while it is a music queue with something in it that is current (after a stop it
 * is free again), videos are never held back (a video opens its own screen, so it is not an accident), and the restoration of
 * the last playlist is not a new request. Going to another track of the queue, adding to it, taking out of it and clearing it
 * still work.
 *
 * The lock is the setting "queue_lock" (Settings > Audio > Controls); the options of the player switch it too.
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

package org.videolan.vlc.media.queue

import android.content.SharedPreferences
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.tools.KEY_QUEUE_LOCK

object QueueLock {

    /** Whether the user locked the queue */
    fun isOn(settings: SharedPreferences) = settings.getBoolean(KEY_QUEUE_LOCK, false)

    /**
     * Whether a request to load a list has to be turned into "add it to the end of the queue".
     *
     * @param locked the lock is on
     * @param newPlayback the request is a new playback, not the restoration of the last playlist
     * @param queueIsActive the queue is a music queue and something of it is current (a media of it is selected)
     * @param requestIsVideo the media that the request wants to play is a video
     */
    fun keeps(locked: Boolean, newPlayback: Boolean, queueIsActive: Boolean, requestIsVideo: Boolean) =
            locked && newPlayback && queueIsActive && !requestIsVideo

    /** A video file that is played as audio only (the flag of the media) is not a video here */
    fun isVideo(media: MediaWrapper?) = media != null && media.type == MediaWrapper.TYPE_VIDEO && !media.hasFlag(MediaWrapper.MEDIA_FORCE_AUDIO)
}
