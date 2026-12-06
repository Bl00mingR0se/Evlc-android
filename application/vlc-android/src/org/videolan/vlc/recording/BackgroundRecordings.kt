package org.videolan.vlc.recording

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import java.io.File

/**
 * The recordings that run in the background, started from the guide: [RecordingService] does the work and
 * publishes the list, the screens show it.
 */
object BackgroundRecordings {

    /**
     * A recording in progress.
     * @property uri the address of the stream
     * @property channel the name of the channel, for the screens that show it
     * @property title the show, empty when the channel is recorded until it is stopped
     * @property endsAt when it stops by itself (milliseconds since the epoch), 0 when it runs until it is stopped.
     * It moves to a later time when another show of the channel is asked for while this one is recorded.
     */
    class Recording(
            val id: String,
            val uri: String,
            val channel: String,
            val title: String,
            val file: File,
            val startedAt: Long,
            endsAt: Long
    ) {
        @Volatile
        var endsAt: Long = endsAt
            internal set
    }

    private val data = MutableLiveData<List<Recording>>(emptyList())

    @Volatile
    private var current: List<Recording> = emptyList()

    /** The recordings in progress */
    val running: LiveData<List<Recording>> get() = data

    /** Called by the service when the recordings in progress change */
    internal fun publish(recordings: List<Recording>) {
        current = recordings
        data.postValue(recordings)
    }

    /** The recording in progress of the stream at [uri], null when it is not being recorded */
    fun forUri(uri: String): Recording? = current.firstOrNull { it.uri == uri }

    /** True when [file] is being written by a recording in progress */
    fun isWriting(file: File) = current.any { it.file == file }
}
