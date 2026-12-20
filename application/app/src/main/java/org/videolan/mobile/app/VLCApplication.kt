/*****************************************************************************
 * VLCApplication.ki
 *
 * Copyright © 2010-2020 VLC authors and VideoLAN
 *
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
 */
package org.videolan.mobile.app

import android.annotation.TargetApi
import android.app.Application
import android.content.res.Configuration
import android.os.Build
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.multidex.MultiDexApplication
import dagger.hilt.android.HiltAndroidApp
import org.videolan.libvlc.Dialog
import org.videolan.resources.DeviceCapabilityParser
import org.videolan.tools.BitmapCache
import org.videolan.vlc.ArtworkProvider
import org.videolan.vlc.media.chiptune.ChiptuneAudioRouter
import org.videolan.vlc.util.DialogDelegate

private const val TAG = "VLC/VLCApplication"

@HiltAndroidApp
class VLCApplication : MultiDexApplication(), Dialog.Callbacks by DialogDelegate, AppDelegate by AppSetupDelegate() {

    init {
        AppCompatDelegate.setCompatVectorFromResourcesEnabled(true)
    }

    @TargetApi(Build.VERSION_CODES.O)
    override fun onCreate() {
        // EVLC: the add-on worker processes only host their own code: no app setup, no libvlc, no notification channels,
        // and no Hilt component either (super.onCreate() builds it; nothing in a worker uses injection)
        if (isWorkerProcess()) return
        setupApplication()
        super.onCreate()
        // E-VLC: the music files that E-VLC renders itself (MIDI) are listed and opened as audio files by the file browser
        ChiptuneAudioRouter.registerExtensions()
        // E-VLC: the GPU and the video decoders are read once per Android build, off the main thread
        Thread({ DeviceCapabilityParser.warmUp(this) }, "EVLC-DeviceCapabilities").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    /** True in the processes of the add-on engine (the Python test, the isolated test services): ":python" and every ":evlc*" process */
    private fun isWorkerProcess(): Boolean {
        val name = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) Application.getProcessName()
            else java.io.File("/proc/self/cmdline").readText().substringBefore('\u0000')
        } catch (e: Exception) {
            return false
        }
        val suffix = name.substringAfter(':', "")
        return suffix == "python" || suffix.startsWith("evlc")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        appContextProvider.updateContext()
    }

    /**
     * Called when the overall system is running low on memory
     */
    override fun onLowMemory() {
        super.onLowMemory()
        Log.w(TAG, "System is running low on memory")
        BitmapCache.clear()
        ArtworkProvider.clear()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Log.w(TAG, "onTrimMemory, level: $level")
        BitmapCache.clear()
        ArtworkProvider.clear()
    }
}
