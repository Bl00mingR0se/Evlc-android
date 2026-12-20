package org.videolan.vlc.addons.kodi

import java.util.Locale

/**
 * Colour arithmetic for the theme reader. A colour is an Int as Android has it (0xAARRGGBB). Brightness and contrast use the
 * formulas of AddonThemeResolver, so that what the reader prefers is what the resolver accepts afterwards.
 */
object KodiColor {
    const val OPAQUE = 0xFF000000.toInt()
    const val BLACK = 0xFF000000.toInt()
    const val WHITE = 0xFFFFFFFF.toInt()

    /** The alpha part, 0 (see-through) to 255 (solid) */
    fun alpha(color: Int): Int = (color ushr 24) and 0xFF

    /** The same colour, made solid */
    fun solid(color: Int): Int = color or OPAQUE

    /** The brightness of a colour (its alpha does not count), from 0 (black) to 1 (white) */
    fun luminance(color: Int): Double {
        val r = channel((color shr 16) and 0xFF)
        val g = channel((color shr 8) and 0xFF)
        val b = channel(color and 0xFF)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private fun channel(value: Int): Double {
        val c = value / 255.0
        return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
    }

    /** How much two colours stand out from each other: 1 (the same) to 21 (black on white); the alpha of neither counts */
    fun contrast(a: Int, b: Int): Double {
        val l1 = luminance(a)
        val l2 = luminance(b)
        val high = if (l1 > l2) l1 else l2
        val low = if (l1 > l2) l2 else l1
        return (high + 0.05) / (low + 0.05)
    }

    /** [top], with the alpha that it has, laid over [bottom] (which counts as solid): the solid colour that the eye sees */
    fun over(top: Int, bottom: Int): Int {
        val a = alpha(top)
        return OPAQUE or (mix(top, bottom, a, 16) shl 16) or (mix(top, bottom, a, 8) shl 8) or mix(top, bottom, a, 0)
    }

    private fun mix(top: Int, bottom: Int, alpha: Int, shift: Int): Int {
        val t = (top shr shift) and 0xFF
        val b = (bottom shr shift) and 0xFF
        return (t * alpha + b * (255 - alpha) + 127) / 255
    }

    /**
     * A colour as Kodi writes it in a skin: exactly 8 hex digits (AARRGGBB), or 6 (RRGGBB, taken as solid: Kodi itself would read
     * the missing alpha as zero, but someone who writes six digits means the colour). Upper and lower case both do. Null for
     * anything else.
     */
    fun parseHex(text: String): Int? {
        val t = text.trim()
        if (t.length != 6 && t.length != 8) return null
        for (c in t) if (c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F') return null
        val number = java.lang.Long.parseLong(t, 16)
        return if (t.length == 6) (0xFF000000L or number).toInt() else number.toInt()
    }

    /** "#RRGGBB" for a solid colour, "#AARRGGBB" for any other */
    fun format(color: Int): String =
        if (alpha(color) == 255) String.format(Locale.ROOT, "#%06X", color and 0xFFFFFF) else String.format(Locale.ROOT, "#%08X", color)
}
