package org.videolan.vlc.update

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import org.videolan.vlc.R

/**
 * Downloads the APK of a release with the download manager of Android, which keeps going when the app is left or the
 * network changes, shows its own notice and waits for Wi-Fi when the user asked for that. The file goes to the folder
 * "updates" in the files of the app on the phone's storage (nothing else can write there) and is deleted when the next one
 * is downloaded or when it is older than the build that runs.
 */
object UpdateDownloader {
    private const val DIRECTORY = "updates"

    enum class Status { WAITING, RUNNING, DONE, FAILED, GONE }

    /** [reason] is the reason code of the download manager, [done] and [total] are bytes ([total] is -1 until it is known) */
    class Progress(val status: Status, val done: Long, val total: Long, val reason: Int) {
        /** The download is queued until the phone is on Wi-Fi */
        val waitingForWifi get() = status == Status.WAITING && reason == DownloadManager.PAUSED_QUEUED_FOR_WIFI
    }

    private fun directory(context: Context): File? = context.getExternalFilesDir(null)?.let { File(it, DIRECTORY) }

    /** Where the file of [release] is saved to (it may not be there) */
    fun fileOf(context: Context, release: ReleaseInfo): File? = directory(context)?.let { File(it, release.asset.name) }

    /** The file of [release] when it is on the phone and is as big as GitHub says: the download was finished before */
    fun readyFile(context: Context, release: ReleaseInfo): File? {
        val file = fileOf(context, release) ?: return null
        return if (file.isFile && file.length() == release.asset.size) file else null
    }

    /** Starts the download and returns its number, or null when the phone has no place to save it to */
    fun start(context: Context, release: ReleaseInfo, wifiOnly: Boolean): Long? {
        val folder = directory(context) ?: return null
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return null
        // The older files go first: an APK is big
        clean(context)
        folder.mkdirs()
        val request = DownloadManager.Request(Uri.parse(release.asset.url))
                .setTitle(context.getString(R.string.evlc_update_download_title, release.version.text))
                .setDescription(context.getString(R.string.evlc_update_download_description))
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setAllowedOverMetered(!wifiOnly)
                .setAllowedOverRoaming(false)
                .setDestinationInExternalFilesDir(context, null, DIRECTORY + "/" + release.asset.name)
        return try {
            manager.enqueue(request)
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    fun progress(context: Context, id: Long): Progress {
        val gone = Progress(Status.GONE, 0L, -1L, 0)
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return gone
        val cursor = manager.query(DownloadManager.Query().setFilterById(id)) ?: return gone
        return cursor.use {
            if (it.moveToFirst()) {
                val code = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val done = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                val reason = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                val status = when (code) {
                    DownloadManager.STATUS_SUCCESSFUL -> Status.DONE
                    DownloadManager.STATUS_FAILED -> Status.FAILED
                    DownloadManager.STATUS_RUNNING -> Status.RUNNING
                    else -> Status.WAITING
                }
                Progress(status, done, total, reason)
            } else {
                gone
            }
        }
    }

    /** Stops the download and removes what was saved of it */
    fun cancel(context: Context, id: Long) {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return
        manager.remove(id)
        clean(context)
    }

    /** Deletes the files of earlier downloads */
    fun clean(context: Context) {
        val folder = directory(context) ?: return
        folder.listFiles()?.forEach { it.delete() }
    }

    /**
     * Deletes the downloaded files that are not newer than the build that runs: they were installed (or are of no use).
     * Called when the settings of the updates are opened.
     */
    fun cleanInstalled(context: Context, running: BuildVersion?) {
        val folder = directory(context) ?: return
        folder.listFiles()?.forEach { file ->
            val version = BuildVersion.parse(file.name)
            if (version == null || running == null || version <= running) file.delete()
        }
    }

    /** True when the file is as big as GitHub says and, when GitHub reports the SHA-256 of it, it is the same */
    fun isComplete(file: File, release: ReleaseInfo): Boolean {
        if (!file.isFile || file.length() != release.asset.size) return false
        val expected = release.asset.sha256 ?: return true
        return sha256(file) == expected
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { String.format(Locale.ROOT, "%02x", it) }
    }
}
