package org.videolan.vlc.tags

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/** What a file holds: its type and the values of the fields (null for a field that is not set) */
class TagReading(val format: TagFormat, val fields: Map<TagField, String?>)

/**
 * Edits the tags of MP3 (ID3v2.3 and 2.4) and FLAC (Vorbis comments) files: title, artist, album, genre and year. Only the fields
 * that are given are touched; the audio data and every other tag stay byte for byte as they were. When the new tags fit in the room
 * of the old ones, only the tag area is overwritten; otherwise the file is first built again in the cache folder and then copied
 * over the original. After the write the tags are read back and compared. The same logic, tested on real files, is in
 * tools/tags_mirror.py of the project notes.
 */
object AudioTagEditor {
    private const val CHUNK = 64 * 1024
    private const val SPACE_MARGIN = 1024L * 1024L

    private val NOT_MP3_AFTER_TAG = listOf("fLaC", "OggS", "RIFF", "wvpk", "MPCK", "MAC ", "FORM")

    /** The kind of file, from what is in it (not from its name) */
    fun detect(storage: TagStorage): TagFormat {
        val head = storage.readAt(0, 16)
        if (Id3v2.isId3(head)) {
            val total = try {
                Id3v2.totalLength(head)
            } catch (e: TagException) {
                // a tag of a rare kind: the file is an MP3 as far as this goes, the edit finds out that it cannot touch the tag
                return if (e.failure == TagFailure.UNSUPPORTED_TAG) TagFormat.MP3 else TagFormat.OTHER
            }
            val after = storage.readAt(total.toLong(), 12)
            if (startsWithAscii(after, 0, "fLaC")) return TagFormat.FLAC
            for (magic in NOT_MP3_AFTER_TAG) if (startsWithAscii(after, 0, magic)) return TagFormat.OTHER
            if (startsWithAscii(after, 4, "ftyp")) return TagFormat.OTHER
            // AAC in ADTS frames starts with 0xFFF and has 00 in the two layer bits, an MP3 never does
            if (after.size >= 2 && (after[0].toInt() and 0xFF) == 0xFF && ((after[1].toInt() and 0xF6) == 0xF0)) return TagFormat.OTHER
            return TagFormat.MP3
        }
        if (startsWithAscii(head, 0, "fLaC")) return TagFormat.FLAC
        if (Id3v2.isMpegSync(head, 0)) return TagFormat.MP3
        return TagFormat.OTHER
    }

    /** The type of the file and the values of its tags; the fields are null for a type that is not edited */
    fun read(storage: TagStorage): TagReading {
        try {
            return when (val format = detect(storage)) {
                TagFormat.MP3 -> {
                    val tag = Id3v2.parse(storage)
                    TagReading(format, if (tag == null) emptyMap() else Id3v2.readFields(tag))
                }
                TagFormat.FLAC -> TagReading(format, Flac.readFields(Flac.parse(storage)))
                TagFormat.OTHER -> TagReading(format, emptyMap())
            }
        } catch (e: RuntimeException) {
            // a damaged file must end in a message, never in a crash
            throw TagException(TagFailure.BAD_TAG, "unexpected " + e.javaClass.simpleName)
        }
    }

    /** Control characters become spaces, the text is trimmed and cut at 255 characters */
    fun clean(value: String): String {
        val sb = StringBuilder(value.length)
        for (c in value) sb.append(if (c.code < 32 || c.code == 127) ' ' else c)
        var text = sb.toString().trim()
        if (text.length > MAX_TEXT) {
            text = text.substring(0, MAX_TEXT)
            // do not leave half of a character that is made of two chars
            if (Character.isHighSurrogate(text[text.length - 1])) text = text.substring(0, text.length - 1)
        }
        return text.trim()
    }

    /** An empty text (the field is removed) or four digits */
    fun isValidYear(value: String): Boolean = value.isEmpty() || (value.length == 4 && value.all { it in '0'..'9' })

    /**
     * Writes the [changes] into the file of [storage]: a text replaces the field, an empty text removes it, a field that is not in
     * the map is left alone. [cacheDir] holds the temporary file when the file has to be written again. Throws [TagException].
     */
    fun edit(storage: TagStorage, changes: Map<TagField, String>, cacheDir: File): TagWrite {
        val cleaned = LinkedHashMap<TagField, String>()
        for ((field, raw) in changes) {
            val value = clean(raw)
            if (field == TagField.YEAR && !isValidYear(value)) throw TagException(TagFailure.BAD_YEAR)
            cleaned[field] = value
        }
        if (cleaned.isEmpty()) return TagWrite.NOTHING
        val plan = try {
            when (detect(storage)) {
                TagFormat.MP3 -> Id3v2.plan(storage, cleaned)
                TagFormat.FLAC -> Flac.plan(storage, cleaned)
                TagFormat.OTHER -> throw TagException(TagFailure.UNSUPPORTED_TYPE)
            }
        } catch (e: IOException) {
            throw TagException(TagFailure.READ_FAILED, e.message ?: "")
        } catch (e: RuntimeException) {
            throw TagException(TagFailure.BAD_TAG, "unexpected " + e.javaClass.simpleName)
        }
        val way = try {
            applyPlan(storage, plan, cacheDir)
        } catch (e: IOException) {
            throw TagException(TagFailure.WRITE_FAILED, e.message ?: "")
        } catch (e: RuntimeException) {
            throw TagException(TagFailure.WRITE_FAILED, "unexpected " + e.javaClass.simpleName)
        }
        val reading = try {
            read(storage)
        } catch (e: IOException) {
            throw TagException(TagFailure.READ_FAILED, e.message ?: "")
        } catch (e: TagException) {
            // the file was written but its tags cannot be read back
            throw TagException(TagFailure.VERIFY_FAILED, e.failure.name)
        }
        for ((field, value) in cleaned) {
            if ((reading.fields[field] ?: "") != value) throw TagException(TagFailure.VERIFY_FAILED, field.name)
        }
        return way
    }

    private fun applyPlan(storage: TagStorage, plan: HeadPlan, cacheDir: File): TagWrite {
        val oldLength = plan.end - plan.start
        if (plan.bytes.size.toLong() == oldLength) {
            storage.writeAt(plan.start, plan.bytes, plan.bytes.size)
            return TagWrite.IN_PLACE
        }
        val total = storage.size()
        val newSize = total - oldLength + plan.bytes.size
        if (cacheDir.usableSpace < newSize + SPACE_MARGIN) throw TagException(TagFailure.NO_SPACE)
        val temp = File.createTempFile("evlc-tags", ".tmp", cacheDir)
        try {
            // 1. the new file, built next to the old one
            BufferedOutputStream(FileOutputStream(temp), CHUNK).use { out ->
                copyRange(storage, 0L, plan.start, out)
                out.write(plan.bytes)
                copyRange(storage, plan.end, total, out)
            }
            if (temp.length() != newSize) throw IOException("the temporary file has the wrong size")
            // 2. over the old one
            FileInputStream(temp).use { input ->
                val buffer = ByteArray(CHUNK)
                var position = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    storage.writeAt(position, buffer, n)
                    position += n
                }
            }
            storage.truncate(newSize)
            return TagWrite.REWRITTEN
        } finally {
            temp.delete()
        }
    }

    private fun copyRange(storage: TagStorage, from: Long, to: Long, out: java.io.OutputStream) {
        var position = from
        while (position < to) {
            val want = minOf(CHUNK.toLong(), to - position).toInt()
            val data = storage.readAt(position, want)
            if (data.isEmpty()) throw IOException("the file ends before its expected end")
            out.write(data)
            position += data.size
        }
    }
}
