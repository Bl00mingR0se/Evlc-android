package org.videolan.vlc.mediadb.models

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A TV guide the user added under Streams: a playlist of channels (`#EXTM3U`) and, optionally,
 * the programme listing that goes with it (XMLTV).
 *
 * @property name the title of the guide card
 * @property logoUri the logo shown on the guide card (a document URI the user picked), if any
 * @property m3uUrl where the channel playlist is downloaded from
 * @property xmltvUrl where the XMLTV programme listing is downloaded from, if any
 * @property lastSynced when both files were last downloaded, in milliseconds since the epoch (0: never)
 */
@Entity(tableName = "custom_guide")
data class CustomGuide(
        @PrimaryKey(autoGenerate = true)
        @ColumnInfo(name = "id")
        val id: Long = 0L,
        @ColumnInfo(name = "name")
        val name: String,
        @ColumnInfo(name = "logo_uri")
        val logoUri: String? = null,
        @ColumnInfo(name = "m3u_url")
        val m3uUrl: String,
        @ColumnInfo(name = "xmltv_url")
        val xmltvUrl: String? = null,
        @ColumnInfo(name = "last_synced")
        val lastSynced: Long = 0L
)
