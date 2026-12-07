package org.videolan.vlc.recording

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.edit
import org.videolan.tools.Settings
import java.io.File
import java.io.IOException

/**
 * Where the finished recordings go: a folder picked with the system folder picker (any storage app can offer one,
 * which includes the folders synchronised by cloud storage apps), or `Movies/E-VLC` when none was picked.
 */
object RecordingDestination {

    /** The setting that holds the folder picked by the user, for the screens that follow it */
    const val KEY_FOLDER = "recordings_folder_uri"
    private const val TAG = "VLC/RecordingDestination"
    private const val MIME_TYPE = "video/mp2t"

    /** Where the recordings go when no folder was picked (Android 10 and later), under the shared videos */
    const val DEFAULT_FOLDER = "Movies/E-VLC"

    /** The folder picked by the user, null for the default one */
    fun getFolder(context: Context): Uri? =
            Settings.getInstance(context).getString(KEY_FOLDER, null)?.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) }

    fun setFolder(context: Context, folder: Uri?) {
        Settings.getInstance(context).edit { putString(KEY_FOLDER, folder?.toString()) }
    }

    /** Stops using the picked folder: what is recorded next goes to the default folder, and the right to write to the folder is given back */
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

    /** A name for the folder, for the screens that show it */
    fun describe(context: Context): String {
        val folder = getFolder(context) ?: return DEFAULT_FOLDER
        return try {
            DocumentsContract.getTreeDocumentId(folder).substringAfter(':').ifEmpty { "/" }
        } catch (e: IllegalArgumentException) {
            folder.toString()
        }
    }

    /**
     * Copies [file] to [folder], or to the default folder when [folder] is null.
     * @return the address of the copy, which means that [file] can be deleted; null when no copy was made and [file] is
     * the only one that is kept (the default folder needs Android 10)
     * @throws IOException when the copy can't be written
     */
    @Throws(IOException::class)
    fun export(context: Context, file: File, folder: Uri?): Uri? {
        val resolver = context.contentResolver
        if (folder != null) {
            val parent = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
            val target = DocumentsContract.createDocument(resolver, parent, MIME_TYPE, file.name)
                    ?: throw IOException("Cannot create ${file.name} in $folder")
            try {
                copy(resolver, file, target)
            } catch (e: IOException) {
                try {
                    DocumentsContract.deleteDocument(resolver, target)
                } catch (ignored: Exception) {
                }
                throw e
            }
            return target
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Video.Media.MIME_TYPE, MIME_TYPE)
            put(MediaStore.Video.Media.RELATIVE_PATH, DEFAULT_FOLDER)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val target = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Cannot create ${file.name} in $DEFAULT_FOLDER")
        try {
            copy(resolver, file, target)
        } catch (e: IOException) {
            resolver.delete(target, null, null)
            throw e
        }
        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        resolver.update(target, values, null, null)
        return target
    }

    private fun copy(resolver: ContentResolver, source: File, target: Uri) {
        val output = resolver.openOutputStream(target, "w") ?: throw IOException("Cannot write to $target")
        output.use { out -> source.inputStream().use { it.copyTo(out, 256 * 1024) } }
    }
}
