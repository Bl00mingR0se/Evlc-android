package org.videolan.vlc.addons.kodi

import android.content.Context
import android.util.Log
import java.io.File

private const val TAG = "VLC/KodiAddons"

/**
 * The Kodi add-ons of this app: the handler for the folder files/kodi/ in the private files of the app. This is the only part of
 * the Kodi area that knows Android; everything else is plain Kotlin.
 */
object KodiAddons {
    private const val DIR = "kodi"

    fun root(context: Context): File = File(context.applicationContext.filesDir, DIR)

    fun handler(context: Context): KodiAddonHandler = KodiAddonHandler(root(context), log = { text, error -> Log.w(TAG, text, error) })
}
