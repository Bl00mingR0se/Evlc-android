package org.videolan.vlc.recording

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.appcompat.app.AlertDialog
import org.videolan.vlc.R
import org.videolan.vlc.cloud.CloudDvr
import org.videolan.vlc.gui.preferences.EXTRA_OPEN_RECORDING
import org.videolan.vlc.gui.preferences.PreferencesActivity

/**
 * Recording and the DVR browser only exist once the user has set up, in the settings, where the recordings go: a folder,
 * or one Google Drive or OneDrive account. It is ONE place at a time ([RecordingLocation]): a drive that is signed in is
 * the place, and the folder is used again after the user signed out of it. Every way to start a recording and every way
 * in to the recordings asks [isDone] first, so that nothing is recorded to a place the user never chose.
 */
object RecordingSetup {

    /** A recordings folder was picked and the app still has the right to write to it */
    fun hasFolder(context: Context): Boolean {
        val folder = RecordingDestination.getFolder(context) ?: return false
        return context.contentResolver.persistedUriPermissions.any { it.uri == folder && it.isWritePermission }
    }

    /** A Google Drive or OneDrive account is signed in: it is the place that recordings are saved to */
    fun hasCloud(context: Context): Boolean = CloudDvr.isLinked(context)

    /** True when the user set up a folder, Google Drive or OneDrive: recording is available */
    fun isDone(context: Context): Boolean = hasCloud(context) || hasFolder(context)

    /** Tells the user that recording is not set up yet and offers the settings where it is done. */
    fun showRequired(context: Context) {
        AlertDialog.Builder(context)
                .setTitle(R.string.recording_setup_title)
                .setMessage(R.string.recording_setup_message)
                .setPositiveButton(R.string.recording_setup_open) { _, _ -> openSettings(context) }
                .setNegativeButton(R.string.cancel, null)
                .show()
    }

    /** Opens the settings screen where the folder, the Google Drive and the OneDrive are set up */
    fun openSettings(context: Context) {
        val intent = Intent(context, PreferencesActivity::class.java).putExtra(EXTRA_OPEN_RECORDING, true)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
