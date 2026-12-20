package org.videolan.vlc.addons.kodi

import java.io.File
import java.io.IOException

/**
 * The theme colours that follow from the skin of a Kodi add-on, under the names of AddonThemeResolver.KEYS. Only the colours that
 * the skin really shows are there ([colors] can be empty); the resolver takes the rest from the theme of the app, and works out
 * "onPrimary" itself. The colours are solid (no alpha): a see-through colour of the skin is laid over what is behind it.
 */
class KodiTheme(
    val colors: Map<String, Int>,
    /** True when the skin is dark (its text is light), false when it is light, null when that cannot be told (it has no text colours) */
    val dark: Boolean?,
    /** How many skin files were read, and how many were left out (too big, too many, or not readable) */
    val files: Int,
    val skipped: Int
) {
    val isEmpty: Boolean get() = colors.isEmpty()

    companion object {
        const val BACKGROUND = "background"
        const val SURFACE = "surface"
        const val PRIMARY = "primary"
        const val TEXT = "text"
        const val TEXT_SECONDARY = "textSecondary"
        const val DIVIDER = "divider"
        val EMPTY = KodiTheme(emptyMap(), null, 0, 0)
    }
}

/**
 * Reads the colours that the skin files of an add-on use and works out theme colours from them. Nothing of the add-on is run: the
 * files are only searched for colour settings, in a tolerant way (a window file that is not well-formed XML still counts, as
 * one of Otaku's does).
 *
 * Where it looks: every .xml file under resources/skins of the add-on; for an add-on that is itself a skin (it has the
 * extension point xbmc.gui.skin) also its colors folder and the folders that its addon.xml names as skin resolutions.
 *
 * What it counts, element or attribute alike: textcolor (text), focusedcolor and focuscolor (what is highlighted), colordiffuse
 * (the tint of an image; skins paint their panels by tinting a plain white picture). A value is 8 hex digits (AARRGGBB), 6
 * (RRGGBB, solid), a name that the skin defines in a `<color name="x">` entry (the file defaults.xml wins over other files), or one
 * of the CSS names ([KodiColorNames]). Anything else ($VAR[..], $INFO[..], names of the skin that shows the add-on) is ignored.
 *
 * What it makes of it, by the thresholds below:
 *  1. dark or light: the text that is used most (and is solid enough) is light, so the skin is dark; or dark, so it is light.
 *  2. background: the fill that is used most and is dark (light) enough, laid over black (white).
 *  3. text: the solid text colour used most that stands out from the background; textSecondary: the one used most that is
 *     softer than the text and still readable (see-through ones are laid over the background).
 *  4. primary: the highlight colour used most (it must stand out a little from the background).
 *  5. surface: the next fill of the same kind that differs from the background; divider: a faint fill on the side of the text.
 * Ties go to the colour with the smaller value, so the same files always give the same theme, whatever order they were read in.
 */
object KodiThemeParser {
    const val SKIN_FOLDER = "resources/skins"
    const val MAX_FILES = 400
    const val MAX_FILE_BYTES = 2L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 16L * 1024 * 1024
    const val MAX_DEPTH = 6
    /** Different values that are kept per kind (text, highlight, tint) and different names that a skin may define */
    const val MAX_VALUES = 4000
    const val MAX_NAMES = 5000
    /** The skin resolutions that an add-on may name (folder="16x9") and that are read */
    const val MAX_RESOLUTIONS = 16

    /** Text with at least this alpha is solid text; with at least [SOFT_ALPHA] it can still be the softer text */
    const val SOLID_ALPHA = 0xB0
    const val SOFT_ALPHA = 0x40
    /** A background, a surface or a highlight must be at least this solid */
    const val FILL_ALPHA = 0x80
    const val DIVIDER_MIN_ALPHA = 0x10
    const val DIVIDER_MAX_ALPHA = 0x60
    /** The brightness up to which a fill is dark enough for the background of a dark skin, and from which it is light enough for a light one */
    const val DARK_FILL_MAX = 0.10
    const val LIGHT_FILL_MIN = 0.60
    /** The same least contrast as AddonThemeResolver.MIN_CONTRAST: text that stands out less would be dropped there */
    const val MIN_CONTRAST = 3.0
    const val ACCENT_CONTRAST = 1.5
    const val SURFACE_CONTRAST = 1.05

    private val ELEMENT = Regex("<(textcolor|focusedcolor|focuscolor|colordiffuse)>([^<]{0,64})</\\1>", RegexOption.IGNORE_CASE)
    private val ATTRIBUTE = Regex(
        "\\b(textcolor|focusedcolor|focuscolor|colordiffuse)\\s{0,8}=\\s{0,8}(?:\"([^\"<>]{0,64})\"|'([^'<>]{0,64})')",
        RegexOption.IGNORE_CASE
    )
    private val DEFINITION = Regex("<color\\s{1,8}name\\s{0,8}=\\s{0,8}[\"']([^\"'<>]{1,64})[\"'][^>]{0,64}>([^<]{0,16})</color>", RegexOption.IGNORE_CASE)
    private val SKIN_POINT = Regex("point\\s{0,8}=\\s{0,8}[\"']xbmc\\.gui\\.skin[\"']")
    private val RESOLUTION = Regex("<res\\b[^>]{0,400}?\\bfolder\\s{0,8}=\\s{0,8}[\"']([^\"'<>]{1,40})[\"']")
    private val SAFE_FOLDER = Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,39}")

    /** The theme colours of the add-on in [addonDir]. [cancelled] is asked between files; when it says yes the result is empty. */
    fun read(addonDir: File, cancelled: () -> Boolean = { false }): KodiTheme {
        if (!addonDir.isDirectory) return KodiTheme.EMPTY
        val found = ArrayList<Pair<String, File>>()
        for (root in skinRoots(addonDir)) {
            if (cancelled()) return KodiTheme.EMPTY
            collect(addonDir, root, found, cancelled)
        }
        found.sortBy { it.first }
        val tally = Tally()
        var files = 0
        var skipped = 0
        var total = 0L
        for ((path, file) in found) {
            if (cancelled()) return KodiTheme.EMPTY
            if (files >= MAX_FILES) {
                skipped++
                continue
            }
            val length = file.length()
            if (length > MAX_FILE_BYTES || total + length > MAX_TOTAL_BYTES) {
                skipped++
                continue
            }
            val text = readText(file)
            if (text == null) {
                skipped++
                continue
            }
            total += length
            files++
            tally.add(text, File(path).name.equals("defaults.xml", ignoreCase = true))
        }
        return tally.theme(files, skipped)
    }

    /** The theme of some skin files that are already in memory (what [read] does after it has read the files) */
    internal fun fromTexts(texts: List<String>): KodiTheme {
        val tally = Tally()
        for (text in texts) tally.add(text, false)
        return tally.theme(texts.size, 0)
    }

    private fun skinRoots(dir: File): List<File> {
        val roots = ArrayList<File>()
        roots.add(File(dir, SKIN_FOLDER))
        val manifest = File(dir, "addon.xml")
        if (manifest.isFile && manifest.length() <= KodiRules.MAX_ADDON_XML_BYTES) {
            val text = try {
                String(manifest.readBytes(), Charsets.UTF_8)
            } catch (e: IOException) {
                ""
            }
            if (SKIN_POINT.containsMatchIn(text)) {
                roots.add(File(dir, "colors"))
                var taken = 0
                for (match in RESOLUTION.findAll(text)) {
                    val name = match.groupValues[1]
                    if (!SAFE_FOLDER.matches(name)) continue
                    if (taken++ >= MAX_RESOLUTIONS) break
                    roots.add(File(dir, name))
                }
            }
        }
        return roots.distinct()
    }

    /** Adds the .xml files under [root] (not through links, at most [MAX_DEPTH] folders deep) to [found] with their path inside the add-on */
    private fun collect(addonDir: File, root: File, found: MutableList<Pair<String, File>>, cancelled: () -> Boolean) {
        if (!root.isDirectory || KodiStorage.isFolderLink(root)) return
        val stack = ArrayList<Pair<File, Int>>()
        stack.add(root to 0)
        var entries = 0
        while (stack.isNotEmpty()) {
            if (cancelled()) return
            val (dir, depth) = stack.removeAt(stack.size - 1)
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (++entries > KodiStorage.MAX_WALK_ENTRIES) return
                if (child.isDirectory) {
                    if (depth < MAX_DEPTH && !KodiStorage.isFolderLink(child)) stack.add(child to depth + 1)
                } else if (child.name.endsWith(".xml", ignoreCase = true) && child.isFile) {
                    found.add(child.relativeTo(addonDir).path to child)
                }
            }
        }
    }

    private fun readText(file: File): String? = try {
        String(file.readBytes(), Charsets.UTF_8)
    } catch (e: IOException) {
        null
    }

    /** The text without its comments. An opening that is never closed takes the rest of the text with it. Linear in the length. */
    private fun stripComments(text: String): String {
        var start = text.indexOf("<!--")
        if (start < 0) return text
        val out = StringBuilder(text.length)
        var from = 0
        while (start >= 0) {
            out.append(text, from, start)
            val end = text.indexOf("-->", start + 4)
            if (end < 0) return out.toString()
            from = end + 3
            start = text.indexOf("<!--", from)
        }
        out.append(text, from, text.length)
        return out.toString()
    }

    /** What the files say, counted: how often each value is used as text colour, highlight colour and tint, and the names that the skin defines */
    private class Tally {
        val text = HashMap<String, Int>()
        val focus = HashMap<String, Int>()
        val fill = HashMap<String, Int>()
        val names = HashMap<String, Int>()

        fun add(source: String, isDefaults: Boolean) {
            val content = stripComments(source)
            for (match in ELEMENT.findAll(content)) count(match.groupValues[1], match.groupValues[2])
            for (match in ATTRIBUTE.findAll(content)) count(match.groupValues[1], match.groupValues[2].ifEmpty { match.groupValues[3] })
            for (match in DEFINITION.findAll(content)) define(match.groupValues[1], match.groupValues[2], isDefaults)
        }

        private fun count(kind: String, raw: String) {
            val value = raw.trim().lowercase()
            if (value.isEmpty() || value[0] == '$') return
            val map = when (kind.lowercase()) {
                "textcolor" -> text
                "colordiffuse" -> fill
                else -> focus
            }
            val seen = map[value]
            if (seen != null) map[value] = seen + 1 else if (map.size < MAX_VALUES) map[value] = 1
        }

        /** A name of the skin: the first definition counts, except that the file defaults.xml always wins (it is the colour set that a skin starts with) */
        private fun define(rawName: String, rawValue: String, isDefaults: Boolean) {
            val color = KodiColor.parseHex(rawValue) ?: return
            val name = rawName.trim().lowercase()
            if (isDefaults) {
                if (names.containsKey(name) || names.size < MAX_NAMES) names[name] = color
            } else if (!names.containsKey(name) && names.size < MAX_NAMES) {
                names[name] = color
            }
        }

        fun theme(files: Int, skipped: Int): KodiTheme = themeOf(resolve(text), resolve(focus), resolve(fill), files, skipped)

        /** The values as colours, the same colour counted together (a name of the skin first, then hex digits, then a CSS name) */
        private fun resolve(raw: Map<String, Int>): Map<Int, Int> {
            val out = HashMap<Int, Int>()
            for ((value, uses) in raw) {
                val color = names[value] ?: KodiColor.parseHex(value) ?: KodiColorNames.rgb(value)?.let { KodiColor.solid(it) } ?: continue
                out[color] = (out[color] ?: 0) + uses
            }
            return out
        }
    }

    private fun themeOf(text: Map<Int, Int>, focus: Map<Int, Int>, fill: Map<Int, Int>, files: Int, skipped: Int): KodiTheme {
        val colors = LinkedHashMap<String, Int>()
        val main = best(text) { KodiColor.alpha(it) >= SOLID_ALPHA } ?: best(text) { KodiColor.alpha(it) >= SOFT_ALPHA }
        if (main == null) {
            // no text colours: nothing tells dark from light; a highlight colour is still a colour of the skin
            val primary = pick(focus, null) { raw, _ -> KodiColor.alpha(raw) >= FILL_ALPHA }
            if (primary != null) colors[KodiTheme.PRIMARY] = primary
            return KodiTheme(colors, null, files, skipped)
        }
        val dark = KodiColor.luminance(main) >= 0.5
        val base = if (dark) KodiColor.BLACK else KodiColor.WHITE

        val backgroundSource = best(fill) { KodiColor.alpha(it) >= FILL_ALPHA && fits(it, dark) }
        val background = backgroundSource?.let { KodiColor.over(it, base) }
        val ground = background ?: base

        val textColor = pick(text, ground) { raw, flat -> KodiColor.alpha(raw) >= SOLID_ALPHA && readable(flat, ground) }
            ?: pick(text, ground) { _, flat -> readable(flat, ground) }
        val secondary = if (textColor == null) null else {
            val strongest = KodiColor.contrast(textColor, ground)
            pick(text, ground) { _, flat -> readable(flat, ground) && KodiColor.contrast(flat, ground) < strongest }
        }
        val primary = pick(focus, ground) { raw, flat -> KodiColor.alpha(raw) >= FILL_ALPHA && KodiColor.contrast(flat, ground) >= ACCENT_CONTRAST }
        var surface: Int? = null
        var divider: Int? = null
        if (background != null) {
            surface = pick(fill, background) { raw, flat ->
                raw != backgroundSource && KodiColor.alpha(raw) >= FILL_ALPHA && fits(raw, dark) && KodiColor.contrast(flat, background) >= SURFACE_CONTRAST
            }
            divider = pick(fill, background) { raw, _ ->
                KodiColor.alpha(raw) in DIVIDER_MIN_ALPHA..DIVIDER_MAX_ALPHA && onTextSide(raw, dark)
            }
        }
        if (background != null) colors[KodiTheme.BACKGROUND] = background
        if (surface != null) colors[KodiTheme.SURFACE] = surface
        if (primary != null) colors[KodiTheme.PRIMARY] = primary
        if (textColor != null) colors[KodiTheme.TEXT] = textColor
        if (secondary != null) colors[KodiTheme.TEXT_SECONDARY] = secondary
        if (divider != null) colors[KodiTheme.DIVIDER] = divider
        return KodiTheme(colors, dark, files, skipped)
    }

    /** Dark enough for the background of a dark skin, light enough for that of a light one */
    private fun fits(color: Int, dark: Boolean): Boolean {
        val l = KodiColor.luminance(color)
        return if (dark) l <= DARK_FILL_MAX else l >= LIGHT_FILL_MIN
    }

    /** On the side of the text: light for a dark skin, dark for a light one */
    private fun onTextSide(color: Int, dark: Boolean): Boolean {
        val l = KodiColor.luminance(color)
        return if (dark) l >= 0.5 else l <= 0.5
    }

    private fun readable(color: Int, ground: Int): Boolean = KodiColor.contrast(color, ground) >= MIN_CONTRAST

    /** The key of [counts] that is used most among those that [accept] takes; a tie goes to the smaller colour value; null when none is taken */
    private fun best(counts: Map<Int, Int>, accept: (Int) -> Boolean): Int? {
        var winner: Int? = null
        var most = 0
        for ((color, uses) in counts) {
            if (!accept(color)) continue
            if (winner == null || uses > most || (uses == most && unsigned(color) < unsigned(winner))) {
                winner = color
                most = uses
            }
        }
        return winner
    }

    /**
     * Like [best], but the colours are first made solid: laid over [ground] (made solid as they are when there is none), and
     * [accept] gets the colour as it is and as it is then. The winner is given in its solid form.
     */
    private fun pick(counts: Map<Int, Int>, ground: Int?, accept: (raw: Int, solid: Int) -> Boolean): Int? {
        var winner: Int? = null
        var most = 0
        for ((color, uses) in counts) {
            if (!accept(color, flatten(color, ground))) continue
            if (winner == null || uses > most || (uses == most && unsigned(color) < unsigned(winner))) {
                winner = color
                most = uses
            }
        }
        return winner?.let { flatten(it, ground) }
    }

    private fun flatten(color: Int, ground: Int?): Int = if (ground == null) KodiColor.solid(color) else KodiColor.over(color, ground)

    private fun unsigned(color: Int): Long = color.toLong() and 0xFFFFFFFFL
}
