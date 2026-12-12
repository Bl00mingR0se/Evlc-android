/*******************************************************************************
 *  StreamsModel.kt
 * ****************************************************************************
 * Copyright © 2018-2019 VLC authors and VideoLAN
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
 ******************************************************************************/

package org.videolan.vlc.viewmodels

import android.content.Context
import android.util.Log
import androidx.databinding.ObservableField
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.interfaces.Medialibrary
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.tools.CoroutineContextProvider
import org.videolan.vlc.BuildConfig
import org.videolan.vlc.PlaybackService
import org.videolan.vlc.util.DummyMediaWrapperProvider
import org.videolan.vlc.util.EmptyPBSCallback
import org.videolan.vlc.util.StreamDeletions

class StreamsModel(context: Context, private val showDummy: Boolean = false, coroutineContextProvider: CoroutineContextProvider = CoroutineContextProvider()) : MedialibraryModel<MediaWrapper>(context, coroutineContextProvider) {
    val observableSearchText = ObservableField<String>()
    var service: PlaybackService? = null

    private val serviceCb = object : PlaybackService.Callback by EmptyPBSCallback {
        override fun update() = refresh()
    }

    init {
        if (medialibrary.isStarted) refresh() else viewModelScope.launch { updateList() }
        PlaybackService.serviceFlow.onEach { onServiceChanged(it) }
                .onCompletion { onServiceChanged(null) }
                .launchIn(viewModelScope)
        loading.postValue(true)
    }

    override suspend fun updateList() {
        dataset.value = withContext(coroutineContextProvider.Default) {
            // a stream that the user deleted and that waits for the end of the time to undo it is not shown
            medialibrary.history(Medialibrary.HISTORY_TYPE_NETWORK).filterNot { StreamDeletions.isPending(it.id) }.toMutableList()
                    .also {
                        if (showDummy) it.add(0, DummyMediaWrapperProvider.getDummyMediaWrapper(-1))
                        loading.postValue(!medialibrary.isStarted)
                    }
        }

    }

    fun rename(media: MediaWrapper, name: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { media.rename(name) }
            refresh()
        }
    }

    /**
     * Deletes the stream from the history, unless [undoDelete] is called in the next seconds. The list does not show it from now.
     * The deletion does not depend on this model: see [StreamDeletions].
     */
    fun delete(media: MediaWrapper) {
        StreamDeletions.schedule(media)
        refresh()
    }

    /** The user chose to undo [delete]: the stream stays in the history, and the list shows it again */
    fun undoDelete(media: MediaWrapper) {
        StreamDeletions.cancel(media)
        refresh()
    }

    private fun onServiceChanged(service: PlaybackService?) {
        if (this.service == service) return
        if (service != null) {
            service.addCallback(serviceCb)
            this.service = service
        } else {
            this.service?.apply { removeCallback(serviceCb) }
            this.service = null
        }
    }

    class Factory(private val context: Context, private val showDummy: Boolean = false) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return StreamsModel(context.applicationContext, showDummy) as T
        }
    }
}