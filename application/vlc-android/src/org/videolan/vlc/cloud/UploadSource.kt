package org.videolan.vlc.cloud

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * A recording to upload: in the storage of the app, or in the folder that the user picked for the recordings. Uploading
 * is done in pieces, and after a failure it goes on where it stopped, so a source has to be readable from any position.
 */
interface UploadSource {

    /** The size in bytes */
    val size: Long

    /** A new stream that starts at byte [offset] of the recording. The caller closes it. */
    @Throws(IOException::class)
    fun openAt(offset: Long): InputStream
}

/** A recording in the storage of the app */
class FileSource(private val file: File) : UploadSource {

    override val size: Long get() = file.length()

    override fun openAt(offset: Long): InputStream {
        val stream = FileInputStream(file)
        try {
            skipBytes(stream, offset)
        } catch (e: IOException) {
            stream.close()
            throw e
        }
        return stream
    }
}

/** A recording that the system gives access to with a `content://` address (a folder picked by the user, or the shared videos) */
class UriSource(private val context: Context, private val uri: Uri, override val size: Long) : UploadSource {

    override fun openAt(offset: Long): InputStream {
        val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot read $uri")
        try {
            skipBytes(stream, offset)
        } catch (e: IOException) {
            stream.close()
            throw e
        }
        return stream
    }
}

/**
 * The size in bytes that the system reports for the recording at [uri] right now, [fallback] when it does not tell. A size
 * that was read from a list can be stale or missing, and a recording is only deleted from the phone after the drive was
 * checked to hold exactly as many bytes as the recording has, so the size is asked again where it matters.
 */
internal fun currentSize(context: Context, uri: Uri, fallback: Long): Long {
    try {
        val size = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        if (size >= 0L) return size
    } catch (e: Exception) {
        // The provider does not say: the size that was known is used
    }
    return fallback
}

/** Skips [count] bytes of [stream]. skip() may give up before the end without saying why, which a read tells apart. */
private fun skipBytes(stream: InputStream, count: Long) {
    var left = count
    while (left > 0L) {
        val skipped = stream.skip(left)
        if (skipped > 0L) {
            left -= skipped
        } else if (stream.read() < 0) {
            throw IOException("The recording is shorter than expected")
        } else {
            left--
        }
    }
}
