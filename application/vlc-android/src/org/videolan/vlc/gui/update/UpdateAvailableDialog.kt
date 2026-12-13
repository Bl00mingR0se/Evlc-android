package org.videolan.vlc.gui.update

import android.content.Context
import android.content.DialogInterface
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.vlc.R
import org.videolan.vlc.update.CheckResult
import org.videolan.vlc.update.ReleaseInfo
import org.videolan.vlc.update.ReleaseJson
import org.videolan.vlc.update.UpdateDownloader
import org.videolan.vlc.update.UpdateInstaller
import org.videolan.vlc.update.UpdateProblem
import org.videolan.vlc.update.UpdateSettings

/**
 * Tells that a newer build is published and offers to download and install it. The download is the one of Android's
 * download manager: it goes on when the dialog is hidden or the app is left (the download manager shows its own notice),
 * and a file that was downloaded completely before is offered for installing without downloading it again. The file is
 * checked (its size, and its SHA-256 when GitHub reports it) before it is handed to the installer of Android, which asks
 * the user to confirm and only takes a file signed with the same key as the app that runs.
 */
object UpdateAvailableDialog {
    private const val BAR_MAX = 1000
    private const val POLL_MS = 500L

    fun show(activity: AppCompatActivity, found: CheckResult.Available) {
        val release = found.release
        val ready = UpdateDownloader.readyFile(activity, release) != null
        val dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.evlc_update_dialog_title)
                .setMessage(message(activity, found))
                .setPositiveButton(if (ready) R.string.evlc_update_install else R.string.evlc_update_download, null)
                .setNegativeButton(R.string.evlc_update_later, null)
                .setNeutralButton(R.string.evlc_update_skip) { _, _ -> UpdateSettings.skip(activity, release.version.text) }
                .create()
        // The click is taken here, not by the builder, so that the dialog is closed by us after the checks
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                dialog.dismiss()
                if (!UpdateInstaller.mayInstall(activity)) {
                    Toast.makeText(activity, R.string.evlc_update_allow_install, Toast.LENGTH_LONG).show()
                    UpdateInstaller.openPermissionScreen(activity)
                } else if (ready) {
                    activity.lifecycleScope.launch { install(activity, release) }
                } else {
                    download(activity, release)
                }
            }
        }
        dialog.show()
    }

    /** The text that tells the user why a look for an update gave no answer */
    fun messageOf(problem: UpdateProblem): Int = when (problem) {
        UpdateProblem.NO_NETWORK -> R.string.evlc_update_failed_network
        UpdateProblem.RATE_LIMITED -> R.string.evlc_update_failed_rate
        UpdateProblem.NOT_FOUND -> R.string.evlc_update_failed_missing
        UpdateProblem.NO_APK -> R.string.evlc_update_failed_apk
        UpdateProblem.UNREADABLE -> R.string.evlc_update_failed_answer
    }

    private fun message(context: Context, found: CheckResult.Available): String {
        val release = found.release
        val published = if (release.publishedAt > 0L) {
            DateUtils.formatDateTime(context, release.publishedAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)
        } else {
            "-"
        }
        val size = Formatter.formatShortFileSize(context, release.asset.size)
        val text = StringBuilder(context.getString(R.string.evlc_update_dialog_message, release.version.text, found.installed, published, size))
        // What the release says it is: the first line of its notes
        val notes = ReleaseJson.firstLine(release.notes)
        if (notes.isNotEmpty()) text.append("\n\n").append(notes)
        return text.toString()
    }

    private fun download(activity: AppCompatActivity, release: ReleaseInfo) {
        val id = UpdateDownloader.start(activity, release, UpdateSettings.wifiOnly(activity))
        if (id == null) {
            Toast.makeText(activity, R.string.evlc_update_no_storage, Toast.LENGTH_LONG).show()
            return
        }
        showProgress(activity, release, id)
    }

    /** Shows how far the download is until it is done; "Hide" leaves it running in the background */
    private fun showProgress(activity: AppCompatActivity, release: ReleaseInfo, id: Long) {
        val padding = (24 * activity.resources.displayMetrics.density).toInt()
        val status = TextView(activity)
        status.text = activity.getString(R.string.evlc_update_waiting)
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal)
        bar.max = BAR_MAX
        bar.isIndeterminate = true
        val box = LinearLayout(activity)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(padding, padding / 2, padding, 0)
        box.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        box.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val dialog = AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.evlc_update_downloading_title, release.version.text))
                .setView(box)
                .setNegativeButton(R.string.evlc_update_cancel_download) { _, _ -> UpdateDownloader.cancel(activity, id) }
                .setNeutralButton(R.string.evlc_update_hide, null)
                .create()
        var watcher: Job? = null
        dialog.setOnDismissListener { watcher?.cancel() }
        dialog.show()
        watcher = activity.lifecycleScope.launch {
            while (true) {
                val progress = UpdateDownloader.progress(activity, id)
                when (progress.status) {
                    UpdateDownloader.Status.DONE -> {
                        dialog.setOnDismissListener(null)
                        dialog.dismiss()
                        install(activity, release)
                        return@launch
                    }
                    UpdateDownloader.Status.FAILED -> {
                        dialog.setOnDismissListener(null)
                        dialog.dismiss()
                        UpdateDownloader.cancel(activity, id)
                        Toast.makeText(activity, activity.getString(R.string.evlc_update_download_failed, progress.reason), Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    UpdateDownloader.Status.GONE -> {
                        // The download was removed in the notice of the download manager
                        dialog.setOnDismissListener(null)
                        dialog.dismiss()
                        return@launch
                    }
                    else -> {
                        if (progress.waitingForWifi) {
                            status.text = activity.getString(R.string.evlc_update_waiting_wifi)
                        } else if (progress.total > 0L) {
                            bar.isIndeterminate = false
                            bar.progress = (progress.done * BAR_MAX / progress.total).toInt()
                            status.text = activity.getString(R.string.evlc_update_downloading,
                                    Formatter.formatShortFileSize(activity, progress.done), Formatter.formatShortFileSize(activity, progress.total))
                        } else {
                            status.text = activity.getString(R.string.evlc_update_waiting)
                        }
                    }
                }
                delay(POLL_MS)
            }
        }
    }

    /** Checks the downloaded file and hands it to the installer of Android */
    private suspend fun install(activity: AppCompatActivity, release: ReleaseInfo) {
        val file = UpdateDownloader.fileOf(activity, release)
        val complete = file != null && withContext(Dispatchers.IO) { UpdateDownloader.isComplete(file, release) }
        if (file == null || !complete) {
            // What GitHub published and what arrived are not the same file: it is not installed
            UpdateDownloader.clean(activity)
            Toast.makeText(activity, R.string.evlc_update_file_wrong, Toast.LENGTH_LONG).show()
            return
        }
        if (!UpdateInstaller.install(activity, file)) Toast.makeText(activity, R.string.evlc_update_install_failed, Toast.LENGTH_LONG).show()
    }
}
