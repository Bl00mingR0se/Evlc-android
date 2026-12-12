/*
 * E-VLC
 *
 *  This program is free software; you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation; either version 2 of the License, or
 *  (at your option) any later version.
 */

package org.videolan.vlc.media.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * The plan of the new tries of a live stream (an IPTV channel, a radio) that broke: the connection dropped, the
 * provider answered 403, 404 or 5xx for a moment, the stream stopped sending. Each new try waits twice as long as the
 * one before it (1 s, 2 s, 4 s, 8 s, 16 s, then 30 s) and there are [MAX_ATTEMPTS] of them. A stream that moved without
 * a stop for [STABLE_AFTER_MS] before it broke starts again with the first wait; a stream that never gets going is not
 * asked for forever.
 *
 * It only counts, it does not know the player: [PlayerEventHandler] uses it. The times are milliseconds of a clock that
 * only goes forward.
 */
internal class ReconnectPolicy(
        private val firstWaitMs: Long = FIRST_WAIT_MS,
        private val maxWaitMs: Long = MAX_WAIT_MS,
        private val maxAttempts: Int = MAX_ATTEMPTS,
        private val stableAfterMs: Long = STABLE_AFTER_MS,
        private val gapMs: Long = PROGRESS_GAP_MS
) {
    private var key: String? = null
    private var attempts = 0
    private var movingSince = NOT_MOVING
    private var movedAt = 0L

    /**
     * The picture or the sound of the stream [key] moved forward at [now] (the player tells the time of the playback
     * several times a second). Only a stream that moves counts as one that works: connecting and filling the buffer do not.
     */
    @Synchronized
    fun onProgress(key: String, now: Long) {
        if (key != this.key) {
            this.key = key
            attempts = 0
            movingSince = NOT_MOVING
        }
        // A pause in the movement is the end of one run, the next movement starts another
        if (movingSince == NOT_MOVING || now - movedAt > gapMs) movingSince = now
        movedAt = now
    }

    /**
     * The stream [key] broke.
     * @return the milliseconds to wait before it is asked for again, null when it has been tried enough
     */
    @Synchronized
    fun nextWait(key: String): Long? {
        if (key != this.key) {
            this.key = key
            attempts = 0
        }
        // It moved without a stop for a while before it broke: this is a new break, not one more try of the same
        if (movingSince != NOT_MOVING && movedAt - movingSince >= stableAfterMs) attempts = 0
        movingSince = NOT_MOVING
        if (attempts >= maxAttempts) {
            // The next time the user plays it, it starts from the beginning
            this.key = null
            attempts = 0
            return null
        }
        val wait = minOf(maxWaitMs, firstWaitMs shl attempts)
        attempts++
        return wait
    }

    /** The first try of a series: the user is told that the stream is asked for again */
    @Synchronized
    fun isFirstTry(): Boolean = attempts == 1

    @Synchronized
    fun reset() {
        key = null
        attempts = 0
        movingSince = NOT_MOVING
        movedAt = 0L
    }

    companion object {
        const val FIRST_WAIT_MS = 1_000L
        const val MAX_WAIT_MS = 30_000L
        const val MAX_ATTEMPTS = 6
        const val STABLE_AFTER_MS = 20_000L
        const val PROGRESS_GAP_MS = 5_000L
        private const val NOT_MOVING = -1L
    }
}

/**
 * The live channels that the guide started. A channel that ends is a channel that broke (the provider cut it), while a
 * stream that somebody opened by hand and that ends may be a file that came to its end: only the channels are asked
 * for again when they end.
 */
internal object LiveChannels {
    private const val MAX = 128
    private val addresses = LinkedHashSet<String>()

    @Synchronized
    fun add(uri: Uri) {
        val text = uri.toString()
        addresses.remove(text)
        addresses.add(text)
        // the oldest ones go first
        while (addresses.size > MAX) {
            val oldest = addresses.iterator()
            oldest.next()
            oldest.remove()
        }
    }

    @Synchronized
    fun contains(uri: Uri?): Boolean = uri != null && addresses.contains(uri.toString())
}

/** Is there a network that reaches the internet right now? When Android does not tell, there is one. */
internal fun isOnline(context: Context): Boolean {
    val manager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
    return try {
        val network = manager.activeNetwork
        if (network == null) {
            false
        } else {
            manager.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }
    } catch (e: RuntimeException) {
        true
    }
}

/**
 * Tells when the network that the device uses changed (Wi-Fi to mobile data and back, or the network came back after it
 * was gone): the connection of a stream that was open on the old network is dead, but libvlc finds out late, after the
 * time-out of the connection. A change is reported at once, so that the stream is asked for again at once.
 * Only the network that Android chose as the default one counts. Needs Android 7, before it nothing is reported.
 */
internal class NetworkHandoffWatcher(context: Context, private val onHandoff: () -> Unit) {
    private val manager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private var callback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var current: Network? = null

    @Volatile
    private var seen = false

    @Synchronized
    fun start() {
        if (callback != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        register()
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun register() {
        val connectivity = manager ?: return
        val watcher = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val before = current
                current = network
                // the first network that is seen is the one that the stream already uses
                val changed = seen && before != network
                seen = true
                if (changed) onHandoff()
            }

            override fun onLost(network: Network) {
                if (network == current) current = null
            }
        }
        try {
            connectivity.registerDefaultNetworkCallback(watcher)
            callback = watcher
        } catch (e: RuntimeException) {
            // no right to ask, or too many callbacks are registered: the streams are still brought back by their errors
            Log.w(TAG, "Could not watch the network", e)
        }
    }

    @Synchronized
    fun stop() {
        val watcher = callback ?: return
        callback = null
        current = null
        seen = false
        try {
            manager?.unregisterNetworkCallback(watcher)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not stop watching the network", e)
        }
    }

    private companion object {
        const val TAG = "VLC/NetworkHandoff"
    }
}
