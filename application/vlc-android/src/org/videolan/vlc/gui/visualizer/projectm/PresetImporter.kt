package org.videolan.vlc.gui.visualizer.projectm

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import kotlin.coroutines.coroutineContext

/**
 * Copies Milkdrop presets (".milk" files), and the pictures that presets use, from where the user keeps them into the
 * private storage of the app ([PresetStore]).
 *
 * The files come from the system file picker, so the app needs no permission to read the storage: the user picks files,
 * or a folder (with the folders in it, down to [MAX_DEPTH] levels). Nothing that was picked is changed.
 *
 * A preset is a program that someone else wrote, so what is copied is limited and looked at first:
 *  - a preset is at most [MAX_PRESET_BYTES] long, is text (no zero bytes) and has the section "[preset00]" that every
 *    Milkdrop preset has; a file that is not like that is skipped and counted;
 *  - the copy gets a plain name (letters, digits and a few signs), and a name that is taken is not overwritten: the same
 *    content is "already there", other content gets a number;
 *  - the number of presets and of pictures is limited, and so is the size of a picture.
 * The functions are suspending and check for cancellation between two files, so leaving the screen stops an import.
 */
object PresetImporter {
    private const val TAG = "VLC/PresetImporter"

    /** The longest preset that is taken (the presets of the big collections are 2 to 40 KB) */
    const val MAX_PRESET_BYTES = 256 * 1024

    /** The largest picture that is taken */
    const val MAX_PICTURE_BYTES = 4 * 1024 * 1024

    /** The most presets that are kept */
    const val MAX_PRESETS = 3000

    /** The most pictures that are kept */
    const val MAX_PICTURES = 400

    /** How many levels of folders under the picked folder are looked into */
    private const val MAX_DEPTH = 5

    /** How many files of a folder are listed, at most (the other files of the folder are ignored) */
    private const val MAX_FILES_LISTED = 20000

    private val PICTURE_EXTENSIONS = setOf("png", "jpg", "jpeg", "tga", "bmp", "gif")

    /** The names of pictures that are kept as they are: the presets refer to a picture by its name */
    private val PICTURE_NAME = Regex("""^[A-Za-z0-9][A-Za-z0-9 ._()\-]{0,99}$""")

    /** What an import did */
    class Report {
        /** presets copied */
        var added = 0

        /** presets that were already there (the same name and the same content) */
        var alreadyThere = 0

        /** files that were not taken: not a preset, too long, not readable, or no room for more */
        var skipped = 0

        /** pictures that presets use, copied */
        var pictures = 0

        /** true when the limit of presets was reached */
        var full = false

        /** a few of the reasons for skipped files, for the log and the screen */
        val problems = ArrayList<String>()

        fun note(text: String) {
            Log.i(TAG, text)
            if (problems.size < 5) problems.add(text)
        }
    }

    private enum class Kind { PRESET, PICTURE, OTHER }

    private enum class Outcome { ADDED, ALREADY_THERE, SKIPPED }

    /** A file that the user picked: where to read it, what it is called and how long it is (-1 when not known) */
    private class Source(val uri: Uri, val name: String, val size: Long)

    /**
     * Imports the files that the user picked in the file picker.
     * @param progress called now and then with (files done, files in all), on the thread that runs the import
     */
    suspend fun importDocuments(context: Context, store: PresetStore, uris: List<Uri>, progress: (Int, Int) -> Unit): Report {
        val resolver = context.applicationContext.contentResolver
        val sources = ArrayList<Source>()
        for (uri in uris) {
            coroutineContext.ensureActive()
            var name: String? = null
            var size = -1L
            try {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        name = cursor.getString(0)
                        if (!cursor.isNull(1)) size = cursor.getLong(1)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not ask for the name of $uri", e)
            }
            sources.add(Source(uri, name ?: uri.lastPathSegment ?: "preset", size))
        }
        return importSources(resolver, store, sources, progress)
    }

    /** Imports the presets (and the pictures) of a folder that the user picked, and of the folders in it */
    suspend fun importTree(context: Context, store: PresetStore, tree: Uri, progress: (Int, Int) -> Unit): Report {
        val resolver = context.applicationContext.contentResolver
        val sources = ArrayList<Source>()
        val listing = Report()
        // a folder to look into: its document id and how deep it is
        val stack = ArrayList<Pair<String, Int>>()
        stack.add(Pair(DocumentsContract.getTreeDocumentId(tree), 0))
        while (stack.isNotEmpty()) {
            coroutineContext.ensureActive()
            val (parentId, depth) = stack.removeAt(stack.size - 1)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            try {
                resolver.query(children, arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_SIZE,
                        DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(0) ?: continue
                        val name = cursor.getString(1) ?: continue
                        if (cursor.getString(3) == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (depth < MAX_DEPTH) stack.add(Pair(id, depth + 1))
                        } else if (kindOf(name) != Kind.OTHER && sources.size < MAX_FILES_LISTED) {
                            val size = if (cursor.isNull(2)) -1L else cursor.getLong(2)
                            sources.add(Source(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, size))
                        }
                    }
                }
            } catch (e: Exception) {
                listing.note("A folder could not be listed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        val report = importSources(resolver, store, sources, progress)
        for (problem in listing.problems) report.note(problem)
        return report
    }

    private suspend fun importSources(resolver: ContentResolver, store: PresetStore, sources: List<Source>, progress: (Int, Int) -> Unit): Report {
        val report = Report()
        store.makeFolders()
        var presets = store.all().size
        var pictures = store.pictureCount()
        var done = 0
        for (source in sources) {
            coroutineContext.ensureActive()
            done++
            if (done % 8 == 0 || done == sources.size) progress(done, sources.size)
            val kind = kindOf(source.name)
            if (kind == Kind.PRESET) {
                if (presets >= MAX_PRESETS) {
                    report.full = true
                    report.skipped++
                    continue
                }
                val outcome = importPreset(resolver, store, source, report)
                if (outcome == Outcome.ADDED) {
                    report.added++
                    presets++
                } else if (outcome == Outcome.ALREADY_THERE) {
                    report.alreadyThere++
                } else {
                    report.skipped++
                }
            } else if (kind == Kind.PICTURE) {
                if (pictures >= MAX_PICTURES) continue
                if (importPicture(resolver, store, source, report) == Outcome.ADDED) {
                    report.pictures++
                    pictures++
                }
            } else {
                report.note("${source.name}: not a Milkdrop preset (.milk)")
                report.skipped++
            }
        }
        return report
    }

    private fun importPreset(resolver: ContentResolver, store: PresetStore, source: Source, report: Report): Outcome {
        if (source.size > MAX_PRESET_BYTES) {
            report.note("${source.name}: too long for a preset")
            return Outcome.SKIPPED
        }
        val bytes = readAtMost(resolver, source, MAX_PRESET_BYTES, report)
        if (bytes == null) return Outcome.SKIPPED
        if (!looksLikePreset(bytes)) {
            report.note("${source.name}: is not a Milkdrop preset")
            return Outcome.SKIPPED
        }
        val stem = plainStem(source.name)
        var target = File(store.folder, "$stem.milk")
        var number = 2
        while (target.exists()) {
            if (sameContent(target, bytes)) return Outcome.ALREADY_THERE
            if (number > 99) {
                report.note("${source.name}: too many presets with that name")
                return Outcome.SKIPPED
            }
            target = File(store.folder, "$stem ($number).milk")
            number++
        }
        return if (write(target, bytes)) Outcome.ADDED else Outcome.SKIPPED
    }

    private fun importPicture(resolver: ContentResolver, store: PresetStore, source: Source, report: Report): Outcome {
        // a picture is found by the name that the presets use, so it is kept under that name or not at all
        if (!PICTURE_NAME.matches(source.name)) return Outcome.SKIPPED
        val target = File(store.textureFolder, source.name)
        if (target.exists()) return Outcome.ALREADY_THERE
        if (source.size > MAX_PICTURE_BYTES) return Outcome.SKIPPED
        val bytes = readAtMost(resolver, source, MAX_PICTURE_BYTES, report)
        if (bytes == null) return Outcome.SKIPPED
        return if (write(target, bytes)) Outcome.ADDED else Outcome.SKIPPED
    }

    private fun kindOf(name: String): Kind {
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (extension == "milk") return Kind.PRESET
        if (extension in PICTURE_EXTENSIONS) return Kind.PICTURE
        return Kind.OTHER
    }

    /** The bytes of a file, null when it can not be read or is longer than [limit] */
    private fun readAtMost(resolver: ContentResolver, source: Source, limit: Int, report: Report): ByteArray? {
        try {
            val input = resolver.openInputStream(source.uri)
            if (input == null) {
                report.note("${source.name}: could not be opened")
                return null
            }
            input.use { stream ->
                val bytes = readAtMost(stream, limit)
                if (bytes == null) report.note("${source.name}: longer than $limit bytes")
                return bytes
            }
        } catch (e: IOException) {
            report.note("${source.name}: ${e.message ?: "could not be read"}")
        } catch (e: SecurityException) {
            report.note("${source.name}: not allowed to read it")
        }
        return null
    }

    private fun readAtMost(input: InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream(minOf(limit, 64 * 1024))
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /** Text (no zero byte at the start) with the section that every Milkdrop preset has */
    private fun looksLikePreset(bytes: ByteArray): Boolean {
        val head = minOf(bytes.size, 4096)
        for (i in 0 until head) {
            if (bytes[i].toInt() == 0) return false
        }
        return String(bytes, Charsets.ISO_8859_1).contains("[preset00]", ignoreCase = true)
    }

    /** The name of a file without its extension, with letters, digits and a few signs only, never empty */
    private fun plainStem(displayName: String): String {
        val stem = displayName.substringBeforeLast('.')
        val plain = StringBuilder()
        for (c in stem) {
            val allowed = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == ' ' || c == '.' || c == '_' || c == '-' || c == '(' || c == ')'
            plain.append(if (allowed) c else '_')
            if (plain.length >= 80) break
        }
        val text = plain.toString().trim().trim('.')
        return if (text.isEmpty()) "preset" else text
    }

    private fun sameContent(file: File, bytes: ByteArray): Boolean {
        return try {
            file.length() == bytes.size.toLong() && file.readBytes().contentEquals(bytes)
        } catch (e: IOException) {
            false
        }
    }

    /** Writes the file whole or not at all */
    private fun write(target: File, bytes: ByteArray): Boolean {
        val temp = File(target.parentFile, target.name + ".tmp")
        try {
            FileOutputStream(temp).use { it.write(bytes) }
            if (temp.renameTo(target)) return true
        } catch (e: IOException) {
            Log.w(TAG, "Could not write ${target.name}", e)
        }
        temp.delete()
        return false
    }
}
