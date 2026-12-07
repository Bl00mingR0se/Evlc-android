package org.videolan.vlc.gui.helpers.hf

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import org.videolan.vlc.R
import org.videolan.vlc.cloud.CloudDvr
import org.videolan.vlc.recording.RecordingDestination
import org.videolan.vlc.recording.RecordingLocation

/**
 * Lets the user pick the folder the recordings are saved to, with the system folder picker.
 * Any storage app can offer a folder there, which includes the folders that a cloud storage app keeps in sync.
 * It is started from a headless fragment so that any screen can offer it through [pickRecordingFolder].
 * Recordings are saved to ONE place at a time (see [RecordingLocation]): while a drive is signed in, no folder is picked,
 * and the user is told to sign out of the drive first.
 */
class RecordingFolderPicker : BaseHeadlessFragment() {

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder -> onPicked(folder) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            try {
                picker.launch(null)
            } catch (e: ActivityNotFoundException) {
                context?.let { Toast.makeText(it, R.string.record_folder_no_picker, Toast.LENGTH_LONG).show() }
                exit()
            }
        }
    }

    private fun onPicked(folder: Uri?) {
        val appContext = context?.applicationContext
        if (folder == null || appContext == null) {
            exit()
            return
        }
        // A drive was signed in to while the picker was open
        val drive = CloudDvr.provider(appContext)
        if (drive != null) {
            Toast.makeText(appContext, appContext.getString(R.string.recording_folder_signout_first, drive.title), Toast.LENGTH_LONG).show()
            exit()
            return
        }
        try {
            appContext.contentResolver.takePersistableUriPermission(
                    folder, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (e: Exception) {
            // The folder would stop working at the next restart of the phone, and recording is only available for a folder
            // that works (see RecordingSetup): it is not used
            Log.w(TAG, "Could not keep access to $folder", e)
            Toast.makeText(appContext, R.string.record_folder_no_access, Toast.LENGTH_LONG).show()
            exit()
            return
        }
        val previous = RecordingDestination.getFolder(appContext)
        RecordingDestination.setFolder(appContext, folder)
        // The system keeps only a limited number of folders: the one that is replaced is given back
        if (previous != null && previous != folder) RecordingDestination.release(appContext, previous)
        Toast.makeText(appContext, appContext.getString(R.string.record_folder_saved, RecordingDestination.describe(appContext)), Toast.LENGTH_LONG).show()
        // The recordings that waited in the storage of the app for a place to go to are taken to the folder now
        RecordingLocation.onFolderChosen(appContext)
        exit()
    }

    companion object {
        const val TAG = "VLC/RecordingFolderPicker"

        /**
         * Opens the folder picker for the recordings. While a drive is signed in it only tells the user to sign out of the
         * drive first: recordings are saved to one place at a time.
         */
        fun FragmentActivity.pickRecordingFolder() {
            if (isFinishing || isDestroyed) return
            val drive = CloudDvr.provider(this)
            if (drive != null) {
                AlertDialog.Builder(this)
                        .setMessage(getString(R.string.recording_folder_signout_first, drive.title))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                return
            }
            supportFragmentManager.beginTransaction().add(RecordingFolderPicker(), TAG).commitAllowingStateLoss()
        }
    }
}
