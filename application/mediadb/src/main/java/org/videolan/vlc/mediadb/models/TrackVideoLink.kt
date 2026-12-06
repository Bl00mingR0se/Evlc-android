package org.videolan.vlc.mediadb.models

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Pairs an audio track with a local music video of the same song, so the player can switch
 * between the two without losing the queue or the position.
 *
 * @property audioUri the MRL of the audio track the link was made from
 * @property videoUri the MRL of the video that replaces the track when the user switches to video
 * @property offsetMs how far into the video the same moment of the song is, in milliseconds
 * (positive: the video has a longer intro than the audio, negative: the video starts later in the song)
 */
@Entity(tableName = "track_video_link")
data class TrackVideoLink(
        @PrimaryKey
        @ColumnInfo(name = "audio_uri")
        val audioUri: String,
        @ColumnInfo(name = "video_uri")
        val videoUri: String,
        @ColumnInfo(name = "offset_ms")
        val offsetMs: Long = 0L
)
