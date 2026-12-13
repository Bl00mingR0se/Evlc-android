package org.videolan.vlc.tags

import java.io.ByteArrayOutputStream

/** One frame of an ID3v2 tag: its id and all of its bytes (header included), so a frame that is not changed is copied as it is */
internal class Id3Frame(val id: String, val bytes: ByteArray)

internal class Id3Tag(val version: Int, val flags: Int, val total: Int, val frames: List<Id3Frame>)

/**
 * Reading and writing the ID3v2.3 and ID3v2.4 tags of MP3 files. Only the frames of the changed fields are replaced; every other
 * frame (cover art, comments, ...) is kept byte for byte, and the new tag keeps the version of the old one (a file without a tag
 * gets version 2.3). Rare variants (version 2.2, unsynchronised tags, an extended header, a footer) are refused.
 */
internal object Id3v2 {
    /** Padding added when a tag has to grow, so the next edits fit without writing the file again */
    const val PAD_NEW = 2048

    private val IDS: Map<TagField, List<String>> = mapOf(
            TagField.TITLE to listOf("TIT2"),
            TagField.ARTIST to listOf("TPE1"),
            TagField.ALBUM to listOf("TALB"),
            TagField.GENRE to listOf("TCON"),
            TagField.YEAR to listOf("TYER", "TDRC"),
    )

    fun isId3(head: ByteArray) = startsWithAscii(head, 0, "ID3")

    fun isMpegSync(b: ByteArray, offset: Int): Boolean {
        if (offset < 0 || b.size < offset + 2) return false
        val b0 = b[offset].toInt() and 0xFF
        val b1 = b[offset + 1].toInt() and 0xFF
        return b0 == 0xFF && (b1 and 0xE0) == 0xE0 && ((b1 shr 1) and 3) != 0 && (b1 and 0x18) != 0x08
    }

    fun synchsafeRead(b: ByteArray, offset: Int): Int {
        var n = 0
        for (i in 0 until 4) {
            val v = b[offset + i].toInt() and 0xFF
            if ((v and 0x80) != 0) throw TagException(TagFailure.BAD_TAG, "a size is not synchsafe")
            n = (n shl 7) or v
        }
        return n
    }

    fun synchsafeWrite(n: Int): ByteArray {
        if (n < 0 || n >= (1 shl 28)) throw TagException(TagFailure.TOO_BIG)
        return byteArrayOf(((n shr 21) and 0x7F).toByte(), ((n shr 14) and 0x7F).toByte(), ((n shr 7) and 0x7F).toByte(), (n and 0x7F).toByte())
    }

    private fun bigEndian(b: ByteArray, offset: Int): Long {
        var n = 0L
        for (i in 0 until 4) n = (n shl 8) or (b[offset + i].toLong() and 0xFF)
        return n
    }

    private fun bigEndianBytes(n: Int): ByteArray =
            byteArrayOf(((n shr 24) and 0xFF).toByte(), ((n shr 16) and 0xFF).toByte(), ((n shr 8) and 0xFF).toByte(), (n and 0xFF).toByte())

    /** The length of the ID3v2 tag at the start of [head] (its header included); throws for a tag that is not edited */
    fun totalLength(head: ByteArray): Int {
        if (head.size < 10 || !isId3(head)) throw TagException(TagFailure.BAD_TAG)
        val version = head[3].toInt() and 0xFF
        if (version != 3 && version != 4) throw TagException(TagFailure.UNSUPPORTED_TAG, "ID3v2.$version")
        val flags = head[5].toInt() and 0xFF
        if ((flags and 0x80) != 0) throw TagException(TagFailure.UNSUPPORTED_TAG, "unsynchronisation")
        if ((flags and 0x40) != 0) throw TagException(TagFailure.UNSUPPORTED_TAG, "extended header")
        if (version == 4 && (flags and 0x10) != 0) throw TagException(TagFailure.UNSUPPORTED_TAG, "footer")
        return 10 + synchsafeRead(head, 6)
    }

    private fun isFrameId(b: ByteArray, offset: Int): Boolean {
        for (i in 0 until 4) {
            val c = b[offset + i].toInt() and 0xFF
            val upper = c >= 0x41 && c <= 0x5A
            val digit = c >= 0x30 && c <= 0x39
            if (!upper && !digit) return false
        }
        return true
    }

    /** The ID3v2 tag at the start of the file, or null when there is none */
    fun parse(storage: TagStorage): Id3Tag? {
        val head = storage.readAt(0, 10)
        if (!isId3(head)) return null
        val total = totalLength(head)
        if (total > MAX_HEAD || total.toLong() > storage.size()) throw TagException(TagFailure.BAD_TAG, "tag size")
        val buf = storage.readAt(0, total)
        if (buf.size < total) throw TagException(TagFailure.READ_FAILED)
        val version = buf[3].toInt() and 0xFF
        val flags = buf[5].toInt() and 0xFF
        val frames = ArrayList<Id3Frame>()
        var pos = 10
        while (pos + 10 <= total) {
            if (buf[pos].toInt() == 0) break
            if (!isFrameId(buf, pos)) throw TagException(TagFailure.BAD_TAG, "frame id")
            val size: Long = if (version == 3) bigEndian(buf, pos + 4) else synchsafeRead(buf, pos + 4).toLong()
            val end = pos.toLong() + 10L + size
            if (end > total) throw TagException(TagFailure.BAD_TAG, "frame size")
            frames.add(Id3Frame(String(buf, pos, 4, Charsets.ISO_8859_1), buf.copyOfRange(pos, end.toInt())))
            pos = end.toInt()
        }
        return Id3Tag(version, flags, total, frames)
    }

    /** A text frame holding [text]: UTF-8 in a 2.4 tag; Latin-1 or else UTF-16 with a byte order mark in a 2.3 tag */
    fun textFrame(frameId: String, text: String, version: Int): ByteArray {
        val body = ByteArrayOutputStream()
        if (version == 4) {
            body.write(3)
            body.write(text.toByteArray(Charsets.UTF_8))
        } else if (text.all { it.code <= 0xFF }) {
            body.write(0)
            body.write(text.toByteArray(Charsets.ISO_8859_1))
        } else {
            body.write(1)
            body.write(0xFF)
            body.write(0xFE)
            body.write(text.toByteArray(Charsets.UTF_16LE))
        }
        val data = body.toByteArray()
        val out = ByteArrayOutputStream(10 + data.size)
        out.write(frameId.toByteArray(Charsets.ISO_8859_1))
        out.write(if (version == 3) bigEndianBytes(data.size) else synchsafeWrite(data.size))
        out.write(0)
        out.write(0)
        out.write(data)
        return out.toByteArray()
    }

    private fun decodeUtf16(data: ByteArray): String {
        if (data.size >= 2) {
            val b0 = data[0].toInt() and 0xFF
            val b1 = data[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return String(data, 2, data.size - 2, Charsets.UTF_16LE)
            if (b0 == 0xFE && b1 == 0xFF) return String(data, 2, data.size - 2, Charsets.UTF_16BE)
        }
        return String(data, Charsets.UTF_16LE)
    }

    /** The text of a text frame body (the first string when there are several) */
    fun decode(body: ByteArray): String {
        if (body.isEmpty()) return ""
        val data = body.copyOfRange(1, body.size)
        val text = when (body[0].toInt() and 0xFF) {
            0 -> String(data, Charsets.ISO_8859_1)
            1 -> decodeUtf16(data)
            2 -> String(data, Charsets.UTF_16BE)
            else -> String(data, Charsets.UTF_8)
        }
        val cut = text.indexOf(Char(0))
        return if (cut >= 0) text.substring(0, cut) else text
    }

    fun readFields(tag: Id3Tag): Map<TagField, String?> {
        val out = HashMap<TagField, String?>()
        for (frame in tag.frames) {
            for ((field, ids) in IDS) {
                if (frame.id in ids && out[field] == null) out[field] = decode(frame.bytes.copyOfRange(10, frame.bytes.size))
            }
        }
        val year = out[TagField.YEAR]
        if (year != null && year.length > 4) out[TagField.YEAR] = year.substring(0, 4)
        return out
    }

    /** The new tag for the changes: replaces the first [HeadPlan.end] bytes of the file (none when the file has no tag yet) */
    fun plan(storage: TagStorage, edit: Map<TagField, String>): HeadPlan {
        val tag = parse(storage)
        val version = tag?.version ?: 3
        val flags = tag?.flags ?: 0
        val oldTotal = tag?.total ?: 0
        var frames: List<Id3Frame> = tag?.frames ?: emptyList()
        for (field in TagField.entries) {
            val value = edit[field] ?: continue
            val ids = IDS.getValue(field)
            frames = frames.filter { it.id !in ids }
            if (value.isNotEmpty()) {
                val id = if (field == TagField.YEAR) (if (version == 3) "TYER" else "TDRC") else ids[0]
                frames = frames + Id3Frame(id, textFrame(id, value, version))
            }
        }
        val body = ByteArrayOutputStream()
        for (frame in frames) body.write(frame.bytes)
        val bodyBytes = body.toByteArray()
        val size = if (oldTotal > 0 && bodyBytes.size <= oldTotal - 10) oldTotal - 10 else bodyBytes.size + PAD_NEW
        val out = ByteArrayOutputStream(10 + size)
        out.write(byteArrayOf(0x49, 0x44, 0x33, version.toByte(), 0, flags.toByte()))
        out.write(synchsafeWrite(size))
        out.write(bodyBytes)
        out.write(ByteArray(size - bodyBytes.size))
        return HeadPlan(0L, oldTotal.toLong(), out.toByteArray())
    }
}
