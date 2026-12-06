package org.videolan.vlc.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.videolan.vlc.mediadb.models.TrackVideoLink

/**
 * Blocking queries, like the other DAOs of this database: call them off the main thread.
 */
@Dao
interface TrackVideoLinkDao {
    /** Creates the link or replaces the one the audio track already has. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(link: TrackVideoLink)

    /** The video linked to this audio track, if any. */
    @Query("SELECT * FROM track_video_link WHERE audio_uri = :audioUri")
    fun getByAudio(audioUri: String): TrackVideoLink?

    /** An audio track linked to this video, if any. Several tracks may share a video: the first one is returned. */
    @Query("SELECT * FROM track_video_link WHERE video_uri = :videoUri LIMIT 1")
    fun getByVideo(videoUri: String): TrackVideoLink?

    @Query("SELECT * FROM track_video_link")
    fun getAll(): List<TrackVideoLink>

    @Query("DELETE FROM track_video_link WHERE audio_uri = :audioUri")
    fun delete(audioUri: String)
}
