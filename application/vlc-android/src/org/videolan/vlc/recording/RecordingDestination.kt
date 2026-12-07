package org.videolan.vlc.recording

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.edit
import org.videolan.tools.Settings
import java.io.File
import java.io.IOException

/**
 * The recordings folder: a folder picked with the system folder picker (any storage app can offer one, which includes the
 * folders synchronised by cloud storage apps). It is one of the two places that recordings can be saved to, the other being
 * a signed-in drive, and only one of them is used at a time (see [RecordingLocation]). There is no default folder: without
 * a folder or a drive, nothing is recorded (see [RecordingSetup]).
 */
object RecordingDestination {

    /** The setting that holds the folder picked by the user, for the screens that follow it */
    const val KEY_FOLDER = "recordings_folder_uri"
    private const val TAG = "VLC/RecordingDestination"

    /** What a recording is: an MPEG transport stream */
    private const val MIME_TYPE = "video/mp2t"

    /** Asked for when a folder does not keep the name of a file that is created as a transport stream (see [create]) */
    private const val MIME_FALLBACK = "application/octet-stream"

    /** The folder picked by the user, null when none */
    fun getFolder(context: Context): Uri? =
            Settings.getInstance(context).getString(KEY_FOLDER, null)?.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) }

    fun setFolder(context: Context, folder: Uri?) {
        Settings.getInstance(context).edit { putString(KEY_FOLDER, folder?.toString()) }
    }

    /** Stops using the picked folder, and gives back the right to write to it. What is in the folder stays there. */
    fun clear(context: Context) {
        val folder = getFolder(context)
        setFolder(context, null)
        if (folder != null) release(context, folder)
    }

    /** Gives back the right to use [folder]: the system keeps only a limited number of them */
    fun release(context: Context, folder: Uri) {
        try {
            context.contentResolver.releasePersistableUriPermission(
                    folder, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (e: Exception) {
            Log.w(TAG, "Could not give back the access to $folder", e)
        }
    }

    /** A name for the folder, for the screens that show it. Empty when no folder is picked. */
    fun describe(context: Context): String {
        val folder = getFolder(context) ?: return ""
        return try {
            DocumentsContract.getTreeDocumentId(folder).substringAfter(':').ifEmpty { "/" }
        } catch (e: IllegalArgumentException) {
            folder.toString()
        }
    }

    /**
     * Copies [file], a recording, to [folder].
     *
     * Only a DVR recording is copied: a file named like one ([DvrRecordings.isRecordingName], so with the extension `.ts`).
     * The copy must keep that kind of name, and it must be as long as [file]: a copy that is not is deleted again and is an
     * error, so that the caller, which deletes [file] after a copy, never loses a recording to a short or renamed copy.
     * A copy of the same recording that is in the folder already (an earlier try that was cut off after the copy was
     * done) is not made twice.
     * @return the address of the copy, which means that [file] can be deleted
     * @throws IOException when the copy can't be written
     */
    @Throws(IOException::class)
    fun export(context: Context, file: File, folder: Uri): Uri {
        val resolver = context.contentResolver
        val name = file.name
        if (!DvrRecordings.isRecordingName(name)) throw IOException("$name is not named like a DVR recording")
        val size = file.length()
        existingCopy(resolver, folder, name, size)?.let { return it }
        val parent = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
        val target = create(resolver, parent, name)
        try {
            copy(resolver, file, target)
            // A folder that does not tell the size (a negative number) is believed; one that tells another size is not
            val written = sizeOf(resolver, target)
            if (written >= 0L && written != size) throw IOException("The copy of $name has $written of its $size bytes")
        } catch (e: IOException) {
            deleteQuietly(resolver, target)
            throw e
        } catch (e: RuntimeException) {
            deleteQuietly(resolver, target)
            throw e
        }
        return target
    }

    /**
     * Creates the file [name] in [parent] as a transport stream. Some folders add to the name that was asked for (an extension
     * that they know for the type, say): a name that stops being a DVR name ([DvrRecordings.isRecordingName]) is not kept,
     * and the file is created again with a type that the folder does not add an extension for.
     */
    @Throws(IOException::class)
    private fun create(resolver: ContentResolver, parent: Uri, name: String): Uri {
        for (type in arrayOf(MIME_TYPE, MIME_FALLBACK)) {
            val created = DocumentsContract.createDocument(resolver, parent, type, name) ?: continue
            val actual = displayNameOf(resolver, created)
            if (actual == null || DvrRecordings.isRecordingName(actual)) return created
            Log.w(TAG, "The folder named the file $actual instead of $name (type $type)")
            deleteQuietly(resolver, created)
        }
        throw IOException("Cannot create $name in the recordings folder")
    }

    /** The copy of the recording [name] that is in [folder] already, with exactly [size] bytes: the address of it, or null */
    private fun existingCopy(resolver: ContentResolver, folder: Uri, name: String, size: Long): Uri? {
        return try {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
            val columns = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_SIZE)
            val cursor = resolver.query(children, columns, null, null, null) ?: return null
            cursor.use {
                var found: Uri? = null
                while (found == null && it.moveToNext()) {
                    if (it.getString(1) == name && it.getLong(2) == size) {
                        found = DocumentsContract.buildDocumentUriUsingTree(folder, it.getString(0))
                    }
                }
                found
            }
        } catch (e: Exception) {
            // Not found is not an error: the copy is made
            Log.w(TAG, "Could not look for $name in $folder", e)
            null
        }
    }

    private fun displayNameOf(resolver: ContentResolver, document: Uri): String? = try {
        resolver.query(document, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

    /** The size that the folder reports for [document], -1 when it does not */
    private fun sizeOf(resolver: ContentResolver, document: Uri): Long = try {
        resolver.query(document, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L
        } ?: -1L
    } catch (e: Exception) {
        -1L
    }

    private fun deleteQuietly(resolver: ContentResolver, document: Uri) {
        try {
            DocumentsContract.deleteDocument(resolver, document)
        } catch (ignored: Exception) {
        }
    }

    private fun copy(resolver: ContentResolver, source: File, target: Uri) {
        val output = resolver.openOutputStream(target, "w") ?: throw IOException("Cannot write to $target")
        output.use { out -> source.inputStream().use { it.copyTo(out, 256 * 1024) } }
    }
}
