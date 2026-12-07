package org.videolan.vlc.recording

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import org.videolan.vlc.cloud.PendingUpload
import java.io.File

/**
 * A recording that the DVR browser lists.
 * @property uri where it is: a `content://` address for the recordings folder and for the shared videos, a `file://` one
 * for the storage of the app
 * @property name the name of the file
 * @property recordedAt when it was recorded, in milliseconds since the epoch
 * @property size in bytes, 0 when the folder does not tell
 * @property place which of the places that [DvrRecordings] looks in it is in
 */
class DvrRecording(val uri: Uri, val name: String, val recordedAt: Long, val size: Long, val place: Place) {

    enum class Place { FOLDER, SHARED, APP }

    /** What the list shows: the channel and the show, from the name of the file */
    val title: String = DvrRecordings.titleFromName(name)
}

/** The space of the storage that the recordings are on, in bytes */
class DvrStorage(val free: Long, val total: Long)

/**
 * What the DVR browser shows: the recordings that are saved, how much space is left where they are, and deleting them.
 * The recordings are looked for where [RecordingDestination] and [RecordingExportWorker] put them: in the folder that the
 * user picked, in the shared videos (`Movies/E-VLC`), and, for the ones that were not moved yet or could not be, in the
 * storage of the app.
 */
object DvrRecordings {

    private const val TAG = "VLC/DvrRecordings"
    private const val EXTERNAL_STORAGE_PROVIDER = "com.android.externalstorage.documents"

    /** The name that [RecordingManager] and [RecordingService] give a file: 20261207-001500_Channel_Show.ts */
    private val NAME = Regex("^\\d{8}-\\d{6}_.+\\.ts$", RegexOption.IGNORE_CASE)

    fun isRecordingName(name: String) = NAME.matches(name)

    /** The channel and the show of a file name: 20261207-001500_Channel_Show.ts gives "Channel Show" */
    fun titleFromName(name: String): String {
        val base = name.substringBeforeLast('.')
        val text = if (isRecordingName(name)) base.substringAfter('_') else base
        return text.replace('_', ' ').trim().ifEmpty { name }
    }

    /** All the recordings that are saved, the newest first. It reads the folders, so it is not called on the main thread. */
    fun list(context: Context): List<DvrRecording> {
        val app = context.applicationContext
        val found = ArrayList<DvrRecording>()
        if (RecordingSetup.hasFolder(app)) RecordingDestination.getFolder(app)?.let { found += inFolder(app, it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) found += inSharedVideos(app)
        // Not moved to the folder yet, or kept in the storage of the app because they could not be moved. A recording that
        // is just being moved is in both places for a moment: it is listed once.
        val names = found.mapTo(HashSet()) { it.name }
        for (file in RecordingManager.leftovers(app)) {
            if (file.name in names) continue
            found += DvrRecording(Uri.fromFile(file), file.name, PendingUpload.startFromName(file.name, file.lastModified()), file.length(), DvrRecording.Place.APP)
        }
        return found.sortedByDescending { it.recordedAt }
    }

    /** The recordings in the folder that the user picked, which is a tree of the system's document access */
    private fun inFolder(context: Context, folder: Uri): List<DvrRecording> {
        val result = ArrayList<DvrRecording>()
        try {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
            val columns = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                    DocumentsContract.Document.COLUMN_MIME_TYPE)
            context.contentResolver.query(children, columns, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    if (cursor.getString(4) == DocumentsContract.Document.MIME_TYPE_DIR || !isRecordingName(name)) continue
                    val uri = DocumentsContract.buildDocumentUriUsingTree(folder, cursor.getString(0))
                    result += DvrRecording(uri, name, PendingUpload.startFromName(name, cursor.getLong(3)), cursor.getLong(2), DvrRecording.Place.FOLDER)
                }
            }
        } catch (e: Exception) {
            // The access to the folder was taken back, or the app that keeps the folder fails: the other places are still listed
            Log.w(TAG, "Could not list the recordings in $folder", e)
        }
        return result
    }

    /** The recordings in `Movies/E-VLC` of the shared videos, where they go when no folder was picked */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun inSharedVideos(context: Context): List<DvrRecording> {
        val result = ArrayList<DvrRecording>()
        try {
            val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val columns = arrayOf(
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.DATE_MODIFIED)
            val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
            context.contentResolver.query(collection, columns, selection, arrayOf("${RecordingDestination.DEFAULT_FOLDER}/%"), null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    if (!isRecordingName(name)) continue
                    val uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
                    // The date of the file is in seconds
                    result += DvrRecording(uri, name, PendingUpload.startFromName(name, cursor.getLong(3) * 1000L), cursor.getLong(2), DvrRecording.Place.SHARED)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not list the recordings in the shared videos", e)
        }
        return result
    }

    /**
     * The space of the storage that new recordings go to, null when it can not be told: the folder that the user picked may
     * be kept by an app that is not a storage of this phone (a cloud storage app, say).
     */
    @Suppress("DEPRECATION")
    fun storage(context: Context): DvrStorage? {
        val app = context.applicationContext
        val place: File? = when {
            RecordingSetup.hasFolder(app) -> RecordingDestination.getFolder(app)?.let { storageOf(app, it) }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> Environment.getExternalStorageDirectory()
            else -> RecordingManager.recordingsDir(app)
        }
        if (place == null) return null
        return try {
            val stat = StatFs(place.path)
            DvrStorage(stat.availableBytes, stat.totalBytes)
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the space of $place", e)
            null
        }
    }

    /** A place on the storage that holds [folder]: the phone's own storage, or a card (`/storage/<id>`) */
    @Suppress("DEPRECATION")
    private fun storageOf(context: Context, folder: Uri): File? {
        if (folder.authority != EXTERNAL_STORAGE_PROVIDER) return null
        val volume = try {
            DocumentsContract.getTreeDocumentId(folder).substringBefore(':')
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (volume == "primary") return Environment.getExternalStorageDirectory()
        return context.getExternalFilesDirs(null).filterNotNull().firstOrNull { it.path.startsWith("/storage/$volume/") }
    }

    /** Deletes [recording]. Returns false when it could not be deleted, which the screen says. */
    fun delete(context: Context, recording: DvrRecording): Boolean {
        val app = context.applicationContext
        return try {
            when (recording.place) {
                DvrRecording.Place.APP -> recording.uri.path?.let { File(it).delete() } ?: false
                DvrRecording.Place.FOLDER -> DocumentsContract.deleteDocument(app.contentResolver, recording.uri)
                DvrRecording.Place.SHARED -> app.contentResolver.delete(recording.uri, null, null) > 0
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not delete ${recording.name}", e)
            false
        }
    }
}
