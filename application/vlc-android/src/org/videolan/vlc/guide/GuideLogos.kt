package org.videolan.vlc.guide

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.videolan.tools.BitmapCache
import org.videolan.tools.HttpImageLoader

/** Loads the logos of the guides (a picture of the device) and of their channels (an address on the web). */
object GuideLogos {

    private const val TAG = "VLC/GuideLogos"

    /**
     * @param location a `content:` or `file:` URI, or an `http(s):` address
     * @param maxSize the larger side of the wanted picture in pixels, the picture is only ever scaled down by powers of 2
     * @param headers sent when the picture is at a web address: the user agent and the referrer of the playlist (see [GuideRepository.headersFor])
     * @return null when there is nothing to load or the picture can't be read
     */
    suspend fun load(context: Context, location: String?, maxSize: Int, headers: Map<String, String> = emptyMap()): Bitmap? {
        val text = location?.trim()
        if (text.isNullOrEmpty()) return null
        val scheme = Uri.parse(text).scheme?.lowercase()
        if (scheme == "http" || scheme == "https") return HttpImageLoader.downloadBitmap(text, headers)
        val key = "guide-logo:$maxSize:$text"
        BitmapCache.getBitmapFromMemCache(key)?.let { return it }
        val app = context.applicationContext
        val bitmap = withContext(Dispatchers.IO) { decode(app, Uri.parse(text), maxSize) }
        if (bitmap != null) BitmapCache.addBitmapToMemCache(key, bitmap)
        return bitmap
    }

    private fun decode(context: Context, uri: Uri, maxSize: Int): Bitmap? = try {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxSize && bounds.outHeight / (sample * 2) >= maxSize) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    } catch (e: Exception) {
        Log.w(TAG, "Could not read the logo $uri", e)
        null
    }
}
