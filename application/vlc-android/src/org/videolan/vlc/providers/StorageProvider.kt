/*****************************************************************************
 * StorageProvider.kt
 *****************************************************************************
 * Copyright © 2018 VLC authors and VideoLAN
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
 *****************************************************************************/

package org.videolan.vlc.providers

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import kotlinx.coroutines.withContext
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.MediaBrowser
import org.videolan.medialibrary.interfaces.Medialibrary
import org.videolan.medialibrary.media.MediaLibraryItem
import org.videolan.medialibrary.media.Storage
import org.videolan.resources.AndroidDevices
import org.videolan.tools.livedata.LiveDataset
import org.videolan.vlc.R
import org.videolan.vlc.repository.DirectoryRepository
import java.io.File

class StorageProvider(
        context: Context,
        dataset: LiveDataset<MediaLibraryItem>,
        url: String?
) : FileBrowserProvider(context, dataset, url, false, sort = Medialibrary.SORT_FILENAME, desc = false) {

    // the ML doesn't index hidden files. no need to display them here
    override fun getFlags(interact: Boolean) = if (interact) MediaBrowser.Flag.NoSlavesAutodetect else 0

    override suspend fun browseRootImpl() {
        loading.postValue(true)
        val internalMemoryTitle = context.getString(R.string.internal_memory)

        val storagesList = withContext(coroutineContextProvider.IO) {
            val repo = DirectoryRepository.getInstance(context)
            val storages = repo.getMediaDirectories()
            val customDirectories = repo.getCustomDirectories()
            val list = ArrayList<MediaLibraryItem>()

            for (mediaDirLocation in storages) {
                if (mediaDirLocation.isEmpty()) continue
                val file = File(mediaDirLocation)
                if (!file.exists() || !file.canRead()) continue
                val storage = Storage(Uri.fromFile(file))
                if (AndroidDevices.EXTERNAL_PUBLIC_DIRECTORY == mediaDirLocation) {
                    storage.name = internalMemoryTitle
                }
                list.add(storage)
            }

            customLoop@ for (customDir in customDirectories) {
                val customPath = customDir.path
                if (customPath.isEmpty()) continue
                for (mediaDirLocation in storages) {
                    if (mediaDirLocation.isEmpty()) continue
                    val normalizedPrefix = if (mediaDirLocation.endsWith('/')) mediaDirLocation else "$mediaDirLocation/"
                    if (customPath == mediaDirLocation || customPath.startsWith(normalizedPrefix)) {
                        continue@customLoop
                    }
                }
                val uri = if (customPath.contains("://")) {
                    customPath.toUri()
                } else {
                    val file = File(customPath)
                    if (!file.exists() || !file.canRead()) continue@customLoop
                    Uri.fromFile(file)
                }
                list.add(Storage(uri))
            }
            list
        }

        dataset.value = storagesList
        headers.clear()
        loading.postValue(false)
    }

    override fun getDescription(folderCount: Int, mediaFileCount: Int): String {
        val res = context.resources
        return if (folderCount > 0) {
            res.getQuantityString(R.plurals.subfolders_quantity, folderCount, folderCount)
        } else {
            res.getString(R.string.nosubfolder)
        }
    }

    override fun listLocalChildren(url: String): List<MediaLibraryItem> {
        if (!url.startsWith("file://")) return emptyList()
        val path = Uri.decode(url.removePrefix("file://"))
        val dir = File(path)
        val children = dir.listFiles() ?: return emptyList()
        if (!dir.exists() || !dir.canRead()) return emptyList()
        val result = ArrayList<MediaLibraryItem>()
        for (child in children) {
            if (!child.isDirectory || child.name.startsWith(".")) continue
            result.add(Storage(Uri.fromFile(child)))
        }
        return result
    }

    override suspend fun findMedia(media: IMedia): MediaLibraryItem? {
        val uri = media.uri
        val isDir = media.type == IMedia.Type.Directory ||
            (uri?.scheme == "file" && uri.path?.let { File(it).isDirectory } == true)
        media.release()
        return if (isDir && uri != null) Storage(uri) else null
    }

    override fun computeHeaders(value: List<MediaLibraryItem>) {}
}
