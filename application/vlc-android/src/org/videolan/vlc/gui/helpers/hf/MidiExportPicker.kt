/*
 * ************************************************************************
 *  MidiExportPicker.kt
 * *************************************************************************
 * E-VLC: lets the user choose where the MIDI file of a tracker module is saved.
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

package org.videolan.vlc.gui.helpers.hf

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.tools.AppScope
import org.videolan.vlc.R
import org.videolan.vlc.media.chiptune.ChiptuneMidiExporter
import org.videolan.vlc.media.chiptune.TrackerMidi

/**
 * "Export to MIDI" for the tracker modules (MOD, S3M, XM, IT): the module is converted first, so a file that cannot be converted is
 * reported at once, and then the system "save as" screen lets the user choose where the MIDI file goes.
 *
 * The screen is started from this headless fragment, so any screen can offer the action through [exportToMidi] without registering a
 * result launcher of its own.
 */
class MidiExportPicker : BaseHeadlessFragment() {

    /** The converted module, set before the fragment is added. When the app was closed meanwhile it is gone and there is nothing to save. */
    internal var pending: TrackerMidi.Result? = null

    private val picker = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/midi")) { target -> onPicked(target) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            try {
                picker.launch(arguments?.getString(ARG_NAME) ?: "module.mid")
            } catch (e: ActivityNotFoundException) {
                context?.let { Toast.makeText(it, R.string.evlc_midi_no_picker, Toast.LENGTH_LONG).show() }
                exit()
            }
        }
    }

    private fun onPicked(target: Uri?) {
        val appContext = context?.applicationContext
        val result = pending
        if (target == null || result == null || appContext == null) {
            exit()
            return
        }
        AppScope.launch(Dispatchers.Main) {
            val saved = withContext(Dispatchers.IO) { write(appContext, target, result.midi) }
            val message = if (saved) appContext.getString(R.string.evlc_midi_saved, result.notes, result.tracks)
            else appContext.getString(R.string.evlc_midi_write_failed)
            Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
        }
        exit()
    }

    private fun write(context: Context, target: Uri, bytes: ByteArray): Boolean {
        return try {
            val stream = context.contentResolver.openOutputStream(target, "wt")
            if (stream == null) {
                false
            } else {
                stream.use { it.write(bytes) }
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not write the MIDI file to $target", e)
            false
        }
    }

    companion object {
        const val TAG = "VLC/MidiExportPicker"
        private const val ARG_NAME = "file_name"

        /**
         * The "Export to MIDI" action for the module [media]: converts it, then asks where to save the MIDI file. A module that cannot
         * be converted (damaged, or without notes) is explained in a message and nothing is asked.
         */
        fun FragmentActivity.exportToMidi(media: MediaWrapper) {
            val appContext = applicationContext
            val name = ChiptuneMidiExporter.midiFileName(media.fileName)
            lifecycleScope.launch {
                val outcome = ChiptuneMidiExporter.convert(appContext, media.uri)
                val result = outcome.result
                if (result == null) {
                    Toast.makeText(appContext, appContext.getString(R.string.evlc_midi_failed, outcome.problem), Toast.LENGTH_LONG).show()
                } else if (!isFinishing && !isDestroyed) {
                    val fragment = MidiExportPicker().apply {
                        arguments = bundleOf(ARG_NAME to name)
                        pending = result
                    }
                    supportFragmentManager.beginTransaction().add(fragment, TAG).commitAllowingStateLoss()
                }
            }
        }
    }
}
