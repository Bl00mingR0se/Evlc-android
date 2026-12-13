package org.videolan.vlc.tags

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** A file that can be read and written at any position */
interface TagStorage {
    fun size(): Long

    /** Up to [length] bytes from [position]; fewer (or none) at the end of the file */
    fun readAt(position: Long, length: Int): ByteArray

    /** Writes the first [length] bytes of [data] at [position] */
    fun writeAt(position: Long, data: ByteArray, length: Int)

    /** Cuts the file to [size] bytes (it never makes it longer) */
    fun truncate(size: Long)
}

/**
 * A storage on file channels: [reader] reads and [writer] writes (the same channel for a RandomAccessFile). Without a writer the
 * storage is read only. The positions are given to every call, so the two channels of one file descriptor do not disturb each other.
 */
class ChannelTagStorage(private val reader: FileChannel, private val writer: FileChannel?) : TagStorage {
    override fun size(): Long = reader.size()

    override fun readAt(position: Long, length: Int): ByteArray {
        if (position < 0 || length <= 0) return ByteArray(0)
        val buffer = ByteBuffer.allocate(length)
        var at = position
        while (buffer.hasRemaining()) {
            val n = reader.read(buffer, at)
            if (n < 0) break
            at += n
        }
        return if (buffer.hasRemaining()) buffer.array().copyOf(buffer.position()) else buffer.array()
    }

    override fun writeAt(position: Long, data: ByteArray, length: Int) {
        val channel = writer ?: throw IOException("the file is open for reading only")
        val buffer = ByteBuffer.wrap(data, 0, length)
        var at = position
        while (buffer.hasRemaining()) {
            at += channel.write(buffer, at)
        }
    }

    override fun truncate(size: Long) {
        val channel = writer ?: throw IOException("the file is open for reading only")
        channel.truncate(size)
    }
}
