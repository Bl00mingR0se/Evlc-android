package org.videolan.vlc.recording

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.videolan.tools.AppScope
import org.videolan.vlc.R
import org.videolan.vlc.cloud.CloudDvr
import java.util.concurrent.TimeUnit

/**
 * Where the recordings are saved: exactly ONE place at a time, which is a folder on this phone, or one Google Drive or
 * OneDrive. Two places at once would show the same recording twice and make every screen that lists or moves
 * recordings guess which copy is the real one, so the rules are kept here, in one place, and the screens follow them:
 *
 *  - A drive is the save location as soon as it is signed in ([CloudDvr.isLinked]). To use a folder, or the other drive,
 *    the user signs out of that drive first: the folder picker and the sign-in refuse while a drive is signed in.
 *  - Signing in to a drive while a folder is set moves the recordings of the folder to the drive ([startMove]): each one
 *    is uploaded, checked in the drive, and only then deleted from the folder ([org.videolan.vlc.cloud.CloudUploadWorker]).
 *    When the folder holds no recording anymore, the app lets go of it ([finishMoveIfDone]). Files in the folder that are
 *    not DVR recordings are never touched.
 *  - With a drive as the save location a recording is not kept on the phone: it waits in the storage of the app until it
 *    is uploaded and checked, and is deleted from there then.
 *
 * Only DVR recordings are handled: MPEG transport stream files (`.ts`) with the name that E-VLC gives them, see
 * [DvrRecordings.isRecordingName].
 */
object RecordingLocation {

    /** [NONE]: recording is not set up. [FOLDER]: a folder on this phone. [CLOUD]: the Google Drive or OneDrive that is signed in. */
    enum class Kind { NONE, FOLDER, CLOUD }

    private const val MOVE_WORK = "recording-move-to-cloud"

    /** The one place the recordings go to now */
    fun kind(context: Context): Kind = when {
        CloudDvr.isLinked(context) -> Kind.CLOUD
        RecordingSetup.hasFolder(context) -> Kind.FOLDER
        else -> Kind.NONE
    }

    /** The name of that place for the screens that say where a recording goes: the drive, or the folder */
    fun describe(context: Context): String = when (kind(context)) {
        Kind.CLOUD -> CloudDvr.provider(context)?.title.orEmpty()
        Kind.FOLDER, Kind.NONE -> RecordingDestination.describe(context)
    }

    /**
     * A drive was just signed in to, so it is the save location from now on. A folder that was set is moved to it. A folder
     * that the app has no access to anymore can not be moved from: it is let go of.
     */
    fun onCloudLinked(context: Context) {
        val app = context.applicationContext
        if (!RecordingSetup.hasFolder(app) && RecordingDestination.getFolder(app) != null) RecordingDestination.clear(app)
        startMove(app)
    }

    /**
     * The user signed out of the drive: the move of the recordings to it stops. What was not moved yet stays where it is, and
     * goes to the place that the user chooses next.
     */
    fun onCloudUnlinked(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(MOVE_WORK)
    }

    /** A recordings folder was chosen: the recordings that waited in the storage of the app for a place are moved to it */
    fun onFolderChosen(context: Context) {
        val app = context.applicationContext
        AppScope.launch(Dispatchers.IO) { RecordingManager.recoverLeftovers(app) }
    }

    /**
     * Queues the move of everything that is saved on this phone to the signed-in drive ([RecordingMoveWorker]). It is
     * safe to ask again at any time: it only queues what is not queued yet, so it is also how an upload that gave up is retried.
     */
    fun startMove(context: Context) {
        val app = context.applicationContext
        if (!CloudDvr.isLinked(app)) return
        val request = OneTimeWorkRequestBuilder<RecordingMoveWorker>()
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                .build()
        WorkManager.getInstance(app).enqueueUniqueWork(MOVE_WORK, ExistingWorkPolicy.KEEP, request)
    }

    /**
     * The drive is the save location and the folder that was set holds no DVR recording anymore: the folder is not used
     * anymore (the app gives its access back). The folder itself, and what else is in it, stays as it is.
     * Nothing is concluded when a folder could not be read: "could not be read" is not "empty".
     */
    fun finishMoveIfDone(context: Context) {
        val app = context.applicationContext
        if (!CloudDvr.isLinked(app)) return
        if (RecordingDestination.getFolder(app) == null) return
        val left = DvrRecordings.savedLocally(app) ?: return
        if (left.isNotEmpty()) return
        val folder = RecordingDestination.describe(app)
        RecordingDestination.clear(app)
        toast(app, app.getString(R.string.recording_move_done, folder, CloudDvr.provider(app)?.title.orEmpty()))
    }

    private fun toast(context: Context, text: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }
}
