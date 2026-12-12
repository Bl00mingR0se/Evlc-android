/*
 * ************************************************************************
 *  HttpImageLoader.kt
 * *************************************************************************
 * Copyright © 2020 VLC authors and VideoLAN
 * Author: Nicolas POMEPUY
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 * **************************************************************************
 *
 *
 */

package org.videolan.tools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.floor
import kotlin.math.max

/**
 * Loads the pictures that are at a web address (the cover of a song, the logo of a channel).
 *
 * E-VLC: a picture is downloaded once at a time whoever asks for it, over one connection that has time-outs, it may not
 * weigh more than [MAX_BYTES] (a playlist can point anywhere), and nothing is kept in memory but the scaled picture in
 * the [BitmapCache]. A picture that could not be loaded is not asked for again for [RETRY_AFTER_MS].
 */
object HttpImageLoader {

    private const val TAG = "VLC/HttpImageLoader"
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val RETRY_AFTER_MS = 5 * 60_000L
    private const val MAX_FAILED = 512

    /** The downloads in progress, one per address. An entry goes away when its download is over. */
    private val currentJobs = HashMap<String, Deferred<Bitmap?>>()
    private val jobsLocker = Mutex()

    /** The downloads run here, so that a caller that gives up (a row that scrolled away) does not stop what the others wait for */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The addresses that failed lately, and when: a list of logos that are gone is not asked for again at every scroll */
    private val failed = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > MAX_FAILED
    }

    /**
     * @param headers sent with the request (the user agent and the referrer that a provider asks for)
     * @return the picture, scaled down so that its larger side is 150dp at most, null when it can't be loaded
     */
    suspend fun downloadBitmap(imageUrl: String, headers: Map<String, String> = emptyMap()): Bitmap? {
        BitmapCache.getBitmapFromMemCache(imageUrl)?.let { return it }
        if (hasFailedLately(imageUrl)) return null
        // A picture that is being loaded is not loaded a second time: the callers wait for the same download
        val download = jobsLocker.withLock {
            currentJobs.getOrPut(imageUrl) { scope.async { load(imageUrl, headers) } }
        }
        return download.await()
    }

    private suspend fun load(imageUrl: String, headers: Map<String, String>): Bitmap? {
        try {
            val bitmap = fetch(imageUrl, headers)
            if (bitmap != null) BitmapCache.addBitmapToMemCache(imageUrl, bitmap) else markFailed(imageUrl)
            return bitmap
        } finally {
            // The entry goes away with the download, whatever happened: it holds the picture otherwise
            withContext(NonCancellable) { jobsLocker.withLock { currentJobs.remove(imageUrl) } }
        }
    }

    /** The picture at [imageUrl]: one connection, [MAX_BYTES] at most, decoded no larger than needed. Blocks, so it runs on an IO thread. */
    private fun fetch(imageUrl: String, headers: Map<String, String>): Bitmap? {
        val bytes = readBytes(imageUrl, headers) ?: return null
        val options = BitmapFactory.Options()
        options.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        // what was sent is not a picture
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        options.inJustDecodeBounds = false

        //limit image to 150dp for the larger size
        val ratio: Float = max(options.outHeight, options.outWidth).toFloat() / 150.dp.toFloat()
        if (ratio > 1) options.inSampleSize = floor(ratio).toInt()
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun readBytes(imageUrl: String, headers: Map<String, String>): ByteArray? {
        if (!imageUrl.startsWith("http://", ignoreCase = true) && !imageUrl.startsWith("https://", ignoreCase = true)) return null
        var connection: HttpURLConnection? = null
        try {
            val opened = URL(imageUrl).openConnection() as HttpURLConnection
            connection = opened
            opened.connectTimeout = CONNECT_TIMEOUT_MS
            opened.readTimeout = READ_TIMEOUT_MS
            for ((name, value) in headers) opened.setRequestProperty(name, value)
            if (opened.responseCode !in 200..299 || opened.contentLength > MAX_BYTES) return null
            return opened.inputStream.use { readLimited(it) }
        } catch (e: IOException) {
            // the address is not written: it can hold the account of the user
            Log.w(TAG, "Could not load a picture: ${e.javaClass.simpleName}")
            return null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Could not load a picture: ${e.javaClass.simpleName}")
            return null
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not load a picture: ${e.javaClass.simpleName}")
            return null
        } finally {
            connection?.disconnect()
        }
    }

    /** @return what [input] holds, null when it is more than [MAX_BYTES] */
    private fun readLimited(input: InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > MAX_BYTES) return null
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun hasFailedLately(imageUrl: String): Boolean = synchronized(failed) {
        val at = failed[imageUrl]
        if (at == null) {
            false
        } else if (SystemClock.elapsedRealtime() - at < RETRY_AFTER_MS) {
            true
        } else {
            failed.remove(imageUrl)
            false
        }
    }

    private fun markFailed(imageUrl: String) {
        synchronized(failed) { failed[imageUrl] = SystemClock.elapsedRealtime() }
    }
}
