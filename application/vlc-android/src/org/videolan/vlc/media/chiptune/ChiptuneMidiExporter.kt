/*
 * ************************************************************************
 *  ChiptuneMidiExporter.kt
 * *************************************************************************
 * E-VLC: "Export to MIDI" for tracker modules.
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Turns the notes of a tracker module (MOD, S3M, XM or IT) into a MIDI file ([TrackerMidi]).
 *
 * The notes are read from the pattern data of the module, without decoding any sound, so this does not depend on the engine that plays
 * modules. Game console music (NSF, SPC, VGM and the like) cannot be exported this way: it has no notes, only register writes of a
 * sound chip that has to be emulated to be understood.
 */
object ChiptuneMidiExporter {
    private const val TAG = "VLC/MidiExporter"

    /** The kinds of module the converter reads, by extension */
    private val EXTENSIONS = setOf("mod", "s3m", "xm", "it")

    /** A module this big is not read: the sound data is most of it, and they are rarely over a few tens of megabytes */
    private const val MAX_INPUT_BYTES = 64L * 1024L * 1024L

    /** What [convert] found: the MIDI file, or why there is none */
    class Outcome(val result: TrackerMidi.Result?, val problem: String)

    /** The cheap test that decides whether the menu offers the export: the extension names a kind of module the converter reads */
    fun canExport(fileName: String?): Boolean = ChiptuneFormat.extensionOf(fileName) in EXTENSIONS

    /** The name of the MIDI file for a module: the name of the module with ".mid" in place of its extension */
    fun midiFileName(fileName: String?): String {
        var base = fileName?.trim().orEmpty()
        val slash = maxOf(base.lastIndexOf('/'), base.lastIndexOf('\\'))
        if (slash >= 0) base = base.substring(slash + 1)
        val dot = base.lastIndexOf('.')
        if (dot > 0) base = base.substring(0, dot)
        base = base.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        if (base.isEmpty()) base = "module"
        return "$base.mid"
    }

    /**
     * Reads the module at [uri] and converts it. A file that cannot be read or converted gives an [Outcome] with the reason, it does
     * not throw.
     */
    suspend fun convert(context: Context, uri: Uri): Outcome = withContext(Dispatchers.IO) {
        try {
            val data = read(context, uri)
            Outcome(TrackerMidi.convert(data), "")
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackerFormatException) {
            Outcome(null, e.message ?: "")
        } catch (e: IOException) {
            Log.w(TAG, "Could not read $uri", e)
            Outcome(null, "The file could not be read")
        } catch (e: SecurityException) {
            Log.w(TAG, "No access to $uri", e)
            Outcome(null, "The file could not be read")
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Not enough memory for $uri", e)
            Outcome(null, "The module is too big to convert")
        } catch (e: Exception) {
            Log.w(TAG, "Could not convert $uri", e)
            Outcome(null, "The file could not be converted")
        }
    }

    private fun read(context: Context, uri: Uri): ByteArray {
        val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open $uri")
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                out.write(buffer, 0, count)
                if (out.size() > MAX_INPUT_BYTES) throw IOException("The module is too big to convert")
            }
            out.toByteArray()
        }
    }
}

/** A module of a kind that can be exported to MIDI: music (not a video that carries the extension) whose name says MOD, S3M, XM or IT */
fun MediaWrapper.canExportMidi(): Boolean = type == MediaWrapper.TYPE_AUDIO && ChiptuneMidiExporter.canExport(fileName)
