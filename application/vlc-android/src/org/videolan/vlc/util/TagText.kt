package org.videolan.vlc.util

/**
 * The text of a tag, as libvlc reads it from a file or from a stream (the title that a radio sends while it plays, an Ogg
 * comment), made safe to show and to compare.
 *
 * It is kept here, in the app, and not in the medialibrary package: the release build uses that package as it was
 * published, not the copy of its sources that is in this repository.
 */
object TagText {
    /** The longest tag text that is kept: a title is a line, anything longer is noise that the notification and the lock screen do not need */
    const val MAX_LENGTH = 1000

    /** The longest address of an artwork that is kept */
    const val MAX_URL_LENGTH = 2048

    private val REPLACEMENT = 0xFFFD.toChar()

    /**
     * A control character (a NUL included, it ends a string for native code) becomes a space, half of a surrogate pair that has no
     * other half becomes the replacement character, and the text is cut after [maxLength] characters.
     *
     * @return the clean text, null when [text] is null
     */
    fun clean(text: String?, maxLength: Int = MAX_LENGTH): String? {
        if (text == null) return null
        val limit = minOf(text.length, maxLength)
        val clean = StringBuilder(limit)
        var i = 0
        while (i < limit) {
            val c = text[i]
            if (c.code < 0x20 || (c.code in 0x7F..0x9F)) {
                clean.append(' ')
            } else if (Character.isHighSurrogate(c)) {
                if (i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
                    clean.append(c).append(text[i + 1])
                    i++
                } else {
                    clean.append(REPLACEMENT)
                }
            } else if (Character.isLowSurrogate(c)) {
                clean.append(REPLACEMENT)
            } else {
                clean.append(c)
            }
            i++
        }
        return clean.toString()
    }
}
