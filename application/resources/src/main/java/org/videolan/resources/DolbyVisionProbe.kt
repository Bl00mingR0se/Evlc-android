/*
 * ************************************************************************
 *  DolbyVisionProbe.kt
 * *************************************************************************
 * E-VLC: finds out whether a local video file carries Dolby Vision and which profile, by reading
 * the Dolby Vision configuration record of its first video track (the dvcC / dvvC box of an MP4 or
 * MOV, the BlockAdditionMapping of a Matroska file). Nothing else is parsed and nothing is decoded.
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 * **************************************************************************
 */

package org.videolan.resources

import android.net.Uri
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale

/** The Dolby Vision configuration record of a video track */
data class DolbyVisionInfo(
        val profile: Int,
        val level: Int,
        val rpuPresent: Boolean,
        val elPresent: Boolean,
        val blPresent: Boolean,
        val compatibilityId: Int
) {
    /** Profile 7 and the other layouts that carry an enhancement layer next to the base layer */
    val dualLayer get() = elPresent

    /** The widest picture the level allows */
    val maxWidth get() = when {
        level >= 11 -> 7680
        level >= 6 -> 3840
        level >= 3 -> 1920
        else -> 1280
    }

    /** The tallest picture the level allows */
    val maxHeight get() = when {
        level >= 11 -> 4320
        level >= 6 -> 2160
        level >= 3 -> 1080
        else -> 720
    }

    /** "dvhe.08.06" style name, as in the codec string of the stream */
    fun describe(): String = String.format(Locale.ROOT, "dv.%02d.%02d%s", profile, level, if (elPresent) " BL+EL" else "")
}

object DolbyVisionProbe {
    private const val TAG = "VLC/CompatProfile"

    /** How much of the start of a file is searched (a Matroska file keeps its track list there) */
    private const val HEAD_BYTES = 2 * 1024 * 1024

    /** A movie box bigger than this is not read: the file is left to the standard player */
    private const val MOOV_MAX_BYTES = 24L * 1024L * 1024L

    private val DVCC = "dvcC".toByteArray(Charsets.ISO_8859_1)
    private val DVVC = "dvvC".toByteArray(Charsets.ISO_8859_1)

    /**
     * @return the Dolby Vision record of the first track of the file at [uri] (only local "file" addresses are read),
     * null when the file holds none, is not an MP4 / MOV / Matroska file or cannot be read
     */
    fun probe(uri: Uri?): DolbyVisionInfo? {
        if (uri == null || uri.scheme != "file") return null
        val path = uri.path ?: return null
        return try {
            RandomAccessFile(File(path), "r").use { file -> probe(file.channel) }
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot read the Dolby Vision record of ${File(path).name}", t)
            null
        }
    }

    internal fun probe(channel: FileChannel): DolbyVisionInfo? {
        val size = channel.size()
        if (size < 16L) return null
        val head = readAt(channel, 0L, minOf(size, HEAD_BYTES.toLong()).toInt())
        if (head.size < 8) return null
        return when {
            head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() && head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte() ->
                probeMp4(channel, size)
            head.u8(0) == 0x1A && head.u8(1) == 0x45 && head.u8(2) == 0xDF && head.u8(3) == 0xA3 -> findInMatroska(head)
            else -> null
        }
    }

    private fun probeMp4(channel: FileChannel, size: Long): DolbyVisionInfo? {
        var position = 0L
        var boxes = 0
        while (position + 8L <= size && boxes < 256) {
            boxes++
            val header = readAt(channel, position, 16)
            if (header.size < 8) return null
            var boxSize = header.u32(0)
            val type = String(header, 4, 4, Charsets.ISO_8859_1)
            var headerLength = 8L
            if (boxSize == 1L) {
                if (header.size < 16) return null
                boxSize = header.u64(8)
                headerLength = 16L
            } else if (boxSize == 0L) {
                boxSize = size - position
            }
            if (boxSize < headerLength) return null
            if (type == "moov") {
                val bodyLength = minOf(boxSize - headerLength, size - position - headerLength)
                if (bodyLength <= 0L || bodyLength > MOOV_MAX_BYTES) return null
                return findInMp4Boxes(readAt(channel, position + headerLength, bodyLength.toInt()))
            }
            position += boxSize
        }
        return null
    }

    /** The movie box of an MP4: a dvcC or dvvC box, 8 bytes of header and the 24 bytes of the record, sits in the entry of the video track */
    internal fun findInMp4Boxes(data: ByteArray): DolbyVisionInfo? {
        var from = 0
        while (true) {
            val i = nextConfigType(data, from)
            if (i < 0) return null
            if (i >= 4 && data.u32(i - 4) == 32L) {
                parseConfig(data, i + 4)?.let { return it }
            }
            from = i + 4
        }
    }

    /**
     * The start of a Matroska file: the record is the BlockAddIDExtraData (0x41ED) that follows a BlockAddIDType (0x41E7)
     * whose 4 byte value is "dvcC" or "dvvC".
     */
    internal fun findInMatroska(data: ByteArray): DolbyVisionInfo? {
        var from = 0
        while (true) {
            val i = nextConfigType(data, from)
            if (i < 0) return null
            if (i >= 3 && data.u8(i - 3) == 0x41 && data.u8(i - 2) == 0xE7 && data.u8(i - 1) == 0x84) {
                val start = findExtraData(data, i + 4)
                if (start >= 0) parseConfig(data, start)?.let { return it }
            }
            from = i + 4
        }
    }

    /** @return where the data of the BlockAddIDExtraData element found after [from] starts, -1 if there is none close by */
    private fun findExtraData(data: ByteArray, from: Int): Int {
        val limit = minOf(data.size - 3, from + 32)
        var i = from
        while (i < limit) {
            if (data.u8(i) == 0x41 && data.u8(i + 1) == 0xED) {
                val first = data.u8(i + 2)
                // the size of the element is an EBML variable length integer: 0x98 is 24
                val length = Integer.numberOfLeadingZeros(first) - 24 + 1
                if (first == 0 || length < 1 || length > 8 || i + 2 + length > data.size) return -1
                var value = (first and (0xFF shr length)).toLong()
                for (k in 1 until length) value = (value shl 8) or data.u8(i + 2 + k).toLong()
                return if (value >= 5L) i + 2 + length else -1
            }
            i++
        }
        return -1
    }

    /** @return the index of the next "dvcC" or "dvvC" at or after [from], -1 if there is none */
    private fun nextConfigType(data: ByteArray, from: Int): Int {
        val a = indexOf(data, DVCC, from)
        val b = indexOf(data, DVVC, from)
        return when {
            a < 0 -> b
            b < 0 -> a
            else -> minOf(a, b)
        }
    }

    private fun indexOf(data: ByteArray, pattern: ByteArray, from: Int): Int {
        var i = maxOf(from, 0)
        val last = data.size - pattern.size
        while (i <= last) {
            var k = 0
            while (k < pattern.size && data[i + k] == pattern[k]) k++
            if (k == pattern.size) return i
            i++
        }
        return -1
    }

    /**
     * The DOVIDecoderConfigurationRecord: version (2 bytes), then 16 bits that are the profile (7), the level (6)
     * and the rpu, el and bl present flags (1 each), then the 4 bits of the base layer signal compatibility id.
     */
    internal fun parseConfig(data: ByteArray, offset: Int): DolbyVisionInfo? {
        if (offset < 0 || offset + 5 > data.size) return null
        val major = data.u8(offset)
        if (major == 0 || major > 3) return null
        val bits = (data.u8(offset + 2) shl 8) or data.u8(offset + 3)
        val profile = bits ushr 9
        val level = (bits ushr 3) and 0x3F
        if (profile > 15 || level < 1 || level > 13) return null
        return DolbyVisionInfo(
                profile = profile,
                level = level,
                rpuPresent = ((bits ushr 2) and 1) == 1,
                elPresent = ((bits ushr 1) and 1) == 1,
                blPresent = (bits and 1) == 1,
                compatibilityId = data.u8(offset + 4) ushr 4)
    }

    private fun readAt(channel: FileChannel, position: Long, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val buffer = ByteBuffer.allocate(length)
        var at = position
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, at)
            if (read <= 0) break
            at += read
        }
        return if (buffer.position() == length) buffer.array() else buffer.array().copyOf(buffer.position())
    }

    private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xFF

    private fun ByteArray.u32(index: Int): Long =
            (u8(index).toLong() shl 24) or (u8(index + 1).toLong() shl 16) or (u8(index + 2).toLong() shl 8) or u8(index + 3).toLong()

    private fun ByteArray.u64(index: Int): Long = (u32(index) shl 32) or u32(index + 4)
}
