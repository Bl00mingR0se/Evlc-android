
package org.videolan.vlc.addons.engine

import java.util.Locale

/*
 * EVLC: add-on engine, the plain-data messages (the "IR", version 1) that the add-on worker sends to the app, and their validator.
 * The worker runs the add-on's Python, which is dynamic and untrusted; everything that crosses back is JSON text that is read
 * strictly ([StrictJson]), checked field by field here, and turned into the immutable types below. Nothing from the worker is ever
 * used as code, as a file name, or as an address without passing these checks. Wrong parts of a listing are dropped with a note
 * for the add-on's activity log; a message whose shape is wrong is rejected as a whole.
 */

/** EVLC: add-on engine, things the screen must ask the person about before it goes on. */
enum class IrFlag {
    /** the stream to play is on this phone or the home network (not on the public internet) */
    LAN_PLAYBACK
}

sealed class IrMessage

data class IrInfo(
    val title: String? = null,
    val plot: String? = null,
    val year: Int? = null,
    val durationSeconds: Int? = null,
    val genre: String? = null,
    val mediaType: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val rating: Double? = null,
    val premiered: String? = null,
    val showTitle: String? = null
) {
    companion object {
        val EMPTY = IrInfo()
    }
}

data class IrContextEntry(val label: String, val path: String)

data class IrItem(
    val label: String,
    val label2: String,
    val path: String,
    val isFolder: Boolean,
    val isPlayable: Boolean,
    val art: Map<String, String>,
    val info: IrInfo,
    val contextMenu: List<IrContextEntry>,
    val properties: Map<String, String>
)

data class IrListing(
    val content: String,
    val sortMethods: List<String>,
    val succeeded: Boolean,
    val cacheToDisc: Boolean,
    val items: List<IrItem>,
    val flags: Set<IrFlag>
) : IrMessage()

data class IrResolve(
    val succeeded: Boolean,
    val url: String?,
    val headers: Map<String, String>,
    val subtitles: List<String>,
    val title: String?,
    val message: String,
    val flags: Set<IrFlag>
) : IrMessage()

data class IrError(val message: String, val detail: String) : IrMessage()

data class IrDialog(
    val type: String,
    val heading: String,
    val text: String,
    val options: List<String>,
    val defaultValue: String,
    val hidden: Boolean,
    val inputType: String
) : IrMessage()

/** EVLC: add-on engine, one line the add-on wrote with xbmc.log (for the activity log of the add-on). */
data class IrLogLine(val level: Int, val text: String)

/** EVLC: add-on engine, the answer of the engine to one run: the checked message and the lines of the add-on's log. */
data class IrRun(val result: IrResult, val log: List<IrLogLine>)

/**
 * EVLC: add-on engine, something the running add-on asks EVLC to do (a "host call"): show a dialog, a progress bar, keep a setting...
 * Everything in it has been checked; the engine can be made to send anything, so nothing from it is used without these checks.
 */
sealed class IrHostCall {
    abstract val addon: String
}

data class IrHostDialog(override val addon: String, val dialog: IrDialog) : IrHostCall()

data class IrHostProgress(override val addon: String, val action: String, val heading: String, val percent: Int, val text: String) : IrHostCall()

data class IrHostSetting(override val addon: String, val key: String, val value: String) : IrHostCall()

data class IrHostOpenSettings(override val addon: String) : IrHostCall()

data class IrHostBuiltin(override val addon: String, val name: String, val arg: String) : IrHostCall()

/** EVLC: add-on engine, one item of a list in a window that an add-on draws itself. */
data class IrWindowItem(val label: String, val label2: String, val props: Map<String, String>)

/**
 * EVLC: add-on engine, one control of a window that an add-on draws itself, as the app shows it. [type] is label, textbox, button, toggle,
 * progress or list; only the fields that belong to the type are filled.
 */
data class IrWindowControl(
    val id: Int,
    val type: String,
    val label: String,
    val label2: String,
    val text: String,
    val percent: Int,
    val on: Boolean,
    val position: Int,
    val items: List<IrWindowItem>
)

/** EVLC: add-on engine, what a window of an add-on holds. EVLC does not draw Kodi skins: the app shows this in a plain dialog. */
data class IrWindowState(val title: String, val props: Map<String, String>, val controls: List<IrWindowControl>, val focus: Int)

/**
 * EVLC: add-on engine, the window calls of a running add-on: open (the window is shown), state (it changed), sync (what changed goes over
 * and the app answers with what the person did, after at most [wait] milliseconds) and close.
 */
data class IrHostWindow(override val addon: String, val action: String, val window: Int, val wait: Int, val state: IrWindowState?) : IrHostCall()

sealed class IrHostResult {
    data class Ok(val call: IrHostCall, val notes: List<String>) : IrHostResult()

    data class Rejected(val reason: String) : IrHostResult()
}

sealed class IrResult {
    /** a valid message and what was dropped or cut on the way (for the activity log) */
    data class Ok(val message: IrMessage, val notes: List<String>) : IrResult()

    /** nothing from the message may be used */
    data class Rejected(val reason: String) : IrResult()
}

/** EVLC: add-on engine, cleans text that will be shown to the person. Removes what can fake or hide text (controls, bidi overrides, invisible spaces). */
object IrText {
    fun clean(s: String, max: Int, multiline: Boolean = false): String {
        val sb = StringBuilder()
        var i = 0
        var kept = 0
        while (i < s.length && kept < max) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            if (cp in 0xD800..0xDFFF) continue
            val out = when {
                cp == 0x0A || cp == 0x09 -> if (multiline) cp else 0x20
                cp == 0x0D -> if (multiline) -1 else 0x20
                cp < 0x20 || cp in 0x7F..0x9F -> -1
                cp in 0x202A..0x202E || cp in 0x2066..0x2069 -> -1
                cp == 0x200B || cp == 0x2060 || cp == 0xFEFF || cp == 0x00AD || cp == 0xFFFE || cp == 0xFFFF -> -1
                else -> cp
            }
            if (out >= 0) {
                sb.appendCodePoint(out)
                kept++
            }
        }
        return sb.toString().trim()
    }
}

object AddonIr {
    const val VERSION = 1L
    const val MAX_ITEMS = 2000
    const val MAX_CONTEXT = 20
    const val MAX_PROPS = 32
    const val MAX_HEADERS = 32
    const val MAX_SUBTITLES = 20
    const val MAX_ART = 10
    const val MAX_DIALOG_OPTIONS = 500

    internal val CONTENT_TYPES = setOf("files", "songs", "artists", "albums", "movies", "tvshows", "seasons", "episodes", "musicvideos", "videos", "images", "games")
    internal val SORT_METHODS = setOf("none", "label", "label_ignore_the", "date", "size", "file", "title", "title_ignore_the", "year", "duration", "episode", "genre", "rating", "playlist_order", "unsorted", "video_title", "video_year", "video_rating", "video_runtime", "video_sort_title")
    internal val MEDIA_TYPES = setOf("video", "movie", "tvshow", "season", "episode", "musicvideo", "music", "song", "album", "artist", "set", "none")
    internal val ART_KEYS = setOf("thumb", "poster", "fanart", "banner", "clearlogo", "clearart", "icon", "landscape", "discart", "keyart")
    internal val DIALOG_TYPES = setOf("ok", "yesno", "select", "multiselect", "input", "notification", "progress")
    internal val INPUT_TYPES = setOf("alphanum", "numeric", "date", "time", "ip", "password")
    internal val FORBIDDEN_HEADERS = setOf("host", "content-length", "transfer-encoding", "connection", "upgrade", "proxy-authorization", "te", "trailer", "expect")
    private val HEADER_NAME = Regex("[A-Za-z0-9-]{1,64}")
    private val PROP_NAME = Regex("[A-Za-z0-9_.:-]{1,64}")
    private val DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
    private val ADDON_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val SETTING_KEY = Regex("[A-Za-z0-9_.:-]{1,128}")
    private val BUILTIN_NAME = Regex("[a-z][a-z0-9.]{0,63}")
    internal val PROGRESS_ACTIONS = setOf("create", "update", "close")
    internal val WINDOW_ACTIONS = setOf("open", "state", "sync", "close")
    internal val WINDOW_CONTROL_TYPES = setOf("label", "textbox", "button", "toggle", "progress", "list")
    const val MAX_WINDOW_CONTROLS = 48
    const val MAX_WINDOW_ITEMS = 300
    const val MAX_WINDOW_PROPS = 24
    const val MAX_WINDOW_ITEM_PROPS = 10
    const val MAX_WINDOW_WAIT_MS = 1000
    const val MAX_LOG_LINES = 200

    /** The one entry point: bytes from the worker in, a checked message (or a rejection) out. Never throws. */
    fun parse(bytes: ByteArray): IrResult {
        val tree = try {
            StrictJson.parse(bytes)
        } catch (e: StrictJsonException) {
            return IrResult.Rejected("not valid JSON: ${e.message}")
        }
        return validate(tree)
    }

    internal fun validate(tree: Any?): IrResult {
        val v = Validator()
        return try {
            val m = v.obj(tree, "message")
            val version = m["v"]
            if (version != VERSION) throw IrProblem("message version $version is not supported (this app reads version $VERSION)")
            val kind = m["kind"] as? String ?: throw IrProblem("'kind' is missing")
            val message: IrMessage = when (kind) {
                "listing" -> v.listing(m)
                "resolve" -> v.resolve(m)
                "error" -> v.error(m)
                "dialog" -> v.dialog(m)
                else -> throw IrProblem("unknown kind '${IrText.clean(kind, 32)}'")
            }
            IrResult.Ok(message, v.notes)
        } catch (e: IrProblem) {
            IrResult.Rejected(e.message ?: "invalid message")
        }
    }

    /** The answer of the engine to one run: {"ir": <message>, "log": [[level, text], ...]}. Never throws. */
    fun parseRun(bytes: ByteArray): IrRun {
        val tree = try {
            StrictJson.parse(bytes)
        } catch (e: StrictJsonException) {
            return IrRun(IrResult.Rejected("not valid JSON: ${e.message}"), emptyList())
        }
        val m = tree as? Map<*, *> ?: return IrRun(IrResult.Rejected("the answer of the engine is not an object"), emptyList())
        val log = ArrayList<IrLogLine>()
        for (e in (m["log"] as? List<*> ?: emptyList<Any?>()).take(MAX_LOG_LINES)) {
            val pair = e as? List<*> ?: continue
            if (pair.size != 2) continue
            val level = (pair[0] as? Number)?.toInt() ?: continue
            val text = pair[1] as? String ?: continue
            log.add(IrLogLine(level.coerceIn(0, 6), IrText.clean(text, 500)))
        }
        return IrRun(validate(m["ir"]), log)
    }

    /** One question of the running add-on to EVLC. [op] and [args] come from the engine and are untrusted. Never throws. */
    fun parseHostCall(op: String, args: ByteArray): IrHostResult {
        val tree = try {
            StrictJson.parse(args)
        } catch (e: StrictJsonException) {
            return IrHostResult.Rejected("not valid JSON: ${e.message}")
        }
        val v = Validator()
        return try {
            IrHostResult.Ok(v.hostCall(op, v.obj(tree, "arguments")), v.notes)
        } catch (e: IrProblem) {
            IrHostResult.Rejected(e.message ?: "invalid call")
        }
    }

    private class Validator {
        val notes = ArrayList<String>()
        private var lan = false

        fun note(s: String) {
            if (notes.size < 40) notes.add(s) else if (notes.size == 40) notes.add("(more notes left out)")
        }

        @Suppress("UNCHECKED_CAST")
        fun obj(v: Any?, what: String): Map<String, Any?> = v as? Map<String, Any?> ?: throw IrProblem("$what must be an object")

        @Suppress("UNCHECKED_CAST")
        fun list(v: Any?, what: String): List<Any?> = v as? List<Any?> ?: throw IrProblem("$what must be a list")

        private fun <T> lenient(what: String, block: () -> T?): T? =
            try { block() } catch (e: IrProblem) { note("$what: ${e.message}"); null }

        private fun unknownFields(m: Map<String, Any?>, known: Set<String>, what: String) {
            val extra = m.keys.filter { it !in known }
            if (extra.isNotEmpty()) note("$what: unknown fields ignored (${extra.take(5).joinToString { IrText.clean(it, 32) }})")
        }

        fun text(m: Map<String, Any?>, key: String, max: Int, required: Boolean = false, multiline: Boolean = false): String? {
            val v = m[key]
            if (v == null) {
                if (required) throw IrProblem("'$key' is missing")
                return null
            }
            if (v !is String) throw IrProblem("'$key' must be text")
            if (v.length > max) note("'$key' cut to $max characters")
            return IrText.clean(v, max, multiline)
        }

        fun bool(m: Map<String, Any?>, key: String, default: Boolean): Boolean {
            val v = m[key] ?: return default
            return v as? Boolean ?: throw IrProblem("'$key' must be true or false")
        }

        fun whole(m: Map<String, Any?>, key: String, min: Long, max: Long): Int? {
            val v = m[key] ?: return null
            val n: Long = when (v) {
                is Long -> v
                is Double -> { if (v != Math.rint(v)) throw IrProblem("'$key' must be a whole number"); v.toLong() }
                else -> throw IrProblem("'$key' must be a number")
            }
            if (n < min || n > max) throw IrProblem("'$key' is out of range")
            return n.toInt()
        }

        fun decimal(m: Map<String, Any?>, key: String, min: Double, max: Double): Double? {
            val v = m[key] ?: return null
            val d = when (v) {
                is Long -> v.toDouble()
                is Double -> v
                else -> throw IrProblem("'$key' must be a number")
            }
            if (d < min || d > max) throw IrProblem("'$key' is out of range")
            return d
        }

        private fun info(v: Any?): IrInfo {
            if (v == null) return IrInfo.EMPTY
            val m = obj(v, "info")
            return IrInfo(
                title = lenient("info.title") { text(m, "title", 512) },
                plot = lenient("info.plot") { text(m, "plot", 8000, multiline = true) },
                year = lenient("info.year") { whole(m, "year", 0, 3000) },
                durationSeconds = lenient("info.duration") { whole(m, "duration", 0, 7L * 86400) },
                genre = lenient("info.genre") { text(m, "genre", 256) },
                mediaType = lenient("info.mediatype") {
                    text(m, "mediatype", 16)?.lowercase(Locale.ROOT)?.also { if (it !in MEDIA_TYPES) throw IrProblem("unknown media type") }
                },
                season = lenient("info.season") { whole(m, "season", 0, 10_000) },
                episode = lenient("info.episode") { whole(m, "episode", 0, 100_000) },
                rating = lenient("info.rating") { decimal(m, "rating", 0.0, 10.0) },
                premiered = lenient("info.premiered") {
                    text(m, "premiered", 10)?.also { if (!DATE.matches(it)) throw IrProblem("date must be YYYY-MM-DD") }
                },
                showTitle = lenient("info.showtitle") { text(m, "showtitle", 512) }
            )
        }

        private fun art(v: Any?): Map<String, String> {
            if (v == null) return emptyMap()
            val m = obj(v, "art")
            val out = LinkedHashMap<String, String>()
            for ((k, raw) in m) {
                if (out.size >= MAX_ART) { note("art cut to $MAX_ART pictures"); break }
                if (k !in ART_KEYS) { note("art '${IrText.clean(k, 24)}' ignored (unknown kind)"); continue }
                if (raw !is String) { note("art '$k' is not text"); continue }
                try {
                    val u = IrUrl.check(raw, setOf("http", "https", "addon"), 4096)
                    val cls = u.hostClass
                    if (cls != null && !cls.isPublic) throw IrProblem("picture on a non-public host ($cls)")
                    out[k] = u.text
                } catch (e: IrProblem) {
                    note("art '$k' dropped: ${e.message}")
                }
            }
            return out
        }

        private fun context(v: Any?): List<IrContextEntry> {
            if (v == null) return emptyList()
            val out = ArrayList<IrContextEntry>()
            for ((i, e) in list(v, "context").withIndex()) {
                if (out.size >= MAX_CONTEXT) { note("context menu cut to $MAX_CONTEXT entries"); break }
                try {
                    val m = obj(e, "context entry")
                    val label = text(m, "label", 128, required = true)!!
                    if (label.isEmpty()) throw IrProblem("empty label")
                    val p = m["path"] as? String ?: throw IrProblem("'path' is missing")
                    out.add(IrContextEntry(label, IrUrl.check(p, setOf("plugin"), 4096).text))
                } catch (ex: IrProblem) {
                    note("context entry $i dropped: ${ex.message}")
                }
            }
            return out
        }

        private fun props(v: Any?): Map<String, String> {
            if (v == null) return emptyMap()
            val m = obj(v, "props")
            val out = LinkedHashMap<String, String>()
            for ((k, raw) in m) {
                if (out.size >= MAX_PROPS) { note("properties cut to $MAX_PROPS"); break }
                if (!PROP_NAME.matches(k)) { note("property dropped: bad name"); continue }
                if (raw !is String) { note("property '$k' dropped: not text"); continue }
                out[k] = IrText.clean(raw, 1024)
            }
            return out
        }

        private fun item(v: Any?): IrItem {
            val m = obj(v, "item")
            val label = text(m, "label", 512, required = true)!!
            if (label.isEmpty()) throw IrProblem("empty label")
            val folder = bool(m, "folder", false)
            val playable = bool(m, "playable", false)
            if (folder && playable) throw IrProblem("both a folder and playable")
            val raw = m["path"] as? String ?: throw IrProblem("'path' is missing")
            val path = IrUrl.check(raw, if (folder) setOf("plugin") else setOf("plugin", "http", "https"), 4096)
            val cls = path.hostClass
            if (playable && cls != null && !cls.isPublic) lan = true
            return IrItem(
                label = label,
                label2 = lenient("label2") { text(m, "label2", 512) } ?: "",
                path = path.text,
                isFolder = folder,
                isPlayable = playable,
                art = art(m["art"]),
                info = info(m["info"]),
                contextMenu = context(m["context"]),
                properties = props(m["props"])
            )
        }

        fun listing(m: Map<String, Any?>): IrListing {
            unknownFields(m, setOf("v", "kind", "content", "sort", "succeeded", "cache", "items"), "listing")
            val content = lenient("content") { text(m, "content", 32)?.lowercase(Locale.ROOT) }?.takeIf { it in CONTENT_TYPES } ?: "files"
            val sort = ArrayList<String>()
            lenient("sort") {
                val l = list(m["sort"] ?: emptyList<Any?>(), "sort")
                for (s in l.take(32)) if (s is String && s.lowercase(Locale.ROOT) in SORT_METHODS) sort.add(s.lowercase(Locale.ROOT))
                null
            }
            val raw = list(m["items"], "items")
            if (raw.size > MAX_ITEMS) note("listing cut to the first $MAX_ITEMS of ${raw.size} items")
            val items = ArrayList<IrItem>()
            var dropped = 0
            for ((i, e) in raw.take(MAX_ITEMS).withIndex()) {
                try {
                    items.add(item(e))
                } catch (ex: IrProblem) {
                    dropped++
                    note("item $i dropped: ${ex.message}")
                }
            }
            return IrListing(content, sort, bool(m, "succeeded", true), bool(m, "cache", false), items, if (lan) setOf(IrFlag.LAN_PLAYBACK) else emptySet())
        }

        private fun headers(v: Any?): Map<String, String> {
            if (v == null) return emptyMap()
            val m = obj(v, "headers")
            val out = LinkedHashMap<String, String>()
            val seen = HashSet<String>()
            for ((k, raw) in m) {
                if (out.size >= MAX_HEADERS) { note("headers cut to $MAX_HEADERS"); break }
                if (!HEADER_NAME.matches(k)) { note("header dropped: bad name"); continue }
                val low = k.lowercase(Locale.ROOT)
                if (low in FORBIDDEN_HEADERS) { note("header '$k' dropped (not allowed)"); continue }
                if (!seen.add(low)) { note("header '$k' dropped (twice)"); continue }
                if (raw !is String || raw.length > 4096 || raw.any { (it < ' ' && it != '\t') || it == '\u007F' }) { note("header '$k' dropped: bad value"); continue }
                out[k] = raw
            }
            return out
        }

        private fun subtitles(v: Any?): List<String> {
            if (v == null) return emptyList()
            val out = ArrayList<String>()
            for ((i, e) in list(v, "subtitles").withIndex()) {
                if (out.size >= MAX_SUBTITLES) { note("subtitles cut to $MAX_SUBTITLES"); break }
                try {
                    val u = IrUrl.check(e as? String ?: throw IrProblem("not text"), setOf("http", "https", "addon"), 4096)
                    val cls = u.hostClass
                    if (cls != null && !cls.isPublic) throw IrProblem("subtitles on a non-public host ($cls)")
                    out.add(u.text)
                } catch (ex: IrProblem) {
                    note("subtitle $i dropped: ${ex.message}")
                }
            }
            return out
        }

        fun resolve(m: Map<String, Any?>): IrResolve {
            unknownFields(m, setOf("v", "kind", "succeeded", "url", "headers", "subtitles", "title", "message"), "resolve")
            if (!bool(m, "succeeded", true)) {
                val msg = lenient("message") { text(m, "message", 1024) } ?: ""
                return IrResolve(false, null, emptyMap(), emptyList(), null, msg, emptySet())
            }
            val raw = m["url"] as? String ?: throw IrProblem("'url' is missing")
            val u = IrUrl.check(raw, setOf("http", "https", "rtsp", "rtmp"), 8192)
            val cls = u.hostClass
            val flags = if (cls != null && !cls.isPublic) setOf(IrFlag.LAN_PLAYBACK) else emptySet()
            return IrResolve(true, u.text, headers(m["headers"]), subtitles(m["subtitles"]), lenient("title") { text(m, "title", 512) }, "", flags)
        }

        fun error(m: Map<String, Any?>): IrError {
            unknownFields(m, setOf("v", "kind", "message", "detail"), "error")
            return IrError(
                lenient("message") { text(m, "message", 1024) }?.ifEmpty { null } ?: "The add-on reported an error.",
                lenient("detail") { text(m, "detail", 8000, multiline = true) } ?: ""
            )
        }

        fun dialog(m: Map<String, Any?>): IrDialog {
            unknownFields(m, setOf("v", "kind", "type", "heading", "text", "options", "default", "hidden", "inputType"), "dialog")
            val type = text(m, "type", 16, required = true)!!.lowercase(Locale.ROOT)
            if (type !in DIALOG_TYPES) throw IrProblem("unknown dialog type '$type'")
            val options = ArrayList<String>()
            lenient("options") {
                val l = list(m["options"] ?: emptyList<Any?>(), "options")
                if (l.size > MAX_DIALOG_OPTIONS) note("options cut to $MAX_DIALOG_OPTIONS")
                for (o in l.take(MAX_DIALOG_OPTIONS)) options.add(IrText.clean(o as? String ?: throw IrProblem("an option is not text"), 512))
                null
            }
            val inputType = lenient("inputType") { text(m, "inputType", 16)?.lowercase(Locale.ROOT) }?.takeIf { it in INPUT_TYPES } ?: "alphanum"
            return IrDialog(
                type = type,
                heading = lenient("heading") { text(m, "heading", 256) } ?: "",
                text = lenient("text") { text(m, "text", 4096, multiline = true) } ?: "",
                options = options,
                defaultValue = lenient("default") { text(m, "default", 1024) } ?: "",
                hidden = bool(m, "hidden", false),
                inputType = inputType
            )
        }

        private fun windowItem(v: Any?): IrWindowItem {
            val m = obj(v, "item")
            unknownFields(m, setOf("label", "label2", "props"), "list item")
            val props = LinkedHashMap<String, String>()
            lenient("props") {
                for ((k, raw) in obj(m["props"] ?: emptyMap<String, Any?>(), "props")) {
                    if (props.size >= MAX_WINDOW_ITEM_PROPS) { note("item properties cut to $MAX_WINDOW_ITEM_PROPS"); break }
                    if (raw !is String) { note("item property dropped: not text"); continue }
                    val key = IrText.clean(k, 40)
                    if (key.isNotEmpty()) props[key] = IrText.clean(raw, 80)
                }
                null
            }
            return IrWindowItem(lenient("label") { text(m, "label", 512) } ?: "", lenient("label2") { text(m, "label2", 512) } ?: "", props)
        }

        private fun windowControl(v: Any?): IrWindowControl {
            val m = obj(v, "control")
            unknownFields(m, setOf("id", "type", "label", "label2", "text", "percent", "on", "position", "items"), "control")
            val id = whole(m, "id", 0, 2_000_000_000L) ?: throw IrProblem("'id' is missing")
            val type = text(m, "type", 16, required = true)!!
            if (type !in WINDOW_CONTROL_TYPES) throw IrProblem("unknown control type")
            val items = ArrayList<IrWindowItem>()
            lenient("items") {
                for (i in list(m["items"] ?: emptyList<Any?>(), "items")) {
                    if (items.size >= MAX_WINDOW_ITEMS) { note("list items cut to $MAX_WINDOW_ITEMS"); break }
                    try { items.add(windowItem(i)) } catch (e: IrProblem) { note("list item dropped: ${e.message}") }
                }
                null
            }
            val position = lenient("position") { whole(m, "position", -1, 1_000_000L) } ?: -1
            return IrWindowControl(
                id, type,
                lenient("label") { text(m, "label", 2000) } ?: "",
                lenient("label2") { text(m, "label2", 512) } ?: "",
                lenient("text") { text(m, "text", 2000, multiline = true) } ?: "",
                (lenient("percent") { whole(m, "percent", -1_000_000L, 1_000_000L) } ?: 0).coerceIn(0, 100),
                lenient("on") { bool(m, "on", false) } ?: false,
                if (position >= items.size) -1 else position,
                items
            )
        }

        private fun windowState(v: Any?): IrWindowState {
            val m = obj(v, "state")
            unknownFields(m, setOf("title", "props", "controls", "focus"), "window state")
            val props = LinkedHashMap<String, String>()
            lenient("props") {
                for ((k, raw) in obj(m["props"] ?: emptyMap<String, Any?>(), "props")) {
                    if (props.size >= MAX_WINDOW_PROPS) { note("window properties cut to $MAX_WINDOW_PROPS"); break }
                    if (raw !is String) { note("window property dropped: not text"); continue }
                    val key = IrText.clean(k, 60)
                    if (key.isNotEmpty()) props[key] = IrText.clean(raw, 200)
                }
                null
            }
            val controls = ArrayList<IrWindowControl>()
            val seen = HashSet<Int>()
            lenient("controls") {
                for (c in list(m["controls"] ?: emptyList<Any?>(), "controls")) {
                    if (controls.size >= MAX_WINDOW_CONTROLS) { note("controls cut to $MAX_WINDOW_CONTROLS"); break }
                    try {
                        val control = windowControl(c)
                        if (seen.add(control.id)) controls.add(control) else note("control ${control.id} twice: the second one dropped")
                    } catch (e: IrProblem) { note("control dropped: ${e.message}") }
                }
                null
            }
            return IrWindowState(lenient("title") { text(m, "title", 128) } ?: "", props, controls, lenient("focus") { whole(m, "focus", 0, 2_000_000_000L) } ?: 0)
        }

        fun hostCall(op: String, m: Map<String, Any?>): IrHostCall {
            // names are read as they are, never cleaned or cut first: a cleaned name could turn into another valid name
            val addon = m["addon"] as? String ?: throw IrProblem("'addon' is missing")
            if (!ADDON_ID.matches(addon)) throw IrProblem("not an add-on id")
            return when (op) {
                "dialog" -> {
                    unknownFields(m, setOf("addon", "message"), "dialog call")
                    val message = obj(m["message"], "message")
                    if (message["v"] != VERSION || message["kind"] != "dialog") throw IrProblem("the message is not a dialog")
                    IrHostDialog(addon, dialog(message))
                }
                "progress" -> {
                    unknownFields(m, setOf("addon", "action", "heading", "percent", "text"), "progress call")
                    val action = text(m, "action", 16, required = true)!!
                    if (action !in PROGRESS_ACTIONS) throw IrProblem("unknown progress action")
                    val percent = (lenient("percent") { whole(m, "percent", -1_000_000L, 1_000_000L) } ?: 0).coerceIn(0, 100)
                    IrHostProgress(
                        addon, action,
                        lenient("heading") { text(m, "heading", 256) } ?: "",
                        percent,
                        lenient("text") { text(m, "text", 1024, multiline = true) } ?: ""
                    )
                }
                "window" -> {
                    unknownFields(m, setOf("addon", "action", "window", "wait", "state"), "window call")
                    val action = text(m, "action", 16, required = true)!!
                    if (action !in WINDOW_ACTIONS) throw IrProblem("unknown window action")
                    val window = whole(m, "window", 1, 2_000_000_000L) ?: throw IrProblem("'window' is missing")
                    val asked = lenient("wait") { whole(m, "wait", 0, 3_600_000L) } ?: 0
                    if (asked > MAX_WINDOW_WAIT_MS) note("'wait' cut to $MAX_WINDOW_WAIT_MS")
                    val state = if (m["state"] == null) null else windowState(m["state"])
                    if ((action == "open" || action == "state") && state == null) throw IrProblem("'state' is missing")
                    IrHostWindow(addon, action, window, asked.coerceAtMost(MAX_WINDOW_WAIT_MS), state)
                }
                "setting_set" -> {
                    unknownFields(m, setOf("addon", "key", "value"), "setting call")
                    val key = m["key"] as? String ?: throw IrProblem("'key' is missing")
                    if (!SETTING_KEY.matches(key)) throw IrProblem("not a setting name")
                    IrHostSetting(addon, key, lenient("value") { text(m, "value", 8192, multiline = true) } ?: "")
                }
                "open_settings" -> {
                    unknownFields(m, setOf("addon"), "settings call")
                    IrHostOpenSettings(addon)
                }
                "builtin" -> {
                    unknownFields(m, setOf("addon", "name", "arg"), "built-in call")
                    val name = (m["name"] as? String ?: throw IrProblem("'name' is missing")).lowercase(Locale.ROOT)
                    if (!BUILTIN_NAME.matches(name)) throw IrProblem("not a built-in name")
                    IrHostBuiltin(addon, name, lenient("arg") { text(m, "arg", 4096) } ?: "")
                }
                else -> throw IrProblem("unknown call '${IrText.clean(op, 32)}'")
            }
        }
    }
}
