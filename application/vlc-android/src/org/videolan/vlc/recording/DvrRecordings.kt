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
import java.io.IOException
import java.io.InputStream

/**
 * A recording that the DVR browser lists.
 * @property uri where it is: a `content://` address for the recordings folder and for the shared videos, a `file://` one
 * for the storage of the app
 * @property name the name of the file
 * @property recordedAt when it was recorded, in milliseconds since the epoch
 * @property size in bytes, 0 when the folder does not tell
 * @property place which of the places that [DvrRecordings] looks in it is in
 * @property identity what tells the file, whichever way it was found: the same file comes with two different addresses when
 * the recordings folder is one that the shared videos show too, and the identity is the same for both, see [DvrRecordings.identityOf]
 */
class DvrRecording(val uri: Uri, val name: String, val recordedAt: Long, val size: Long, val place: Place, val identity: String) {

    enum class Place { FOLDER, SHARED, APP }

    /** What the list shows: the channel and the show, from the name of the file */
    val title: String = DvrRecordings.titleFromName(name)
}

/** The space of the storage that the recordings are on, in bytes */
class DvrStorage(val free: Long, val total: Long)

/**
 * What the DVR browser shows: the recordings that are saved on this phone, how much space is left where they are, and
 * deleting them. Recordings are saved to ONE place (see [RecordingLocation]): the folder that the user picked, or a drive.
 * With a folder, they are in the folder. With a drive, the ones that are listed here are those that have not reached the
 * drive yet: in the folder that is being emptied into it, or in the storage of the app.
 * Two places are also looked in for what earlier versions left behind: the shared videos (`Movies/E-VLC`, where E-VLC
 * 4.0.0 and earlier saved recordings when no folder was picked) and the storage of the app (what was not moved yet).
 *
 * Only DVR recordings are listed: MPEG transport streams (`.ts`) with the name that E-VLC gives them ([isRecordingName]).
 */
object DvrRecordings {

    private const val TAG = "VLC/DvrRecordings"
    private const val EXTERNAL_STORAGE_PROVIDER = "com.android.externalstorage.documents"

    /** Where E-VLC 4.0.0 and earlier saved the recordings when no folder was picked (Android 10 and later), under the shared videos */
    const val LEGACY_FOLDER = "Movies/E-VLC"

    /** The length of a packet of an MPEG transport stream, in bytes */
    const val TS_PACKET = 188

    /** The first byte of every packet of an MPEG transport stream */
    private const val TS_SYNC = 0x47

    /** How many packets at the start of a file are looked at to tell a transport stream */
    private const val TS_CHECKED = 3

    /** The name that [RecordingManager] and [RecordingService] give a file: 20261207-001500_Channel_Show.ts */
    private val NAME = Regex("^\\d{8}-\\d{6}_.+\\.ts$", RegexOption.IGNORE_CASE)

    fun isRecordingName(name: String) = NAME.matches(name)

    /** The channel and the show of a file name: 20261207-001500_Channel_Show.ts gives "Channel Show" */
    fun titleFromName(name: String): String {
        val base = name.substringBeforeLast('.')
        val text = if (isRecordingName(name)) base.substringAfter('_') else base
        return text.replace('_', ' ').trim().ifEmpty { name }
    }

    /**
     * The first bytes of a file, as many as [looksLikeTransportStream] needs (fewer when the file is shorter).
     * The caller closes [input].
     */
    @Throws(IOException::class)
    fun readHead(input: InputStream): ByteArray {
        val buffer = ByteArray(TS_PACKET * TS_CHECKED)
        var read = 0
        while (read < buffer.size) {
            val count = input.read(buffer, read, buffer.size - read)
            if (count < 0) break
            read += count
        }
        return buffer.copyOf(read)
    }

    /**
     * True when [head], the start of a file that is [length] bytes long, is the start of an MPEG transport stream: the file
     * holds at least one packet, and the packets, which are 188 bytes long, each begin with the byte 0x47. libvlc writes
     * the recordings with the `ts` muxer, which makes exactly that (nothing is re-encoded).
     */
    fun looksLikeTransportStream(head: ByteArray, length: Long): Boolean {
        if (length < TS_PACKET || head.isEmpty()) return false
        var offset = 0
        while (offset < head.size) {
            if (head[offset].toInt() != TS_SYNC) return false
            offset += TS_PACKET
        }
        return true
    }

    /** True when [file] is an MPEG transport stream (see [looksLikeTransportStream]). False when it can not be read. */
    fun isTransportStream(file: File): Boolean = try {
        file.inputStream().use { looksLikeTransportStream(readHead(it), file.length()) }
    } catch (e: IOException) {
        false
    }

    /**
     * All the recordings that are saved on this phone, the newest first. It reads the folders, so it is not called on the
     * main thread. A place that can not be read is left out.
     */
    fun list(context: Context): List<DvrRecording> {
        val app = context.applicationContext
        val found = ArrayList<DvrRecording>()
        val folder = RecordingDestination.getFolder(app)
        if (folder != null && RecordingSetup.hasFolder(app)) found.addAll(inFolder(app, folder).orEmpty())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) found.addAll(inSharedVideos(app).orEmpty())
        // Not moved to the folder yet, or kept in the storage of the app because they could not be moved or uploaded. A
        // recording that is just being moved is in both places for a moment: it is listed once.
        val names = found.mapTo(HashSet()) { it.name }
        for (file in RecordingManager.leftovers(app)) {
            if (file.name in names) continue
            found.add(DvrRecording(Uri.fromFile(file), file.name, PendingUpload.startFromName(file.name, file.lastModified()), file.length(), DvrRecording.Place.APP, identityOfFile(file)))
        }
        return distinct(found).sortedByDescending { it.recordedAt }
    }

    /**
     * A row for every file, whichever way it was found: the first one found stays (the recordings folder is looked in before
     * the shared videos, and a folder of the system's document access is the one that can be played and deleted the same way).
     * The folder that the user picked may be `Movies/E-VLC`, which the shared videos show as well: the same file then comes
     * twice, with two addresses that look nothing alike, and is the same file by its place on the storage ([DvrRecording.identity]).
     * Two files that have the same name in two different places are two files, and both stay.
     */
    internal fun distinct(rows: List<DvrRecording>): List<DvrRecording> {
        val seen = HashSet<String>()
        val result = ArrayList<DvrRecording>(rows.size)
        for (row in rows) {
            if (seen.add(row.identity)) result.add(row)
        }
        return result
    }

    /**
     * What tells a file on a storage of the phone, the same for the system's document access and for the shared videos:
     * the storage, a colon and the place on it, the way the documents of the external storage name themselves
     * (`primary:Movies/E-VLC/name.ts`). The letters of the folders do not count (the storage of the phone does not tell them apart).
     *
     * @param volume the storage: `primary`, or the name of a card
     * @param path the folders and the name of the file, without a slash at the start
     */
    internal fun identityOf(volume: String, path: String) = "${volume.lowercase()}:${path.trim('/').lowercase()}"

    /** The shared videos name the storage of the phone `external_primary`, the documents `primary`, and a card has the same name in both */
    internal fun volumeOfMedia(volumeName: String?) = volumeName.orEmpty().removePrefix("external_").ifEmpty { "primary" }

    /** A file of the storage of the app, by its place: a link or a relative path does not make a second file */
    private fun identityOfFile(file: File): String = "file:" + try {
        file.canonicalPath
    } catch (e: IOException) {
        file.absolutePath
    }

    /**
     * The recordings that are saved in a folder of this phone: the recordings folder, and the shared videos of earlier
     * versions. The ones in the storage of the app are not in it.
     * Null when a place could not be read, which is not the same as "has none": what is concluded from "has none" (the
     * move to a drive lets go of the folder when it is empty) must not be concluded from a folder that failed to answer.
     */
    fun savedLocally(context: Context): List<DvrRecording>? {
        val app = context.applicationContext
        val found = ArrayList<DvrRecording>()
        val folder = RecordingDestination.getFolder(app)
        if (folder != null) {
            val inside = inFolder(app, folder) ?: return null
            found.addAll(inside)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val shared = inSharedVideos(app) ?: return null
            found.addAll(shared)
        }
        return distinct(found)
    }

    /** The recordings in the folder that the user picked, which is a tree of the system's document access. Null when it could not be read. */
    private fun inFolder(context: Context, folder: Uri): List<DvrRecording>? {
        val result = ArrayList<DvrRecording>()
        try {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
            val columns = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                    DocumentsContract.Document.COLUMN_MIME_TYPE)
            // No answer at all (a null cursor) means that the app that keeps the folder did not answer
            val cursor = context.contentResolver.query(children, columns, null, null, null) ?: return null
            cursor.use {
                while (it.moveToNext()) {
                    val name = it.getString(1) ?: continue
                    if (it.getString(4) == DocumentsContract.Document.MIME_TYPE_DIR || !isRecordingName(name)) continue
                    val documentId = it.getString(0)
                    val uri = DocumentsContract.buildDocumentUriUsingTree(folder, documentId)
                    // The documents of the external storage are named by their place ("primary:Movies/E-VLC/name.ts"), the others by what their app makes up
                    val identity = if (folder.authority == EXTERNAL_STORAGE_PROVIDER && documentId.contains(':')) {
                        identityOf(documentId.substringBefore(':'), documentId.substringAfter(':'))
                    } else "${folder.authority}:$documentId"
                    result.add(DvrRecording(uri, name, PendingUpload.startFromName(name, it.getLong(3)), it.getLong(2), DvrRecording.Place.FOLDER, identity))
                }
            }
        } catch (e: Exception) {
            // The access to the folder was taken back, or the app that keeps the folder fails: the other places are still listed
            Log.w(TAG, "Could not list the recordings in $folder", e)
            return null
        }
        return result
    }

    /** The recordings in `Movies/E-VLC` of the shared videos, where earlier versions saved them when no folder was picked. Null when they could not be read. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun inSharedVideos(context: Context): List<DvrRecording>? {
        val result = ArrayList<DvrRecording>()
        try {
            val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val columns = arrayOf(
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.DATE_MODIFIED,
                    MediaStore.Video.Media.VOLUME_NAME,
                    MediaStore.Video.Media.RELATIVE_PATH)
            val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
            val cursor = context.contentResolver.query(collection, columns, selection, arrayOf("$LEGACY_FOLDER/%"), null) ?: return null
            cursor.use {
                while (it.moveToNext()) {
                    val name = it.getString(1) ?: continue
                    if (!isRecordingName(name)) continue
                    val uri = ContentUris.withAppendedId(collection, it.getLong(0))
                    // The place of the file on its storage, the same words that the documents of the external storage use
                    val identity = identityOf(volumeOfMedia(it.getString(4)), "${it.getString(5).orEmpty().trim('/')}/$name")
                    // The date of the file is in seconds
                    result.add(DvrRecording(uri, name, PendingUpload.startFromName(name, it.getLong(3) * 1000L), it.getLong(2), DvrRecording.Place.SHARED, identity))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not list the recordings in the shared videos", e)
            return null
        }
        return result
    }

    /**
     * The space of the storage that new recordings go to, null when it can not be told: the folder that the user picked may
     * be kept by an app that is not a storage of this phone (a cloud storage app, say), and a drive has no space to tell
     * (what waits to be uploaded is in the storage of the app).
     */
    @Suppress("DEPRECATION")
    fun storage(context: Context): DvrStorage? {
        val app = context.applicationContext
        val place: File? = when (RecordingLocation.kind(app)) {
            RecordingLocation.Kind.FOLDER -> RecordingDestination.getFolder(app)?.let { storageOf(app, it) }
            RecordingLocation.Kind.CLOUD, RecordingLocation.Kind.NONE -> null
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
    fun delete(context: Context, recording: DvrRecording): Boolean = deleteUri(context, recording.uri)

    /**
     * Deletes the recording at [uri], wherever it is: a document of the recordings folder, a shared video, or a file of the
     * app. Returns false when it could not be deleted.
     */
    fun deleteUri(context: Context, uri: Uri): Boolean {
        val app = context.applicationContext
        return try {
            when {
                uri.scheme == "file" -> uri.path?.let { File(it).delete() } ?: false
                DocumentsContract.isDocumentUri(app, uri) -> DocumentsContract.deleteDocument(app.contentResolver, uri)
                else -> app.contentResolver.delete(uri, null, null) > 0
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not delete $uri", e)
            false
        }
    }
}
