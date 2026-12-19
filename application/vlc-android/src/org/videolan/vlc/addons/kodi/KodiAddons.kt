package org.videolan.vlc.addons.kodi

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import java.io.File

private const val TAG = "VLC/KodiAddons"

/**
 * The Kodi add-ons of this app: the handler for the folder files/kodi/ in the private files of the app, the master switch, and the
 * name and size of a file that the user picked. This is the only part of the Kodi area that knows Android; everything else is
 * plain Kotlin.
 */
object KodiAddons {
    private const val DIR = "kodi"
    private const val PREFS = "evlc_kodi"
    private const val KEY_ON = "on"

    /** A file that the user picked: its name as the picker shows it (null when unknown) and its size (-1 when unknown) */
    class Picked(val name: String?, val size: Long)

    fun root(context: Context): File = File(context.applicationContext.filesDir, DIR)

    fun handler(context: Context): KodiAddonHandler = KodiAddonHandler(root(context), log = { text, error -> Log.w(TAG, text, error) })

    /** The master switch of More > Add-ons. It is off until the user turns it on, and nothing of the Kodi area does anything while it is off. */
    fun isOn(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, false)

    fun setOn(context: Context, on: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
    }

    /** Asks the provider of [uri] for the name and the size of the file. Slow providers exist: call this off the main thread. */
    fun describe(context: Context, uri: Uri): Picked {
        var name: String? = null
        var size = -1L
        try {
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            context.applicationContext.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameColumn >= 0 && !cursor.isNull(nameColumn)) name = cursor.getString(nameColumn)
                    val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
                }
            }
        } catch (e: Exception) {
            // a provider that refuses to say is a provider that does not say: the name stays unknown
            Log.w(TAG, "Could not read the name of the file", e)
        }
        return Picked(name ?: uri.lastPathSegment, size)
    }
}
