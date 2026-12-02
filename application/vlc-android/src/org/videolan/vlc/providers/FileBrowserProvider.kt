package org.videolan.vlc.providers

import android.content.Context
import android.hardware.usb.UsbDevice
import androidx.core.net.toUri
import androidx.lifecycle.Observer
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.util.AndroidUtil
import org.videolan.libvlc.util.MediaBrowser
import org.videolan.medialibrary.MLServiceLocator
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.medialibrary.media.DummyItem
import org.videolan.medialibrary.media.MediaLibraryItem
import org.videolan.resources.AndroidDevices
import org.videolan.tools.livedata.LiveDataset
import org.videolan.vlc.ExternalMonitor
import org.videolan.vlc.R
import org.videolan.vlc.VlcMigrationHelper
import org.videolan.vlc.gui.helpers.hf.StoragePermissionsDelegate
import org.videolan.vlc.gui.helpers.hf.getDocumentFiles
import org.videolan.vlc.repository.DirectoryRepository
import org.videolan.vlc.util.FileUtils
import java.io.File

open class FileBrowserProvider(
        context: Context,
        dataset: LiveDataset<MediaLibraryItem>,
        url: String?,
        private val filePicker: Boolean = false,
        private val showDummyCategory: Boolean = true,
        sort: Int,
        desc: Boolean
) : BrowserProvider(context, dataset, url, sort, desc), Observer<MutableList<UsbDevice>> {

    private var storagePosition = -1
    private var otgPosition = -1
    private var isObservingDevices = false
    private var storageObserver: Observer<Boolean>? = null

    init {
        fetch()
        // The storages list follows the mounted and unmounted storages
        if (url == null) ExternalMonitor.storageEvents.onEach {
            browseRoot()
            parseSubDirectories()
        }.launchIn(this)
    }

    override suspend fun browseRootImpl() {
        loading.postValue(true)
        storagePosition = -1
        otgPosition = -1

        val internalMemoryTitle = context.getString(R.string.internal_memory)
        val browserStorage = context.getString(R.string.browser_storages)

        val (devices, storageAccess) = withContext(coroutineContextProvider.IO) {
            var hasAccess = false
            val storages = DirectoryRepository.getInstance(context).getMediaDirectories()
            val list = mutableListOf<MediaLibraryItem>()
            if (!filePicker && showDummyCategory) list.add(DummyItem(browserStorage))

            for (mediaDirLocation in storages) {
                val file = File(mediaDirLocation)
                if (!file.exists() || !file.canRead()) continue
                hasAccess = true
                val directory = MLServiceLocator.getAbstractMediaWrapper(AndroidUtil.PathToUri(mediaDirLocation))
                directory.type = MediaWrapper.TYPE_DIR
                if (AndroidDevices.EXTERNAL_PUBLIC_DIRECTORY == mediaDirLocation) {
                    directory.setDisplayTitle(internalMemoryTitle)
                    storagePosition = list.size
                } else {
                    val deviceName = FileUtils.getStorageTag(directory.title)
                    if (deviceName != null) directory.setDisplayTitle(deviceName)
                    directory.addStateFlags(MediaLibraryItem.FLAG_STORAGE)
                }
                list.add(directory)
            }
            Pair(list, hasAccess)
        }

        if (AndroidUtil.isMarshMallowOrLater && !storageAccess && storageObserver == null) {
            val observer = Observer<Boolean> { granted ->
                if (granted == true) launch { browseRoot() }
            }
            storageObserver = observer
            StoragePermissionsDelegate.storageAccessGranted.observeForever(observer)
        }

        // For first launch, storage access may not already be granted
        if (!storageAccess) {
            loading.postValue(false)
            dataset.value = arrayListOf()
            return
        }

        if (VlcMigrationHelper.isLolliPopOrLater && !ExternalMonitor.devices.isEmpty()) {
            val otg = MLServiceLocator.getAbstractMediaWrapper("otg://".toUri()).apply {
                title = context.getString(R.string.otg_device_title)
                type = MediaWrapper.TYPE_DIR
            }
            otgPosition = devices.size
            devices.add(otg)
        }

        dataset.value = devices

        if (!isObservingDevices) {
            ExternalMonitor.devices.observeForever(this@FileBrowserProvider)
            isObservingDevices = true
        }

        loading.postValue(false)
        // no headers in root
        headers.clear()
    }

    override suspend fun requestBrowsing(url: String?, eventListener: MediaBrowser.EventListener, interact: Boolean) = withContext(coroutineContextProvider.IO) {
        initBrowser()
        mediabrowser?.let {
            it.changeEventListener(eventListener)
            if (url != null) it.browse(url.toUri(), getFlags(interact))
        }
    }

    override fun browse(url: String?) {
        when {
            url == "otg://" || url?.startsWith("content:") == true -> launch {
                loading.postValue(true)
                dataset.value = withContext(coroutineContextProvider.IO) {
                    @Suppress("UNCHECKED_CAST")
                    getDocumentFiles(context, url.toUri().path?.substringAfterLast(':') ?: "") as? MutableList<MediaLibraryItem> ?: mutableListOf()
                }
                loading.postValue(false)
            }
            url == "root" -> launch { browseRootImpl() }
            else -> super.browse(url)
        }
    }

    suspend fun browseByUrl(url: String): List<MediaWrapper> {
        return when {
            url == "otg://" || url.startsWith("content:") -> {
                val result = ArrayList<MediaWrapper>()
                val files = withContext(coroutineContextProvider.IO) {
                    @Suppress("UNCHECKED_CAST")
                    getDocumentFiles(context, url.toUri().path?.substringAfterLast(':') ?: "") as? MutableList<MediaLibraryItem> ?: mutableListOf()
                }.filterIsInstance<MediaWrapper>()

                result.addAll(files.filter { it.itemType == MediaWrapper.TYPE_MEDIA })
                files.filter { it.itemType == MediaWrapper.TYPE_DIR }.forEach {
                    result.addAll(browseByUrl(it.uri.toString()))
                }
                result.toList()
            }
            else -> super.browseUrl(url).filterIsInstance<MediaWrapper>()
        }
    }

    override fun release() {
        if (isObservingDevices) {
            ExternalMonitor.devices.removeObserver(this)
            isObservingDevices = false
        }
        storageObserver?.let {
            StoragePermissionsDelegate.storageAccessGranted.removeObserver(it)
            storageObserver = null
        }
        super.release()
    }

    override fun onChanged(list: MutableList<UsbDevice>) {
        val currentSize = dataset.value.size
        if (list.isNullOrEmpty()) {
            if (otgPosition in 0 until currentSize) {
                dataset.remove(otgPosition)
            }
            otgPosition = -1
        } else if (otgPosition == -1) {
            val otg = MLServiceLocator.getAbstractMediaWrapper("otg://".toUri()).apply {
                title = context.getString(R.string.otg_device_title)
                type = MediaWrapper.TYPE_DIR
            }
            val insertIndex = when {
                storagePosition in 0 until currentSize -> storagePosition + 1
                !filePicker && showDummyCategory && currentSize > 0 -> 1
                else -> currentSize
            }
            otgPosition = insertIndex
            dataset.add(otgPosition, otg)
        }
    }
}
