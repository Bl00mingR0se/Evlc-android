package org.videolan.vlc.database

import androidx.lifecycle.LiveData
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import org.videolan.vlc.mediadb.models.CustomGuide

/**
 * Blocking queries, like the other DAOs of this database: call them off the main thread.
 * [observeAll] is the exception: its [LiveData] does the work in the background.
 */
@Dao
interface CustomGuideDao {
    /** @return the id of the new guide */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(guide: CustomGuide): Long

    @Update
    fun update(guide: CustomGuide)

    @Query("SELECT * FROM custom_guide WHERE id = :id")
    fun get(id: Long): CustomGuide?

    /** The guides by name; emits again whenever a guide is added, changed or removed. */
    @Query("SELECT * FROM custom_guide ORDER BY name COLLATE NOCASE")
    fun observeAll(): LiveData<List<CustomGuide>>

    @Query("DELETE FROM custom_guide WHERE id = :id")
    fun delete(id: Long)
}
