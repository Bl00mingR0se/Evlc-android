/*****************************************************************************
 * VLCInstance.java
 *
 * Copyright © 2011-2014 VLC authors and VideoLAN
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

package org.videolan.resources

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.videolan.libvlc.FactoryManager
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.interfaces.ILibVLC
import org.videolan.libvlc.interfaces.ILibVLCFactory
import org.videolan.libvlc.util.VLCUtil
import org.videolan.medialibrary.interfaces.Medialibrary
import org.videolan.resources.VLCInstance.init
import org.videolan.resources.util.VLCCrashHandler
import org.videolan.tools.SingletonHolder

object VLCInstance : SingletonHolder<ILibVLC, Context>({ init(it.applicationContext) }) {
    const val TAG = "VLC/UiTools/VLCInstance"

    /** This option carries a random value that is different for every set of options, so it is left out when two sets are compared. */
    private const val SESSION_OPTION = "--audiotrack-session-id"

    @SuppressLint("StaticFieldLeak")
    private lateinit var sLibVLC: ILibVLC

    private val libVLCFactory= FactoryManager.getFactory(ILibVLCFactory.factoryId) as ILibVLCFactory

    /** Lets only one [restart] run at a time, so two settings changes can never release or swap the same instance twice. */
    private val restartLock = Mutex()

    /** The options, without the session id, that the running instance was created with. */
    @Volatile
    private var activeOptions: List<String> = emptyList()

    private fun comparable(options: List<String>) = options.filterNot { it.startsWith(SESSION_OPTION) }

    private fun runningInstance(): ILibVLC? = if (::sLibVLC.isInitialized) sLibVLC else null

    @Throws(IllegalStateException::class)
    fun init(ctx: Context) : ILibVLC {
        Thread.setDefaultUncaughtExceptionHandler(VLCCrashHandler())

        if (!VLCUtil.hasCompatibleCPU(ctx)) {
            Log.e(TAG, VLCUtil.getErrorMsg())
            throw IllegalStateException("LibVLC initialisation failed: " + VLCUtil.getErrorMsg())
        }

        // TODO change LibVLC signature to accept a List instead of an ArrayList
        val options = VLCOptions.libOptions
        sLibVLC = libVLCFactory.getFromOptions(ctx, options)
        activeOptions = comparable(options)
        return sLibVLC
    }

    /**
     * Builds a new LibVLC instance after a setting that needs one (audio output, decoding, caching...) was changed.
     *
     * The new instance is created and handed to the medialibrary before the old one is released. The old code released first,
     * so the preparser and fetcher threads of the medialibrary, which keep running during a restart, could be left holding an
     * instance that was already gone, and a wrong reference count inside libvlc ends in an abort of the whole process.
     * Restarts run one at a time, and a restart that would build exactly the same instance is skipped.
     */
    @Throws(IllegalStateException::class)
    suspend fun restart() = withContext(Dispatchers.IO) {
        restartLock.withLock {
            val options = VLCOptions.libOptions
            val previous = runningInstance()
            if (previous != null && comparable(options) == activeOptions) {
                Log.i(TAG, "restart: the LibVLC options did not change, the running instance is kept")
                return@withLock
            }
            // Make before break: when the new instance cannot be built, the exception leaves the old one untouched and usable
            val fresh = libVLCFactory.getFromOptions(AppContextProvider.appContext, options)
            sLibVLC = fresh
            instance = fresh
            activeOptions = comparable(options)
            try {
                Medialibrary.getInstance().setLibVLCInstance((fresh as LibVLC).instance)
            } finally {
                // Released exactly once, and only after the medialibrary no longer needs it
                previous?.release()
            }
        }
    }

    fun testCompatibleCPU(context: Context): Boolean {
        return VLCUtil.hasCompatibleCPU(context)
    }
}
