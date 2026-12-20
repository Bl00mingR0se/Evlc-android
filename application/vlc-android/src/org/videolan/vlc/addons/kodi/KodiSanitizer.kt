package org.videolan.vlc.addons.kodi

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipFile

/** How serious a finding of the safety check is */
enum class KodiSeverity {
    /** Worth knowing; no question is asked */
    INFO,

    /** The user is told and decides */
    WARN,

    /** The add-on is not installed */
    BLOCK
}

/** What the safety check says about an add-on as a whole */
enum class KodiVerdict { ALLOW, WARN, BLOCK }

/** One thing that the check found. [rule] is a short stable id, [about] says it in plain words, [line] is 0 when it is about the whole file. */
class KodiFinding(val severity: KodiSeverity, val rule: String, val path: String, val line: Int, val about: String) {
    /** For a message: "folder/file.py, line 12: hides code in encoded text and runs it" */
    fun text(): String {
        val where = when {
            path.isEmpty() -> ""
            line > 0 -> "$path, line $line: "
            else -> "$path: "
        }
        return where + about
    }
}

/** What the safety check found in one add-on */
class KodiScanReport(
    val addonId: String,
    val findings: List<KodiFinding>,
    val filesChecked: Int,
    val bytesChecked: Long,
    /** False when the check stopped before it had looked at everything */
    val complete: Boolean = true
) {
    val verdict: KodiVerdict = when {
        findings.any { it.severity == KodiSeverity.BLOCK } -> KodiVerdict.BLOCK
        findings.any { it.severity == KodiSeverity.WARN } -> KodiVerdict.WARN
        else -> KodiVerdict.ALLOW
    }

    fun of(severity: KodiSeverity): List<KodiFinding> = findings.filter { it.severity == severity }

    companion object {
        fun clean(addonId: String) = KodiScanReport(addonId, emptyList(), 0, 0L)

        /** The check itself broke down: nothing is known about the add-on, so the user is told and decides */
        fun unfinished(addonId: String) = KodiScanReport(
            addonId,
            listOf(KodiFinding(KodiSeverity.WARN, "unfinished", "", 0, "the safety check could not finish, so this add-on was not checked")),
            0, 0L, false
        )
    }
}

/**
 * The safety check of the Kodi add-ons: it looks at the unpacked files of an add-on before it is installed and finds what a careful
 * person would not want on their phone. It reads the files as text and never runs anything.
 *
 * It is a safety net, not a guarantee: a static check can be fooled by code that is written to hide, and it knows only what its
 * rules know ([RULES_VERSION]). What it does is catch the usual tricks of malicious add-ons (code that is hidden in encoded text and run,
 * code that is downloaded and run, programs hidden inside text or inside archives, miners, thieves' webhooks, attempts to install apps
 * or to get root, code scramblers that make an add-on impossible to check) and tell the user about what is risky but may be honest
 * (starting other programs, loading machine code). What is refused outright is never offered for installation.
 *
 * What the extraction ([KodiArchiveReader]) already refuses is not repeated here: files that are programs, names that leave the
 * folder, zip bombs. Nothing here uses Android classes, so the same code runs in the unit tests on a plain JVM.
 */
object KodiSanitizer {
    /** Raised when the rules change in a way that makes an earlier verdict out of date */
    const val RULES_VERSION = 1

    const val MAX_TEXT_BYTES = 2 * 1024 * 1024
    const val MAX_PYTHON_BYTES = 8 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 256L * 1024 * 1024
    const val MAX_FINDINGS = 400
    const val MAX_BLOCKS = 100
    const val MAX_ZIP_ENTRIES = 20_000
    const val MAX_ZIP_BYTES = 256L * 1024 * 1024
    const val TIME_BUDGET_MILLIS = 180_000L
    private const val MAX_DYNAMIC_CALLS = 200
    private const val MIN_BLOB = 400
    private const val MIN_LITERAL = 200

    private class Pat(
        val rule: String,
        val severity: KodiSeverity,
        val about: String,
        val regex: Regex,
        /** Matches inside a comment or a string are not counted (the code does not do what a text only talks about) */
        val codeOnly: Boolean = false
    )

    private val I = RegexOption.IGNORE_CASE

    /** Applied to every file that is text */
    private val STRONG = listOf(
        Pat("miner", KodiSeverity.BLOCK, "contains the address or the name of a crypto-coin miner",
            Regex("stratum\\+(?:tcp|ssl|tls)://|\\bxmrig\\b|cryptonight|coinhive|\\bnicehash\\b|\\bminergate\\b", I)),
        Pat("webhook", KodiSeverity.BLOCK, "sends data to a Discord webhook, which thieves use to collect what they steal",
            Regex("discord(?:app)?\\.com/api/webhooks/", I)),
        Pat("stealer", KodiSeverity.BLOCK, "looks for the saved passwords, wallets or keys of other programs",
            Regex("Login Data|logins\\.json|key4\\.db|wallet\\.dat|\\.ssh/id_rsa|\\bos_crypt\\b")),
        Pat("remote-shell", KodiSeverity.BLOCK, "opens a remote shell for somebody else",
            Regex("/dev/tcp/|\\bbash\\s+-i\\b|\\bn(?:c|cat)\\s+-e\\b|pty\\.spawn\\(\\s*[\"']/bin/(?:ba)?sh")),
        Pat("pipe-to-shell", KodiSeverity.BLOCK, "downloads a script and runs it at once",
            Regex("\\b(?:curl|wget)\\b[^\\n|]{0,200}\\|\\s*(?:sudo\\s+)?(?:ba|z)?sh\\b")),
        Pat("root", KodiSeverity.BLOCK, "tries to get administrator (root) rights",
            Regex("\\bsu\\s+-c\\b|\\[\\s*[\"']su[\"']\\s*,\\s*[\"']-c[\"']")),
        Pat("install-app", KodiSeverity.BLOCK, "tries to install or remove apps on the phone",
            Regex("application/vnd\\.android\\.package-archive|android\\.intent\\.action\\.(?:INSTALL_PACKAGE|UNINSTALL_PACKAGE|DELETE)\\b|\\bpm\\s+(?:install|uninstall)\\b|StartAndroidActivity\\([^)]{0,300}?\\.apk\\b", I)),
        Pat("exec-builtin", KodiSeverity.BLOCK, "runs a program on the phone through the command System.Exec of Kodi",
            Regex("\\bSystem\\.Exec(?:Wait)?\\s*\\(", I)),
        Pat("pyarmor", KodiSeverity.BLOCK, "is locked with a code scrambler (PyArmor), so nobody can check what it does",
            Regex("\\bpyarmor\\b|__pyarmor__|\\bpytransform\\b", I))
    )

    /** Applied to Python files */
    private val PYTHON = listOf(
        Pat("native-code", KodiSeverity.BLOCK, "loads machine code (a native library) while it runs",
            Regex("\\bctypes\\.(?:CDLL|PyDLL|WinDLL|OleDLL|cdll|pydll|windll|oledll)\\b|\\b(?:cdll|windll)\\.LoadLibrary\\b|\\bffi\\.dlopen\\b|\\bLoadLibrary\\s*\\("), true),
        Pat("hidden-direction", KodiSeverity.BLOCK, "has hidden text-direction characters, a trick that makes code read differently from what it does",
            Regex("[\\u202A-\\u202E\\u2066-\\u2069]")),
        Pat("starts-programs", KodiSeverity.WARN, "starts other programs on the phone",
            Regex("\\bsubprocess\\.(?:Popen|run|call|check_call|check_output|getoutput|getstatusoutput)\\b|\\bos\\.(?:system|popen|execl|execle|execlp|execlpe|execv|execve|execvp|execvpe|spawn[lv]p?e?)\\s*\\(|\\bpty\\.spawn\\b|\\bPopen\\s*\\("), true),
        Pat("ctypes", KodiSeverity.WARN, "uses ctypes, a way to call machine code",
            Regex("^\\s*(?:import\\s+ctypes|from\\s+ctypes\\b)", RegexOption.MULTILINE)),
        Pat("marshal", KodiSeverity.WARN, "loads compiled Python code while it runs (marshal)",
            Regex("\\bmarshal\\.loads?\\s*\\("), true),
        Pat("hidden-call", KodiSeverity.WARN, "reaches the built-in functions of Python by name, a way to hide a call",
            Regex("getattr\\s*\\(\\s*(?:__builtins__|builtins)\\b"), true),
        Pat("downloads-code", KodiSeverity.WARN, "downloads Python code to the phone",
            Regex("urlretrieve\\s*\\([^)\\n]{0,300}\\.py[\"']"), true),
        Pat("telegram", KodiSeverity.WARN, "sends messages through a Telegram bot",
            Regex("api\\.telegram\\.org/bot")),
        Pat("catcher", KodiSeverity.WARN, "sends data to a service that is made to catch web requests",
            Regex("webhook\\.site|requestbin|pipedream\\.net|ngrok(?:-free)?\\.(?:io|app|dev)|interact\\.sh|oast\\.(?:pro|live|site|online|fun|me)|burpcollaborator", I)),
        Pat("other-apps", KodiSeverity.WARN, "reaches into the folders of other apps",
            Regex("/data/data/|/data/user/\\d|/Android/data/")),
        Pat("pickle", KodiSeverity.INFO, "reads saved Python objects (pickle), which can run code if the data is not its own",
            Regex("\\b(?:c?[Pp]ickle|dill|shelve)\\.loads?\\s*\\("), true)
    )

    private val DYNAMIC_CALL = Regex("(?<![\\w.])(exec|eval)\\s*\\(")
    private val DECODE_IN_ARGS = Regex(
        "b64decode|b32decode|b16decode|b85decode|a85decode|decodebytes|decodestring|a2b_base64|a2b_hex|a2b_uu|unhexlify|fromhex|" +
            "decompress|marshal\\.loads|codecs\\.decode|\\.decode\\(\\s*[\"'](?:base64|hex|zlib|bz2|rot[_-]?13|uu)[\"']|" +
            "\\[\\s*:\\s*:\\s*-1\\s*\\]|\\bchr\\s*\\(|\\bmap\\s*\\(\\s*chr\\b|\\bbytes\\s*\\(\\s*\\[|\\bbytearray\\s*\\("
    )
    private val DECODERS_IN_FILE = Regex(
        "b64decode|b32decode|b16decode|b85decode|a85decode|decodebytes|decodestring|a2b_base64|unhexlify|fromhex|decompress|marshal\\.loads"
    )
    private val FETCH = Regex(
        "urlopen|requests\\.(?:get|post|request|put)\\b|urllib2?\\.|\\.urlretrieve|http\\.client|HTTPS?Connection|\\.getresponse\\s*\\(|\\bsession\\.(?:get|post)\\b"
    )
    private val FILE_READ = Regex("\\bopen\\s*\\(")
    private val HEX_ESCAPES = Regex("(?:\\\\x[0-9a-fA-F]{2}){40,}")
    private val EXTRACT_ALL = Regex("\\.extractall\\s*\\(")
    private val ADDONS_DIR = Regex("special://(?:home|xbmc)/addons|translatePath\\([^)]{0,80}addons")
    private val XML_ENTITY = Regex("<!ENTITY")
    private val XML_REPOSITORY = Regex("point\\s*=\\s*[\"']xbmc\\.addon\\.repository[\"']")
    private val XML_SERVICE = Regex("point\\s*=\\s*[\"']xbmc\\.service[\"']")

    private const val ZIP_IN_TEXT = "a zip archive"

    /** Pictures, sound, video and fonts: nothing in them is read as text */
    private val MEDIA = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "icns", "tga", "dds", "svg",
        "mp3", "mp4", "m4a", "m4v", "mkv", "avi", "mov", "webm", "ogg", "oga", "ogv", "opus", "flac", "wav", "aac",
        "ttf", "otf", "woff", "woff2", "eot"
    )

    /** Archives that the check cannot look into (a zip is looked into by the names of its files) */
    private val ARCHIVES = setOf("tar", "gz", "tgz", "bz2", "tbz", "tbz2", "xz", "txz", "7z", "rar", "lzma", "zst", "cab", "z")

    private class Sink {
        private val seen = HashSet<String>()
        private val items = ArrayList<KodiFinding>()
        private var blocks = 0

        fun add(severity: KodiSeverity, rule: String, path: String, line: Int, about: String) {
            if (!seen.add("$rule|$path")) return
            if (severity == KodiSeverity.BLOCK) {
                if (blocks >= MAX_BLOCKS) return
                blocks++
            } else if (items.size - blocks >= MAX_FINDINGS) {
                return
            }
            items.add(KodiFinding(severity, rule, KodiRules.printable(path, 120), line, about))
        }

        fun result(): List<KodiFinding> =
            items.sortedWith(compareBy<KodiFinding>({ -it.severity.ordinal }, { it.path }, { it.line }))
    }

    private class Loaded(val text: String?, val bytes: Int)

    /**
     * Checks the add-on in [dir]. [control] is asked whether to stop (this throws [KodiCancelled]) and hears the progress as
     * bytes of files that were looked at ([KodiPhase.SCANNING]). The check stops after [timeBudgetMillis] and says so in the report.
     */
    fun scan(addonId: String, dir: File, control: KodiControl = KodiControl.NONE, timeBudgetMillis: Long = TIME_BUDGET_MILLIS): KodiScanReport {
        val sink = Sink()
        val files = ArrayList<Pair<String, File>>()
        collect(dir, "", 0, files, sink)
        var total = 0L
        for (f in files) total += f.second.length()
        val gate = KodiProgressGate(control, KodiPhase.SCANNING, total)
        val started = System.nanoTime()
        var checked = 0
        var read = 0L
        var seen = 0L
        var complete = true
        for ((rel, file) in files) {
            if (control.isCancelled()) throw KodiCancelled()
            if ((System.nanoTime() - started) / 1_000_000L > timeBudgetMillis || read > MAX_TOTAL_BYTES) {
                complete = false
                sink.add(KodiSeverity.WARN, "unfinished", "", 0, "the check ran out of time before it had looked at every file")
                break
            }
            try {
                read += checkFile(rel, file, sink)
            } catch (e: IOException) {
                sink.add(KodiSeverity.INFO, "unreadable", rel, 0, "could not be read")
            }
            checked++
            seen += file.length()
            gate.update(seen)
        }
        gate.finish(if (complete) total else seen)
        return KodiScanReport(addonId, sink.result(), checked, read, complete)
    }

    private fun collect(dir: File, prefix: String, depth: Int, out: MutableList<Pair<String, File>>, sink: Sink) {
        val children = dir.listFiles() ?: return
        val real = try {
            dir.canonicalFile
        } catch (e: IOException) {
            return
        }
        children.sortBy { it.name }
        for (child in children) {
            val rel = if (prefix.isEmpty()) child.name else prefix + "/" + child.name
            val link = try {
                val checked = File(real, child.name)
                checked.canonicalFile != checked.absoluteFile
            } catch (e: IOException) {
                true
            }
            if (link) {
                sink.add(KodiSeverity.BLOCK, "link", rel, 0, "is a link to somewhere else, which an add-on does not need")
                continue
            }
            if (child.isDirectory) {
                if (depth <= KodiRules.MAX_DEPTH + 2) collect(child, rel, depth + 1, out, sink)
            } else if (child.isFile) {
                out.add(rel to child)
            }
        }
    }

    /** Looks at one file; returns the bytes that were read */
    private fun checkFile(rel: String, file: File, sink: Sink): Long {
        val name = rel.substringAfterLast('/').lowercase(Locale.ROOT)
        val ext = if (name.indexOf('.') >= 0) name.substringAfterLast('.') else ""
        if (ext == "zip") {
            checkZip(rel, file, sink)
            return 0L
        }
        if (ext in ARCHIVES) {
            sink.add(KodiSeverity.INFO, "archive", rel, 0, "holds an archive that cannot be looked into")
            return 0L
        }
        if (ext in MEDIA) return 0L
        val length = file.length()
        if (length <= 0L) return 0L
        val isPython = ext == "py" || ext == "pyw"
        val cap = if (isPython) MAX_PYTHON_BYTES else MAX_TEXT_BYTES
        val loaded = load(file, minOf(length, cap.toLong()).toInt())
        val text = loaded.text
        if (text == null) {
            if (isPython) sink.add(KodiSeverity.WARN, "binary-python", rel, 0, "is called a Python file but is not text, so it could not be checked")
            return loaded.bytes.toLong()
        }
        if (length > cap) {
            if (isPython) sink.add(KodiSeverity.WARN, "too-big", rel, 0, "is a very large Python file; only its first part was checked")
            else sink.add(KodiSeverity.INFO, "too-big", rel, 0, "is a large file; only its first part was checked")
        }
        for (p in STRONG) {
            val m = p.regex.find(text) ?: continue
            sink.add(p.severity, p.rule, rel, lineOf(text, m.range.first), p.about)
        }
        embeddedPrograms(rel, text, sink)
        if (isPython) pythonRules(rel, text, sink)
        if (ext == "xml") xmlRules(rel, name, text, sink)
        return loaded.bytes.toLong()
    }

    private fun load(file: File, limit: Int): Loaded {
        FileInputStream(file).use { input ->
            val data = ByteArray(limit)
            var total = 0
            val sniff = minOf(limit, 4096)
            while (total < sniff) {
                val n = input.read(data, total, sniff - total)
                if (n < 0) break
                total += n
            }
            for (i in 0 until total) {
                if (data[i] == 0.toByte()) return Loaded(null, total)
            }
            while (total < limit) {
                val n = input.read(data, total, limit - total)
                if (n < 0) break
                total += n
            }
            return Loaded(String(data, 0, total, Charsets.UTF_8), total)
        }
    }

    // ------------------------------------------------------------------ Python

    private fun pythonRules(rel: String, text: String, sink: Sink) {
        dynamicCalls(rel, text, sink)
        for (p in PYTHON) {
            val at = if (p.codeOnly) firstInCode(text, p.regex) else p.regex.find(text)?.range?.first
            if (at != null) sink.add(p.severity, p.rule, rel, lineOf(text, at), p.about)
        }
        if (EXTRACT_ALL.containsMatchIn(text) && ADDONS_DIR.containsMatchIn(text)) {
            sink.add(KodiSeverity.WARN, "installs-addons", rel, 0, "unpacks files into the add-on folder, which can install other add-ons by itself")
        }
        if (DYNAMIC_CALL.containsMatchIn(text) && DECODERS_IN_FILE.containsMatchIn(text) &&
            (encodedRuns(text, MIN_LITERAL, 1).isNotEmpty() || HEX_ESCAPES.containsMatchIn(text))
        ) {
            sink.add(KodiSeverity.BLOCK, "obfuscated", rel, 0, "keeps its code in a block of encoded text, decodes it and runs it")
        }
    }

    private fun dynamicCalls(rel: String, text: String, sink: Sink) {
        var examined = 0
        var generic = false
        for (hit in DYNAMIC_CALL.findAll(text)) {
            if (++examined > MAX_DYNAMIC_CALLS) break
            if (inCommentOrString(text, hit.range.first)) continue
            val args = callArguments(text, hit.range.last + 1)
            val line = lineOf(text, hit.range.first)
            val name = hit.groupValues[1]
            when {
                DECODE_IN_ARGS.containsMatchIn(args) ->
                    sink.add(KodiSeverity.BLOCK, "decode-run", rel, line, "hides code in encoded text and runs it ($name)")
                FETCH.containsMatchIn(args) ->
                    sink.add(KodiSeverity.BLOCK, "fetch-run", rel, line, "downloads code from the internet and runs it ($name)")
                FILE_READ.containsMatchIn(args) ->
                    sink.add(KodiSeverity.WARN, "run-file", rel, line, "runs the code of a file that it reads while it runs ($name)")
                else -> generic = true
            }
        }
        if (generic) sink.add(KodiSeverity.INFO, "dynamic-code", rel, 0, "builds code while it runs (exec or eval)")
    }

    private fun firstInCode(text: String, regex: Regex): Int? {
        var n = 0
        for (m in regex.findAll(text)) {
            if (++n > 30) return null
            if (!inCommentOrString(text, m.range.first)) return m.range.first
        }
        return null
    }

    /** True when [index] is in a comment or in a string of its line (looking back at most 300 characters) */
    private fun inCommentOrString(text: String, index: Int): Boolean {
        var start = index
        val floor = maxOf(0, index - 300)
        while (start > floor && text[start - 1] != '\n') start--
        var quote = '\u0000'
        var i = start
        while (i < index) {
            val c = text[i]
            if (quote != '\u0000') {
                if (c == '\\') i++ else if (c == quote) quote = '\u0000'
            } else if (c == '#') {
                return true
            } else if (c == '"' || c == '\'') {
                quote = c
            }
            i++
        }
        return quote != '\u0000'
    }

    /** The text between the bracket that opens a call (at [from] - 1) and the one that closes it; at most 3000 characters */
    private fun callArguments(text: String, from: Int): String {
        var depth = 1
        var i = from
        val end = minOf(text.length, from + 3000)
        var quote = '\u0000'
        var triple = false
        while (i < end) {
            val c = text[i]
            if (quote != '\u0000') {
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == quote) {
                    if (!triple) quote = '\u0000'
                    else if (i + 2 < text.length && text[i + 1] == quote && text[i + 2] == quote) {
                        quote = '\u0000'
                        triple = false
                        i += 2
                    }
                }
            } else {
                when (c) {
                    '\'', '"' -> {
                        quote = c
                        triple = i + 2 < text.length && text[i + 1] == c && text[i + 2] == c
                        if (triple) i += 2
                    }
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) return text.substring(from, i)
                    }
                    '#' -> {
                        while (i < end && text[i] != '\n') i++
                        continue
                    }
                }
            }
            i++
        }
        return text.substring(from, end)
    }

    // ------------------------------------------------------------------ XML

    private fun xmlRules(rel: String, name: String, text: String, sink: Sink) {
        val entity = XML_ENTITY.find(text)
        if (entity != null) sink.add(KodiSeverity.BLOCK, "xml-entity", rel, lineOf(text, entity.range.first), "uses XML entity tricks that can fool or crash a reader")
        if (name == "addon.xml") {
            if (XML_REPOSITORY.containsMatchIn(text)) {
                sink.add(KodiSeverity.WARN, "repository", rel, 0, "is a repository: it can add other places that add-ons are taken from")
            }
            if (XML_SERVICE.containsMatchIn(text)) {
                sink.add(KodiSeverity.INFO, "service", rel, 0, "has a service that starts together with the app and keeps running")
            }
        }
    }

    // ------------------------------------------------------------------ programs that hide in text or in archives

    private fun embeddedPrograms(rel: String, text: String, sink: Sink) {
        for (start in encodedRuns(text, MIN_BLOB, 20)) {
            val kind = kindOf(base64Prefix(text, start)) ?: hexPrefix(text, start)?.let { kindOf(it) } ?: continue
            if (kind == ZIP_IN_TEXT) {
                sink.add(KodiSeverity.WARN, "archive-in-text", rel, lineOf(text, start), "hides a zip archive inside text")
            } else {
                sink.add(KodiSeverity.BLOCK, "hidden-program", rel, lineOf(text, start), "hides $kind inside text")
            }
        }
    }

    private fun checkZip(rel: String, file: File, sink: Sink) {
        if (file.length() > MAX_ZIP_BYTES) {
            sink.add(KodiSeverity.INFO, "archive", rel, 0, "is an archive that is too big to look into")
            return
        }
        try {
            ZipFile(file).use { zip ->
                var count = 0
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (++count > MAX_ZIP_ENTRIES) {
                        sink.add(KodiSeverity.INFO, "archive", rel, 0, "has too many files to look into")
                        return
                    }
                    if (KodiRules.programExtension(entry.name) != null) {
                        sink.add(KodiSeverity.BLOCK, "hidden-program", rel, 0, "holds a program inside an archive (${KodiRules.printable(entry.name)})")
                        return
                    }
                }
            }
            sink.add(KodiSeverity.INFO, "archive", rel, 0, "holds an archive (the names of its files were checked)")
        } catch (e: IOException) {
            sink.add(KodiSeverity.INFO, "archive", rel, 0, "is called an archive but could not be read")
        }
    }

    private fun isEncoded(c: Char) = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/'

    /** Where the long runs of base64 or hex text start (at most [max]); a line break inside a run does not end it */
    private fun encodedRuns(text: String, minLength: Int, max: Int): List<Int> {
        val found = ArrayList<Int>()
        val n = text.length
        var i = 0
        while (i < n && found.size < max) {
            if (!isEncoded(text[i])) {
                i++
                continue
            }
            val start = i
            var count = 0
            while (i < n) {
                val c = text[i]
                if (isEncoded(c)) {
                    count++
                    i++
                } else if ((c == '\n' || c == '\r') && count > 0) {
                    i++
                } else {
                    break
                }
            }
            if (count >= minLength) found.add(start)
        }
        return found
    }

    private fun base64Prefix(text: String, start: Int): ByteArray {
        val out = ByteArray(9)
        var acc = 0
        var bits = 0
        var o = 0
        var i = start
        while (i < text.length && o < 9) {
            val c = text[i++]
            val v = when (c) {
                in 'A'..'Z' -> c - 'A'
                in 'a'..'z' -> c - 'a' + 26
                in '0'..'9' -> c - '0' + 52
                '+' -> 62
                '/' -> 63
                else -> -1
            }
            if (v < 0) {
                if (c == '\n' || c == '\r') continue else break
            }
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[o++] = ((acc shr bits) and 0xFF).toByte()
            }
        }
        return out
    }

    private fun hexPrefix(text: String, start: Int): ByteArray? {
        if (start + 16 > text.length) return null
        val out = ByteArray(8)
        for (k in 0 until 8) {
            val hi = Character.digit(text[start + 2 * k], 16)
            val lo = Character.digit(text[start + 2 * k + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[k] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun kindOf(b: ByteArray): String? {
        fun at(i: Int) = b[i].toInt() and 0xFF
        return when {
            at(0) == 0x7F && at(1) == 0x45 && at(2) == 0x4C && at(3) == 0x46 -> "a native program (ELF)"
            at(0) == 0x4D && at(1) == 0x5A -> "a Windows program"
            at(0) == 0x64 && at(1) == 0x65 && at(2) == 0x78 && at(3) == 0x0A -> "an Android program (dex)"
            at(0) == 0xCA && at(1) == 0xFE && at(2) == 0xBA && at(3) == 0xBE -> "a Java program"
            at(0) == 0x50 && at(1) == 0x4B && at(2) == 0x03 && at(3) == 0x04 -> ZIP_IN_TEXT
            else -> null
        }
    }

    private fun lineOf(text: String, index: Int): Int {
        var line = 1
        val end = minOf(index, text.length)
        for (i in 0 until end) if (text[i] == '\n') line++
        return line
    }
}
