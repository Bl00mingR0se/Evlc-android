package tagscheck

import org.videolan.vlc.tags.AudioTagEditor
import org.videolan.vlc.tags.TagException
import org.videolan.vlc.tags.TagField
import org.videolan.vlc.tags.TagFormat
import org.videolan.vlc.tags.TagStorage
import org.videolan.vlc.tags.TagWrite
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import kotlin.system.exitProcess

/**
 * A command line twin of the tag editor engine of E-VLC, to compare the engine with the reference on the same files:
 *   java -jar tagscli.jar <scenarios.tsv> <results.tsv> <scratch dir>
 * Each line of the scenarios is: id TAB mode TAB ...  with the modes
 *   read  TAB file                     -> FORMAT|title=..|artist=..|album=..|genre=..|year=..   (values in base 64, "-" for none)
 *   edit  TAB file TAB steps           -> one "way@sha256" per step, joined with "|" (steps: fields "name=base64" joined with ";", "-" for no change)
 *   clean TAB base64 text              -> the cleaned text in base 64 and 1 or 0 for a valid year
 */
class MemStorage(var bytes: ByteArray) : TagStorage {
    override fun size(): Long = bytes.size.toLong()

    override fun readAt(position: Long, length: Int): ByteArray {
        if (position < 0 || length <= 0 || position >= bytes.size) return ByteArray(0)
        val end = minOf(bytes.size.toLong(), position + length).toInt()
        return bytes.copyOfRange(position.toInt(), end)
    }

    override fun writeAt(position: Long, data: ByteArray, length: Int) {
        val end = position.toInt() + length
        if (end > bytes.size) bytes = bytes.copyOf(end)
        System.arraycopy(data, 0, bytes, position.toInt(), length)
    }

    override fun truncate(size: Long) {
        if (size < bytes.size) bytes = bytes.copyOf(size.toInt())
    }
}

fun b64(s: String): String = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))

fun unb64(s: String): String = String(Base64.getDecoder().decode(s), Charsets.UTF_8)

fun sha(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

fun parseStep(step: String): Map<TagField, String> {
    val map = LinkedHashMap<TagField, String>()
    if (step.isEmpty() || step == "-") return map
    for (part in step.split(';')) {
        val eq = part.indexOf('=')
        map[TagField.valueOf(part.substring(0, eq).uppercase(Locale.ENGLISH))] = unb64(part.substring(eq + 1))
    }
    return map
}

fun errorText(e: TagException): String {
    val message = e.message ?: ""
    return if (message.contains("unexpected")) "CRASH:" + message else "ERR:" + e.failure.name
}

fun doRead(path: String): String {
    val storage = MemStorage(File(path).readBytes())
    return try {
        val reading = AudioTagEditor.read(storage)
        val sb = StringBuilder(reading.format.name)
        if (reading.format != TagFormat.OTHER) {
            for (field in TagField.entries) {
                val value = reading.fields[field]
                sb.append('|').append(field.name.lowercase(Locale.ENGLISH)).append('=').append(if (value == null) "-" else b64(value))
            }
        }
        sb.toString()
    } catch (e: TagException) {
        errorText(e)
    }
}

fun doEdit(path: String, steps: String, scratch: File): String {
    val storage = MemStorage(File(path).readBytes())
    val parts = ArrayList<String>()
    for (step in steps.split('|')) {
        val changes = parseStep(step)
        val result = try {
            when (AudioTagEditor.edit(storage, changes, scratch)) {
                TagWrite.NOTHING -> "nothing to do"
                TagWrite.IN_PLACE -> "in place"
                TagWrite.REWRITTEN -> "rewritten"
            }
        } catch (e: TagException) {
            errorText(e)
        }
        parts.add(result + "@" + sha(storage.bytes))
    }
    return parts.joinToString("|")
}

fun doClean(text: String): String {
    val value = unb64(text)
    val cleaned = AudioTagEditor.clean(value)
    return b64(cleaned) + "|" + (if (AudioTagEditor.isValidYear(value)) "1" else "0")
}

var selfFailures = 0

fun selfCheck(ok: Boolean, what: String) {
    if (!ok) {
        selfFailures++
        System.err.println("SELF CHECK FAILED: " + what)
    }
}

/** Checks that the reference cannot make: text outside the basic plane (it counts code points, the app counts UTF-16 units) */
fun selfChecks() {
    val emoji = String(Character.toChars(0x1F600))
    val cut = AudioTagEditor.clean("a".repeat(254) + emoji)
    selfCheck(cut.length == 254, "a pair of surrogates is not cut in two: " + cut.length)
    val fits = AudioTagEditor.clean("a".repeat(253) + emoji)
    selfCheck(fits.length == 255, "a pair that fits is kept: " + fits.length)
    selfCheck(AudioTagEditor.clean("  a\u0000b\nc  ") == "a b c", "controls become spaces")
    selfCheck(AudioTagEditor.isValidYear("") && AudioTagEditor.isValidYear("1999"), "valid years")
    selfCheck(!AudioTagEditor.isValidYear("199") && !AudioTagEditor.isValidYear("19999") && !AudioTagEditor.isValidYear("19a9"), "invalid years")
}

fun main(args: Array<String>) {
    selfChecks()
    val lines = File(args[0]).readLines()
    val scratch = File(args[2])
    scratch.mkdirs()
    val out = File(args[1]).bufferedWriter()
    var count = 0
    for (line in lines) {
        if (line.isBlank()) continue
        val cols = line.split('\t')
        val result = try {
            when (cols[1]) {
                "read" -> doRead(cols[2])
                "edit" -> doEdit(cols[2], cols[3], scratch)
                "clean" -> doClean(if (cols.size > 2) cols[2] else "")
                else -> "BADMODE"
            }
        } catch (e: Throwable) {
            "CRASH:" + e.javaClass.name + ":" + e.message
        }
        out.write(cols[0] + "\t" + result + "\n")
        count++
    }
    out.close()
    println("scenarios done: " + count + ", self check failures: " + selfFailures)
    if (selfFailures > 0) exitProcess(1)
}
