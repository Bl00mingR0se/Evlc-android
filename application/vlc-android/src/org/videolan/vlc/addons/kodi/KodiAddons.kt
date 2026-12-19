package org.videolan.vlc.addons.kodi

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import org.videolan.vlc.cloud.TokenStore
import java.io.File

private const val TAG = "VLC/KodiAddons"

/**
 * The Kodi add-ons of this app: the handler for the folder files/kodi/ in the private files of the app, the master switch, the
 * optional GitHub token, and the name and size of a file that the user picked. This is the only part of the Kodi area that knows
 * Android; everything else is plain Kotlin.
 */
object KodiAddons {
    private const val DIR = "kodi"
    private const val PREFS = "evlc_kodi"
    private const val KEY_ON = "on"
    private const val TOKEN_NAME = "kodi_github_token"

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

    // ---- GitHub ----------------------------------------------------------------------------------------------------------

    /** The GitHub token of the user (kept encrypted with a key of the Android keystore), or null when there is none or it cannot be read */
    fun githubToken(context: Context): String? = KodiGithubToken.clean(TokenStore.get(context.applicationContext, TOKEN_NAME))

    /** What [setGithubToken] did */
    enum class TokenResult {
        /** The token is kept */
        SAVED,

        /** There is no token any more */
        REMOVED,

        /** The text cannot be a token: nothing was changed */
        NOT_A_TOKEN,

        /** The phone could not keep it (the key store failed): nothing was changed */
        NOT_KEPT
    }

    /**
     * Keeps [token] (null or an empty text removes the one that is kept). It may take a moment (the key store): not for the main
     * thread. Nothing of the text goes into a message, an exception text or the log.
     */
    fun setGithubToken(context: Context, token: String?): TokenResult {
        val app = context.applicationContext
        if (token == null || token.isBlank()) {
            TokenStore.remove(app, TOKEN_NAME)
            return TokenResult.REMOVED
        }
        val clean = KodiGithubToken.clean(token) ?: return TokenResult.NOT_A_TOKEN
        return try {
            TokenStore.put(app, TOKEN_NAME, clean)
            TokenResult.SAVED
        } catch (e: Exception) {
            Log.w(TAG, "The GitHub token could not be kept (" + e.javaClass.simpleName + ")")
            TokenResult.NOT_KEPT
        }
    }

    /** A fetcher for one import from GitHub, with the token of the user if there is one */
    fun githubFetcher(context: Context): KodiGithubFetcher =
        KodiGithubFetcher(KodiUrlConnectionClient(), token = githubToken(context))

    /** True when the connection that is in use is one that is paid by the amount (mobile data, a hotspot) */
    fun isMetered(context: Context): Boolean {
        return try {
            val manager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            manager?.isActiveNetworkMetered ?: false
        } catch (e: RuntimeException) {
            false
        }
    }
}
