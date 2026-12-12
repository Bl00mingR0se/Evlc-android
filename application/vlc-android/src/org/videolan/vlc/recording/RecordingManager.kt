package org.videolan.vlc.recording

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records the stream that is being played to a `.ts` file while it keeps playing on screen.
 *
 * libvlc writes the file itself: the media is opened with a stream output that sends it both to the screen
 * and to the file (`#duplicate{dst=display,dst=std{access=file,mux=ts,dst=...}}`), nothing is re-encoded.
 * The options only apply when a media is opened, so starting or stopping a recording reopens the stream:
 * the caller restarts the playback after [start] and [finish].
 * A finished recording is handed to [RecordingExportWorker], which takes it to the one place that recordings are saved to:
 * the recordings folder, or the drive that is signed in (see [RecordingLocation]).
 */
object RecordingManager {

    /** A file that did not change for this long is not being recorded anymore */
    private const val LEFTOVER_AGE_MS = 2 * 60 * 1000L

    /** A recording that has written nothing after this long is not working (the streams are buffered before they play) */
    const val NOTHING_WRITTEN_AFTER_MS = 25_000L

    /** A recording in progress. [file] is where libvlc writes it, in the storage of the app. */
    class Session(val uri: String, val title: String, val file: File, val startedAt: Long)

    @Volatile
    private var session: Session? = null
    private val activeData = MutableLiveData<Session?>(null)

    /** The recording in progress, null when nothing is being recorded. For the screens that show it. */
    val active: LiveData<Session?> get() = activeData

    val isRecording: Boolean get() = session != null

    fun isRecordingFor(media: MediaWrapper) = session?.uri == media.uri.toString()

    /** True when [recording] is still in progress and nothing was written to its file: the recording does not work. */
    fun isEmpty(recording: Session) = session === recording && recording.file.length() == 0L

    /** True when a recording is in progress and its file holds something: the recording works, whatever the stream does */
    fun isWorking(): Boolean {
        val current = session ?: return false
        return current.file.length() > 0L
    }

    /**
     * The player failed while a recording was in progress, which may be because of the recording: it is ended
     * (what was written, if anything, is still saved).
     * @return true when a recording was in progress, so that the caller plays the stream again without it
     */
    fun abandon(context: Context): Boolean {
        if (session == null) return false
        finish(context)
        return true
    }

    /** Streams can be recorded; a file of the device already is a file. */
    fun canRecord(media: MediaWrapper): Boolean {
        val scheme = media.uri.scheme?.lowercase() ?: return false
        return scheme != "file" && scheme != "content"
    }

    /**
     * Starts recording [media]. It only applies once the playback of [media] is restarted.
     * @return null when [media] can't be recorded, the user did not set up where recordings go (see [RecordingSetup]),
     * or there is no place to write the recording
     */
    fun start(context: Context, media: MediaWrapper): Session? {
        if (!canRecord(media)) return null
        if (!RecordingSetup.isDone(context)) return null
        val dir = recordingsDir(context) ?: return null
        val now = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        val title = media.title?.takeIf { it.isNotBlank() } ?: media.uri.host ?: "stream"
        val created = Session(media.uri.toString(), title, File(dir, "${stamp}_${safeName(title)}.ts"), now)
        session = created
        activeData.postValue(created)
        return created
    }

    /**
     * The libvlc options that make the player write [media] to the recording file while it plays it.
     * `file{append}` keeps what is already recorded if the player opens the same stream again during the recording.
     */
    fun mediaOptions(media: MediaWrapper): List<String> {
        val current = session ?: return emptyList()
        if (current.uri != media.uri.toString()) return emptyList()
        return listOf(":sout=#duplicate{dst=display,dst=std{access=file{append},mux=ts,dst=${current.file.absolutePath}}}")
    }

    /**
     * Hands over the recordings that were left in the storage of the app, because the app was closed or crashed
     * while recording, or because there was no place to save them to (or the drive was not reached yet): they are taken
     * to the place that recordings are saved to now, like the others (see [RecordingLocation]). It is safe to call
     * whenever: a recording that is handed over already is not handed over twice.
     */
    fun recoverLeftovers(context: Context) {
        leftovers(context).forEach { RecordingExportWorker.enqueue(context.applicationContext, it, announce = false) }
    }

    /**
     * The recordings in the storage of the app that nothing writes to anymore: they wait to be moved to the recordings
     * folder or uploaded to the drive, or could not be. The DVR browser lists them too.
     */
    fun leftovers(context: Context): List<File> {
        val dir = recordingsDir(context) ?: return emptyList()
        val recent = System.currentTimeMillis() - LEFTOVER_AGE_MS
        val files = dir.listFiles { file ->
            file.isFile && file.extension == "ts" && file != session?.file && !BackgroundRecordings.isWriting(file) && file.lastModified() < recent
        }
        return files?.toList() ?: emptyList()
    }

    /** A recording only lasts as long as the playback of the media it was started for. */
    fun onPlayback(context: Context, media: MediaWrapper) {
        val current = session ?: return
        if (current.uri != media.uri.toString()) finish(context)
    }

    /** Ends the recording in progress, if any, and hands the file over to be taken to the place that recordings are saved to. */
    fun finish(context: Context) {
        val finished = session ?: return
        session = null
        activeData.postValue(null)
        RecordingExportWorker.enqueue(context.applicationContext, finished.file)
    }

    /** Where the recordings are written, before they are moved to the folder or uploaded to the drive */
    fun recordingsDir(context: Context): File? {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "recordings")
        return if (dir.isDirectory || dir.mkdirs()) dir else null
    }

    /** The file name is part of the stream output options: keep it free of the characters that have a meaning there. */
    fun safeName(title: String) = title
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .trim('_', '.')
            .take(60)
            .ifEmpty { "stream" }
}
