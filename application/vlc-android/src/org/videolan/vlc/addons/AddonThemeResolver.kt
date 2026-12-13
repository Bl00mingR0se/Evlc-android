package org.videolan.vlc.addons

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import androidx.core.content.ContextCompat
import org.json.JSONException
import org.json.JSONObject
import org.videolan.vlc.R

/** The colours of a theme pack: the names of [AddonThemeResolver.KEYS] with a colour each (only the ones that the pack sets) */
class AddonTheme(val colors: Map<String, Int>)

/** The colours that the add-on screens are drawn with, after the theme of the app and the theme pack are put together */
class AddonColors(
        val background: Int,
        val surface: Int,
        val primary: Int,
        val onPrimary: Int,
        val text: Int,
        val textSecondary: Int,
        val divider: Int,
)

/**
 * Works out the colours of the add-on screens. They follow the theme of the app (light, dark or black) unless a theme pack is
 * chosen in More > Add-ons; the colours that a pack sets replace the ones of the app one by one. A pack can never make text
 * unreadable: when its text colour does not stand out from its background (contrast below [MIN_CONTRAST]) the pack's text
 * colour is not used. Only the add-on screens are painted this way, the rest of the app keeps its own theme.
 */
object AddonThemeResolver {
    /** The colour names that a theme pack may set (theme.json, "colors") */
    val KEYS = listOf("background", "surface", "primary", "onPrimary", "text", "textSecondary", "divider")

    /** The least contrast (the usual measure, 1 to 21) between the text of a pack and its background */
    const val MIN_CONTRAST = 3.0

    private val COLOR = Regex("^#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$")

    /** "#RRGGBB" or "#AARRGGBB" as a colour, null for anything else */
    fun parseColor(value: String): Int? {
        val match = COLOR.matchEntire(value.trim()) ?: return null
        val hex = match.groupValues[1]
        val number = java.lang.Long.parseLong(hex, 16)
        return if (hex.length == 6) (0xFF000000L or number).toInt() else number.toInt()
    }

    /**
     * The colours of a theme pack from its json ({"colors": {"background": "#101820", ...}}). Null when there is no
     * "colors" object, when a colour is not written as #RRGGBB or #AARRGGBB, or when it names no colour at all.
     */
    fun parseTheme(json: String): AddonTheme? {
        val root = try {
            JSONObject(json)
        } catch (e: JSONException) {
            return null
        }
        val colors = root.optJSONObject("colors") ?: return null
        val result = LinkedHashMap<String, Int>()
        for (key in KEYS) {
            if (!colors.has(key) || colors.isNull(key)) continue
            val text = colors.get(key) as? String ?: return null
            result[key] = parseColor(text) ?: return null
        }
        return if (result.isEmpty()) null else AddonTheme(result)
    }

    /** The brightness of a colour, from 0 (black) to 1 (white), as the contrast measure defines it */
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

    /** How much two colours stand out from each other: 1 (the same) to 21 (black on white) */
    fun contrast(a: Int, b: Int): Double {
        val l1 = luminance(a)
        val l2 = luminance(b)
        val high = if (l1 > l2) l1 else l2
        val low = if (l1 > l2) l2 else l1
        return (high + 0.05) / (low + 0.05)
    }

    /** Black or white, whichever stands out more on [background] */
    fun readableOn(background: Int): Int = if (luminance(background) > 0.179) Color.BLACK else Color.WHITE

    /** [color] when it stands out enough from [background], otherwise null */
    private fun ifReadable(color: Int?, background: Int): Int? =
            if (color != null && contrast(color, background) >= MIN_CONTRAST) color else null

    /** The colour that the theme of [context] gives to [attr]; [fallback] when the theme has none */
    private fun appColor(context: Context, attr: Int, fallback: Int): Int {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(attr, value, true)) return fallback
        return if (value.resourceId != 0) ContextCompat.getColor(context, value.resourceId) else value.data
    }

    /** The colours of the add-on screens for [pack] (null: the theme of the app alone) */
    fun resolve(context: Context, pack: AddonTheme?): AddonColors {
        val set = pack?.colors ?: emptyMap()
        val background = set["background"] ?: appColor(context, R.attr.background_default, Color.WHITE)
        val surface = set["surface"] ?: if (pack != null && set.containsKey("background")) background else appColor(context, R.attr.background_default_darker, background)
        val primary = set["primary"] ?: appColor(context, R.attr.colorPrimary, Color.GRAY)
        val onPrimary = ifReadable(set["onPrimary"], primary) ?: readableOn(primary)
        val appText = appColor(context, R.attr.list_title, readableOn(background))
        val appSecondary = appColor(context, R.attr.list_subtitle, appText)
        // The text of the app belongs to the background of the app: with a background of the pack, the text must be checked again
        val text = ifReadable(set["text"], background) ?: ifReadable(appText, background) ?: readableOn(background)
        val textSecondary = ifReadable(set["textSecondary"], background) ?: ifReadable(appSecondary, background) ?: text
        val divider = set["divider"] ?: ((textSecondary and 0x00FFFFFF) or 0x33000000)
        return AddonColors(background, surface, primary, onPrimary, text, textSecondary, divider)
    }

    /** The colours for the theme pack that is chosen in More > Add-ons (none chosen, or it was removed or turned off: the app theme) */
    fun resolveActive(context: Context): AddonColors = resolve(context, AddonManager.activeTheme(context))
}
