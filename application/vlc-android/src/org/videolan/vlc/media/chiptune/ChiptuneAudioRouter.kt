/*
 * ************************************************************************
 *  ChiptuneAudioRouter.kt
 * *************************************************************************
 * E-VLC: plays the music files that libvlc cannot play by itself.
 *
 * libvlc plays a MIDI file with FluidSynth, which needs a SoundFont: without one the file is silent. E-VLC has a small
 * synthesizer of its own (the pulse, triangle and noise voices of the 8-bit game consoles, see [MidiSynth]). When no
 * SoundFont is set in the audio settings, a MIDI file is rendered by it, off the main thread and in small chunks, to a
 * WAV file in the cache, and libvlc plays that file. libvlc stays the player: the queue, seeking, the media session
 * and the notification controls are the ones of every other file.
 *
 * Every other file goes to libvlc as it always did, and so does any file that cannot be rendered.
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 * **************************************************************************
 */

package org.videolan.vlc.media.chiptune

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.videolan.libvlc.util.Extensions
import org.videolan.resources.VLCOptions
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest

object ChiptuneAudioRouter {
    private const val TAG = "VLC/ChiptuneRouter"

    /** A file this big is left to libvlc: a MIDI file is some tens of kilobytes */
    private const val MAX_INPUT_BYTES = 16L * 1024L * 1024L

    private const val CACHE_DIR = "chiptune"

    /** The renderings are kept as long as they stay under this size: the least recently played are removed first */
    private const val CACHE_LIMIT_BYTES = 256L * 1024L * 1024L

    /** A rendering that was never finished (the app was stopped in the middle of it) is removed after this time */
    private const val ABANDONED_MILLIS = 60L * 60L * 1000L

    /** Changes when the sound of the engines changes, so that the renderings made by an older one are not played */
    private const val ENGINE_VERSION = 1

    private val renderLock = Mutex()

    /**
     * @property output the WAV file that [source] becomes. It is in a folder of its own, named after the rendering, and
     * has the name of the source: the title libvlc finds for a file without tags is made of its file name.
     * @property cached whether [output] already exists
     */
    private class Plan(val source: File, val format: ChiptuneFormat, val output: File, val cached: Boolean)

    private class CacheEntry(val dir: File, val size: Long, val time: Long, val finished: Boolean)

    /**
     * Adds the extensions of the music files that can be played to the audio extensions of libvlc, which the file
     * browser uses to tell what a file is: they are then listed as audio and open on a click. The library of the
     * device (the medialibrary) has its own list, in native code, that cannot be changed from here: the files are
     * played from the file browser, they are not added to the audio library.
     */
    fun registerExtensions() {
        try {
            // a HashSet of ".ext" strings: the list the browser (MediaWrapper) tells audio files by
            val audio: MutableSet<String> = Extensions.AUDIO
            for (ext in ChiptuneFormat.EXTENSIONS) {
                // .mod is also the extension of the video files of some camcorders: only a file with the tag of a module is one
                val format = ChiptuneFormat.fromExtension(ext) ?: continue
                if (isAvailable(format.engine)) audio.add(".$ext")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot add the music file extensions", t)
        }
    }

    /** Whether this build can turn the files of [engine] into sound */
    private fun isAvailable(engine: ChiptuneFormat.Engine): Boolean = when (engine) {
        ChiptuneFormat.Engine.MIDI_SYNTH -> true
        ChiptuneFormat.Engine.GAME_MUSIC_EMU -> false
        ChiptuneFormat.Engine.MODULE -> false
    }

    /** libvlc plays a MIDI file itself when a SoundFont is set in the audio settings */
    private fun hasSoundFont(context: Context): Boolean {
        val file = VLCOptions.getSoundFontFile(context)
        return file.isFile && file.length() > 0L
    }

    /**
     * The uri to give libvlc to play [uri]: the uri itself, except for a music file that E-VLC renders, which becomes
     * the WAV file of its rendering. Any problem gives the uri back, so that libvlc plays the file as it always did.
     *
     * @param onRendering called on the caller's thread when a rendering has to be made, which can take a few seconds
     */
    suspend fun prepare(context: Context, uri: Uri, onRendering: () -> Unit): Uri {
        try {
            val work = withContext(Dispatchers.IO) { plan(context, uri) } ?: return uri
            if (work.cached) return Uri.fromFile(work.output)
            onRendering()
            return render(work) ?: uri
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot prepare $uri", t)
            return uri
        }
    }

    /** What is to be done for [uri]: null when libvlc plays it as it is. Reads the start of the file, so this is not for the main thread. */
    private fun plan(context: Context, uri: Uri): Plan? {
        if (uri.scheme != "file") return null
        val path = uri.path ?: return null
        val source = File(path)
        // the cheap test first: nothing is opened for the files of the other kinds
        if (!ChiptuneFormat.hasKnownExtension(source.name)) return null
        if (!source.isFile) return null
        val size = source.length()
        if (size < 14L || size > MAX_INPUT_BYTES) return null

        val head = ByteArray(ChiptuneFormat.HEAD_BYTES)
        val read = readHead(source, head)
        val format = ChiptuneFormat.detect(source.name, head, read) ?: return null
        if (!isAvailable(format.engine)) return null
        if (format.engine == ChiptuneFormat.Engine.MIDI_SYNTH && hasSoundFont(context)) return null

        val dir = File(File(context.cacheDir, CACHE_DIR), keyOf(source, size, format))
        val base = source.name.substringBeforeLast('.', source.name).take(120).ifEmpty { "music" }
        val output = File(dir, "$base.wav")
        val cached = isUsable(output)
        if (cached) output.setLastModified(System.currentTimeMillis())
        return Plan(source, format, output, cached)
    }

    private fun readHead(file: File, buffer: ByteArray): Int {
        FileInputStream(file).use { input ->
            var total = 0
            while (total < buffer.size) {
                val n = input.read(buffer, total, buffer.size - total)
                if (n < 0) break
                total += n
            }
            return total
        }
    }

    /** The name of a rendering: it changes when the file, the format or the engine changes */
    private fun keyOf(source: File, size: Long, format: ChiptuneFormat): String {
        val text = "${source.absolutePath}|$size|${source.lastModified()}|${format.name}|$ENGINE_VERSION"
        val digest = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    /** A WAV file with some samples in it (its header has 44 bytes) */
    private fun isUsable(file: File) = file.isFile && file.length() > 44L

    private suspend fun render(plan: Plan): Uri? = withContext(Dispatchers.IO) {
        renderLock.withLock { renderLocked(plan, this) }
    }

    /** Renders [plan], on the thread of the caller. One rendering at a time: they take the processor and the memory of a whole song. */
    private fun renderLocked(plan: Plan, scope: CoroutineScope): Uri? {
        // another playback may have made it while this one was waiting
        if (isUsable(plan.output)) {
            plan.output.setLastModified(System.currentTimeMillis())
            return Uri.fromFile(plan.output)
        }
        val dir = plan.output.parentFile ?: return null
        val part = File(dir, plan.output.name + ".part")
        try {
            if (!dir.isDirectory && !dir.mkdirs()) return null
            if (plan.format.engine != ChiptuneFormat.Engine.MIDI_SYNTH) return null
            val started = System.nanoTime()
            val data = plan.source.readBytes()
            val seconds = MidiSynth.renderToWav(data, part, MidiSynth.Cancellation { !scope.isActive })
            if (!part.renameTo(plan.output)) {
                part.delete()
                return null
            }
            Log.i(TAG, "Rendered ${plan.source.name} (${plan.format}): ${"%.1f".format(seconds)} s of sound in ${(System.nanoTime() - started) / 1000000L} ms")
            prune(dir.parentFile, dir)
            return Uri.fromFile(plan.output)
        } catch (e: IOException) {
            part.delete()
            dir.delete()
            // the rendering was stopped because the playback it was for was cancelled
            scope.ensureActive()
            Log.w(TAG, "Cannot render ${plan.source.name}", e)
            return null
        } catch (t: Throwable) {
            // not a MIDI file after all, or not enough memory: libvlc gets the file
            part.delete()
            dir.delete()
            Log.w(TAG, "Cannot render ${plan.source.name}", t)
            return null
        }
    }

    /** Removes the renderings that are too many (the least recently played first) and those that were never finished. [keep] stays. */
    private fun prune(root: File?, keep: File) {
        val dirs = root?.listFiles { file -> file.isDirectory } ?: return
        val now = System.currentTimeMillis()
        val entries = dirs.map { dir ->
            val files = dir.listFiles() ?: emptyArray()
            CacheEntry(dir, files.sumOf { it.length() }, files.maxOfOrNull { it.lastModified() } ?: dir.lastModified(), files.any { it.name.endsWith(".wav") })
        }.sortedBy { it.time }
        var total = entries.sumOf { it.size }
        for (entry in entries) {
            if (entry.dir == keep) continue
            val abandoned = !entry.finished && now - entry.time > ABANDONED_MILLIS
            if ((total > CACHE_LIMIT_BYTES || abandoned) && entry.dir.deleteRecursively()) total -= entry.size
        }
    }
}
