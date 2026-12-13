package org.videolan.vlc.update

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * The daily look for a newer build, once the user turned it on in the settings of the updates. It tells about a newer
 * build once (with a notice), and not about a version the user chose to skip.
 */
class UpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        // Turned off after this one was queued
        if (!UpdateSettings.auto(context)) return Result.success()
        val outcome = GitHubReleaseChecker.check(context)
        UpdateSettings.markChecked(context)
        if (outcome is CheckResult.Available) {
            val version = outcome.release.version.text
            if (UpdateSettings.skipped(context) != version && UpdateSettings.notified(context) != version) {
                UpdateNotification.show(context, outcome)
                UpdateSettings.setNotified(context, version)
            }
        }
        // A look that failed (no network, GitHub asked to wait) is not tried again at once: tomorrow's look is the next one
        return Result.success()
    }
}

/** Queues the daily look, or cancels it, as the two switches of the settings of the updates say */
object UpdateScheduler {
    private const val WORK = "evlc-update-check"

    fun apply(context: Context) {
        val app = context.applicationContext
        val manager = WorkManager.getInstance(app)
        if (!UpdateSettings.auto(app)) {
            manager.cancelUniqueWork(WORK)
            return
        }
        val network = if (UpdateSettings.wifiOnly(app)) NetworkType.UNMETERED else NetworkType.CONNECTED
        val constraints = Constraints.Builder().setRequiredNetworkType(network).build()
        val request = PeriodicWorkRequestBuilder<UpdateWorker>(1, TimeUnit.DAYS).setConstraints(constraints).build()
        manager.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }
}
