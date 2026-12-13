package org.videolan.vlc.update

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File

/**
 * Hands a downloaded APK to the installer of Android. The installer asks the user to confirm and only accepts an update of
 * this app that is signed with the same key as the app that runs, so a file that is not from the same builds is refused
 * there whatever was downloaded. Since Android 8 the user also has to allow the app to install apps once.
 */
object UpdateInstaller {
    private const val TAG = "VLC/UpdateInstall"
    private const val APK_TYPE = "application/vnd.android.package-archive"

    /** False when the user did not yet allow this app to install apps (Android 8 and later) */
    fun mayInstall(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return context.packageManager.canRequestPackageInstalls()
    }

    /** Opens the screen of Android where the user allows this app to install apps */
    fun openPermissionScreen(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName))
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "There is no screen for the permission to install apps", e)
        }
    }

    /** Opens the installer for [file]; false when that was not possible */
    fun install(context: Context, file: File): Boolean {
        val uri = try {
            FileProvider.getUriForFile(context, context.packageName + ".provider", file)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "The file is not in a folder that is shared", e)
            return false
        }
        val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, APK_TYPE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "There is no installer", e)
            false
        }
    }
}
