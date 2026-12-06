package org.videolan.vlc.util

import android.net.Uri
import android.os.Bundle
import android.util.Log
import kotlinx.coroutines.CancellationException

/**
 * Guards for what comes from outside the app: the intents and the links of other apps (a file manager, Jellyfin,
 * Stremio, a launcher shortcut, a `vlc://` link, a share), and the resume data that is read back from the settings
 * and the medialibrary. Such data may be missing, of another type than documented, malformed or out of date, and the
 * parsing of it must not take the app down: what cannot be read is logged under [TAG] and replaced by a safe default
 * (no address, no extra, the start of the media).
 */
object IntentGuard {
    const val TAG = "VLC/IntentGuard"

    /** No resume position is longer than a week */
    private const val MAX_RESUME_MS = 7L * 24L * 60L * 60L * 1000L

    /** A resume position that is further than this beyond the length of the media is not the one of this media */
    private const val BEYOND_LENGTH_MS = 60_000L

    /**
     * Runs [block] and gives [fallback] instead of its result when it throws: the failure is logged, [what] says what
     * was being done. The cancellation of a coroutine goes through.
     */
    inline fun <T> orElse(what: String, fallback: T, block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "$what failed (${e.javaClass.simpleName}: ${e.message}), going on without it")
        fallback
    }

    /**
     * What can be written in the log of an address: the scheme and the host. The path and the query are left out, they
     * can hold a key or a token.
     */
    fun describe(uri: Uri?): String {
        if (uri == null) return "no address"
        return try {
            "${uri.scheme}://${uri.host.orEmpty()}"
        } catch (e: Exception) {
            "an unreadable address"
        }
    }

    /** The number in [text], null when there is none (missing, empty, not a number). */
    fun id(text: String?): Long? = text?.trim()?.toLongOrNull()

    /** The address in [text], null when it is missing or empty. [Uri.parse] accepts any text. */
    fun parseUri(text: String?): Uri? = text?.trim()?.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) }

    /**
     * An address given in the extra [key], that apps give as a [Uri] or as a text.
     * @return null when there is none, or it is neither
     */
    @Suppress("DEPRECATION")
    fun uriExtra(extras: Bundle?, key: String): Uri? {
        val value = try {
            extras?.get(key)
        } catch (e: Exception) {
            // An extra of a class of the other app cannot be read here
            Log.w(TAG, "The extra $key cannot be read (${e.javaClass.simpleName})")
            null
        }
        return when (value) {
            is Uri -> value
            is String -> parseUri(value)
            else -> {
                if (value != null) Log.w(TAG, "The extra $key is not an address but a ${value.javaClass.simpleName}")
                null
            }
        }
    }

    /**
     * A time in milliseconds given in the extra [key], that apps give as a Long, an Int, a decimal number or a text.
     * @return 0 when there is none or it cannot be read
     */
    @Suppress("DEPRECATION")
    fun timeExtra(extras: Bundle?, key: String): Long {
        val value = try {
            extras?.get(key)
        } catch (e: Exception) {
            Log.w(TAG, "The extra $key cannot be read (${e.javaClass.simpleName})")
            null
        }
        return when (value) {
            is Long -> value
            is Int -> value.toLong()
            is Double -> if (value.isNaN() || value.isInfinite()) 0L else value.toLong()
            is Float -> if (value.isNaN() || value.isInfinite()) 0L else value.toLong()
            is String -> value.trim().toLongOrNull() ?: 0L
            else -> 0L
        }
    }

    /**
     * A resume position that can be trusted: a position that is negative, longer than a week, or beyond the end of the
     * media ([length], 0 when it is not known) is not the position of this media, which then starts from 0:00.
     *
     * @param what what the position is, for the log
     */
    fun resumeTime(time: Long, length: Long, what: String = "resume position"): Long {
        if (time <= 0L) return 0L
        if (time > MAX_RESUME_MS || (length > 0L && time > length + BEYOND_LENGTH_MS)) {
            Log.w(TAG, "The $what of $time ms is not valid for a media of $length ms: the media starts from 0:00")
            return 0L
        }
        return time
    }
}
