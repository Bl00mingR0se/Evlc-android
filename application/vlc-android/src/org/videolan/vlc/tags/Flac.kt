package org.videolan.vlc.tags

import java.io.ByteArrayOutputStream
import java.util.Locale

/** One metadata block of a FLAC file (the type without the last-block flag, and the body) */
internal class FlacBlock(val type: Int, val body: ByteArray)

/** The metadata blocks of a FLAC file: they fill the file from [start] up to [end] (exclusive), where the audio frames begin */
internal class FlacHead(val start: Long, val end: Long, val blocks: List<FlacBlock>)

/**
 * Reading and writing the tags of FLAC files (the comments of the Vorbis comment block). Every other block (stream info, pictures,
 * seek table, ...) is kept byte for byte; the padding is rebuilt so that an edit fits in the room of the old tag area when it can.
 * A file that starts with an ID3v2 tag (some taggers do that) keeps it.
 */
internal object Flac {
    /** Padding added when the metadata has to grow, so the next edits fit without writing the file again */
    const val PAD_NEW = 4096

    private const val TYPE_STREAMINFO = 0
    private const val TYPE_PADDING = 1
    private const val TYPE_COMMENT = 4

    private val KEYS: Map<TagField, List<String>> = mapOf(
            TagField.TITLE to listOf("TITLE"),
            TagField.ARTIST to listOf("ARTIST"),
            TagField.ALBUM to listOf("ALBUM"),
            TagField.GENRE to listOf("GENRE"),
            TagField.YEAR to listOf("DATE", "YEAR"),
    )

    fun parse(storage: TagStorage): FlacHead {
        val head = storage.readAt(0, 10)
        val prefix = if (Id3v2.isId3(head)) Id3v2.totalLength(head).toLong() else 0L
        if (!startsWithAscii(storage.readAt(prefix, 4), 0, "fLaC")) throw TagException(TagFailure.BAD_TAG, "no fLaC marker")
        val size = storage.size()
        val start = prefix + 4
        var pos = start
        val blocks = ArrayList<FlacBlock>()
        while (true) {
            val h = storage.readAt(pos, 4)
            if (h.size < 4) throw TagException(TagFailure.BAD_TAG, "the blocks end too early")
            val last = (h[0].toInt() and 0x80) != 0
            val type = h[0].toInt() and 0x7F
            val length = ((h[1].toInt() and 0xFF) shl 16) or ((h[2].toInt() and 0xFF) shl 8) or (h[3].toInt() and 0xFF)
            if (type == 127 || pos + 4 + length > size || (pos + 4 + length - start) > MAX_HEAD) throw TagException(TagFailure.BAD_TAG, "block")
            val body = storage.readAt(pos + 4, length)
            if (body.size < length) throw TagException(TagFailure.READ_FAILED)
            blocks.add(FlacBlock(type, body))
            pos += 4L + length
            if (last) break
        }
        if (blocks[0].type != TYPE_STREAMINFO) throw TagException(TagFailure.BAD_TAG, "no stream info")
        return FlacHead(start, pos, blocks)
    }

    private fun littleEndian(b: ByteArray, offset: Int): Long {
        var n = 0L
        for (i in 3 downTo 0) n = (n shl 8) or (b[offset + i].toLong() and 0xFF)
        return n
    }

    private fun littleEndianBytes(n: Int): ByteArray =
            byteArrayOf((n and 0xFF).toByte(), ((n shr 8) and 0xFF).toByte(), ((n shr 16) and 0xFF).toByte(), ((n shr 24) and 0xFF).toByte())

    private class Comments(val vendor: ByteArray, val list: List<ByteArray>)

    private fun parseComments(body: ByteArray): Comments {
        if (body.size < 8) throw TagException(TagFailure.BAD_TAG, "comment block")
        val vendorLength = littleEndian(body, 0)
        if (4L + vendorLength + 4L > body.size) throw TagException(TagFailure.BAD_TAG, "vendor")
        val vendor = body.copyOfRange(4, 4 + vendorLength.toInt())
        var pos = 4 + vendorLength.toInt()
        val count = littleEndian(body, pos)
        pos += 4
        val list = ArrayList<ByteArray>()
        var i = 0L
        while (i < count) {
            if (pos + 4 > body.size) throw TagException(TagFailure.BAD_TAG, "comment")
            val n = littleEndian(body, pos)
            if (pos.toLong() + 4L + n > body.size) throw TagException(TagFailure.BAD_TAG, "comment length")
            list.add(body.copyOfRange(pos + 4, pos + 4 + n.toInt()))
            pos += 4 + n.toInt()
            i++
        }
        return Comments(vendor, list)
    }

    private fun buildComments(vendor: ByteArray, list: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(littleEndianBytes(vendor.size))
        out.write(vendor)
        out.write(littleEndianBytes(list.size))
        for (c in list) {
            out.write(littleEndianBytes(c.size))
            out.write(c)
        }
        return out.toByteArray()
    }

    /** The name of a comment ("TITLE" of "title=Song"), in capitals */
    private fun commentKey(c: ByteArray): String {
        var end = c.indexOf('='.code.toByte())
        if (end < 0) end = c.size
        return String(c, 0, end, Charsets.ISO_8859_1).uppercase(Locale.ENGLISH)
    }

    private fun comment(key: String, value: String): ByteArray = (key + "=" + value).toByteArray(Charsets.UTF_8)

    fun readFields(head: FlacHead): Map<TagField, String?> {
        val out = HashMap<TagField, String?>()
        for (block in head.blocks) {
            if (block.type != TYPE_COMMENT) continue
            for (c in parseComments(block.body).list) {
                val key = commentKey(c)
                val eq = c.indexOf('='.code.toByte())
                if (eq < 0) continue
                for ((field, keys) in KEYS) {
                    if (key in keys && out[field] == null) out[field] = String(c, eq + 1, c.size - eq - 1, Charsets.UTF_8)
                }
            }
        }
        val year = out[TagField.YEAR]
        if (year != null && year.length > 4) out[TagField.YEAR] = year.substring(0, 4)
        return out
    }

    /** The new metadata blocks for the changes: replace the bytes from [HeadPlan.start] up to [HeadPlan.end] of the file */
    fun plan(storage: TagStorage, edit: Map<TagField, String>): HeadPlan {
        val head = parse(storage)
        val oldLength = head.end - head.start
        val kept = ArrayList<FlacBlock>()
        var seenComment = false
        for (block in head.blocks) {
            if (block.type == TYPE_PADDING) continue
            if (block.type == TYPE_COMMENT) {
                if (seenComment) continue
                seenComment = true
                val parsed = parseComments(block.body)
                var list: List<ByteArray> = parsed.list
                for (field in TagField.entries) {
                    val value = edit[field] ?: continue
                    val keys = KEYS.getValue(field)
                    list = list.filter { commentKey(it) !in keys }
                    if (value.isNotEmpty()) list = list + comment(keys[0], value)
                }
                val body = buildComments(parsed.vendor, list)
                if (body.size >= (1 shl 24)) throw TagException(TagFailure.TOO_BIG)
                kept.add(FlacBlock(TYPE_COMMENT, body))
            } else {
                kept.add(block)
            }
        }
        if (!seenComment) {
            val list = ArrayList<ByteArray>()
            for (field in TagField.entries) {
                val value = edit[field] ?: continue
                if (value.isNotEmpty()) list.add(comment(KEYS.getValue(field)[0], value))
            }
            kept.add(1, FlacBlock(TYPE_COMMENT, buildComments("E-VLC".toByteArray(Charsets.UTF_8), list)))
        }
        var core = 0L
        for (block in kept) core += 4L + block.body.size
        // no padding block when the blocks fill the old room exactly; a padding block when there is room for its header; else a
        // new, bigger padding (also for a gap of 1 to 3 bytes, which cannot hold a block header)
        val pad: Int = when {
            core == oldLength -> -1
            core + 4 <= oldLength -> (oldLength - core - 4).toInt()
            else -> PAD_NEW
        }
        val all = ArrayList<FlacBlock>(kept)
        if (pad >= 0) all.add(FlacBlock(TYPE_PADDING, ByteArray(pad)))
        val out = ByteArrayOutputStream()
        for ((i, block) in all.withIndex()) {
            val lastFlag = if (i == all.size - 1) 0x80 else 0
            out.write(lastFlag or block.type)
            out.write((block.body.size shr 16) and 0xFF)
            out.write((block.body.size shr 8) and 0xFF)
            out.write(block.body.size and 0xFF)
            out.write(block.body)
        }
        return HeadPlan(head.start, head.end, out.toByteArray())
    }
}
