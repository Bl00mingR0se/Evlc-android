package org.videolan.vlc.tags

/** The fields of a music file that the tag editor can change */
enum class TagField { TITLE, ARTIST, ALBUM, GENRE, YEAR }

/** The kinds of file whose tags are read and written by [AudioTagEditor]; everything else is [OTHER] and left alone */
enum class TagFormat { MP3, FLAC, OTHER }

/** How an edit reached the file */
enum class TagWrite {
    /** Nothing had to be written */
    NOTHING,

    /** Only the tag area was overwritten (it had room for the change) */
    IN_PLACE,

    /** The file was written again in full with a bigger tag area */
    REWRITTEN,
}

/** Why a tag edit did not happen; the screen turns each one into a sentence */
enum class TagFailure {
    /** Not an MP3 or a FLAC file */
    UNSUPPORTED_TYPE,

    /** An ID3 tag of a rare kind (version 2.2, unsynchronised, extended header or footer) that is not edited, to keep the file safe */
    UNSUPPORTED_TAG,

    /** The tag area does not hold together (a size that does not fit, a damaged block) */
    BAD_TAG,

    /** The year is not four digits */
    BAD_YEAR,

    /** The result would not fit in a tag */
    TOO_BIG,

    /** The file could not be read */
    READ_FAILED,

    /** Not enough free space to write the file again */
    NO_SPACE,

    /** The file could not be written */
    WRITE_FAILED,

    /** The file was written but the tags do not read back as expected */
    VERIFY_FAILED,

    /** Android did not give the app write access to the file */
    NO_ACCESS,
}

class TagException(val failure: TagFailure, detail: String = "") : Exception(if (detail.isEmpty()) failure.name else failure.name + ": " + detail)

/** The biggest tag area that is read into memory */
internal const val MAX_HEAD = 16 * 1024 * 1024

/** The longest text of a field */
internal const val MAX_TEXT = 255

/** A part of the file that is replaced by [bytes]: the bytes from [start] up to [end] (exclusive) */
internal class HeadPlan(val start: Long, val end: Long, val bytes: ByteArray)

internal fun startsWithAscii(b: ByteArray, offset: Int, text: String): Boolean {
    if (offset < 0 || b.size < offset + text.length) return false
    for (i in text.indices) {
        if ((b[offset + i].toInt() and 0xFF) != text[i].code) return false
    }
    return true
}
