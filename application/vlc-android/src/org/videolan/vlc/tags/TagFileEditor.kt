package org.videolan.vlc.tags

import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import org.videolan.medialibrary.interfaces.Medialibrary
import org.videolan.vlc.util.FileUtils
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

private const val TAG = "VLC/TagFileEditor"

/** What was found out about a file before the editor is shown: [problem] is null when its tags can be edited, [fields] are the values now in the file */
class TagInspection(val format: TagFormat, val problem: TagFailure?, val fields: Map<TagField, String?>)

/** The result of an attempt to write tags into a file */
sealed class TagWriteResult {
    class Done(val write: TagWrite) : TagWriteResult()

    /** Android wants the user to agree first: [sender] starts the dialog of the system; when the user agrees, write again with [uri] */
    class NeedsConsent(val sender: IntentSender, val uri: Uri) : TagWriteResult()

    class Failed(val failure: TagFailure) : TagWriteResult()
}

/**
 * Gets write access to a music file on Android and hands it to [AudioTagEditor]. The file itself is opened first (it works when the
 * app may manage all files, and for the files of the app). Otherwise, from Android 10 on, the file is looked up in the media store
 * and the system asks the user to let the app change it. Everything here blocks: call it off the main thread.
 */
object TagFileEditor {

    /** The type of the file and whether its tags can be edited: the file is opened for reading only */
    fun inspect(file: File): TagInspection = try {
        RandomAccessFile(file, "r").use { raf ->
            val reading = AudioTagEditor.read(ChannelTagStorage(raf.channel, null))
            TagInspection(reading.format, if (reading.format == TagFormat.OTHER) TagFailure.UNSUPPORTED_TYPE else null, reading.fields)
        }
    } catch (e: TagException) {
        TagInspection(TagFormat.OTHER, e.failure, emptyMap())
    } catch (e: SecurityException) {
        TagInspection(TagFormat.OTHER, TagFailure.NO_ACCESS, emptyMap())
    } catch (e: IOException) {
        TagInspection(TagFormat.OTHER, TagFailure.READ_FAILED, emptyMap())
    }

    /**
     * Writes [changes] into [file]. [grantedUri] is the uri of an earlier [TagWriteResult.NeedsConsent] that the user agreed to, or
     * null for the first attempt.
     */
    fun write(context: Context, file: File, changes: Map<TagField, String>, grantedUri: Uri?): TagWriteResult {
        val cacheDir = context.cacheDir
        try {
            if (!file.isFile) return TagWriteResult.Failed(TagFailure.READ_FAILED)
            if (grantedUri == null) {
                val raf = openDirect(file)
                if (raf != null) {
                    return raf.use {
                        val channel = it.channel
                        TagWriteResult.Done(AudioTagEditor.edit(ChannelTagStorage(channel, channel), changes, cacheDir))
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return writeThroughMediaStore(context, file, changes, grantedUri, cacheDir)
            return TagWriteResult.Failed(TagFailure.NO_ACCESS)
        } catch (e: TagException) {
            Log.w(TAG, "Tags of " + file.name + " were not written: " + e.message)
            return TagWriteResult.Failed(e.failure)
        } catch (e: SecurityException) {
            return TagWriteResult.Failed(TagFailure.NO_ACCESS)
        } catch (e: IOException) {
            Log.w(TAG, "Tags of " + file.name + " were not written", e)
            return TagWriteResult.Failed(TagFailure.WRITE_FAILED)
        }
    }

    private fun openDirect(file: File): RandomAccessFile? = try {
        RandomAccessFile(file, "rw")
    } catch (e: IOException) {
        null
    } catch (e: SecurityException) {
        null
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeThroughMediaStore(context: Context, file: File, changes: Map<TagField, String>, grantedUri: Uri?, cacheDir: File): TagWriteResult {
        val resolver = context.contentResolver
        val uri = grantedUri ?: findMediaUri(context, file) ?: return TagWriteResult.Failed(TagFailure.NO_ACCESS)
        val opened = try {
            resolver.openFileDescriptor(uri, "rw")
        } catch (e: SecurityException) {
            return if (grantedUri != null) TagWriteResult.Failed(TagFailure.NO_ACCESS) else askForAccess(context, uri, e)
        } catch (e: FileNotFoundException) {
            return TagWriteResult.Failed(TagFailure.NO_ACCESS)
        }
        val descriptor = opened ?: return TagWriteResult.Failed(TagFailure.NO_ACCESS)
        return descriptor.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { input ->
                FileOutputStream(pfd.fileDescriptor).use { output ->
                    TagWriteResult.Done(AudioTagEditor.edit(ChannelTagStorage(input.channel, output.channel), changes, cacheDir))
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun askForAccess(context: Context, uri: Uri, e: SecurityException): TagWriteResult {
        val sender: IntentSender? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            MediaStore.createWriteRequest(context.contentResolver, listOf(uri)).intentSender
        } else {
            (e as? RecoverableSecurityException)?.userAction?.actionIntent?.intentSender
        }
        return if (sender == null) TagWriteResult.Failed(TagFailure.NO_ACCESS) else TagWriteResult.NeedsConsent(sender, uri)
    }

    private fun findMediaUri(context: Context, file: File): Uri? {
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        @Suppress("DEPRECATION")
        val dataColumn = MediaStore.Audio.Media.DATA
        val cursor = context.contentResolver.query(collection, arrayOf(MediaStore.Audio.Media._ID), "$dataColumn=?", arrayOf(file.path), null)
                ?: return null
        return cursor.use { if (it.moveToFirst()) ContentUris.withAppendedId(collection, it.getLong(0)) else null }
    }

    /** After a change: the media store scans the file again and the media library of the app reloads the folder of the file */
    fun refreshLibraries(context: Context, file: File) {
        try {
            MediaScannerConnection.scanFile(context.applicationContext, arrayOf(file.path), null, null)
        } catch (e: Exception) {
            Log.w(TAG, "The media store could not be told about " + file.name, e)
        }
        val parent = FileUtils.getParent(file.path) ?: return
        try {
            val ml = Medialibrary.getInstance()
            if (ml.isInitiated) ml.reload(parent)
        } catch (e: Exception) {
            Log.w(TAG, "The media library could not reload " + parent, e)
        }
    }
}
