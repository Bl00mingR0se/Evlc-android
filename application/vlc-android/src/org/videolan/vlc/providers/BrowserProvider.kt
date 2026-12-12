/*****************************************************************************
 * BrowserProvider.kt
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
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.text.format.Formatter
import android.util.Log
import androidx.collection.SimpleArrayMap
import androidx.core.net.toUri
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ObsoleteCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.actor
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.MediaBrowser
import org.videolan.libvlc.util.MediaBrowser.EventListener
import org.videolan.medialibrary.MLServiceLocator
import org.videolan.medialibrary.interfaces.Medialibrary
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.medialibrary.media.MediaLibraryItem
import org.videolan.medialibrary.media.Storage
import org.videolan.resources.VLCInstance
import org.videolan.resources.util.HeaderProvider
import org.videolan.tools.AppScope
import org.videolan.tools.BROWSER_SHOW_ONLY_MULTIMEDIA
import org.videolan.tools.CoroutineContextProvider
import org.videolan.tools.DependencyProvider
import org.videolan.tools.Settings
import org.videolan.tools.livedata.LiveDataset
import org.videolan.vlc.R
import org.videolan.vlc.util.DialogDelegate
import org.videolan.vlc.util.ModelsHelper
import org.videolan.vlc.util.TextUtils
import org.videolan.vlc.util.ascComp
import org.videolan.vlc.util.descComp
import org.videolan.vlc.util.determineMaxNbOfDigits
import org.videolan.vlc.util.fileReplacementMarker
import org.videolan.vlc.util.folderReplacementMarker
import org.videolan.vlc.util.getFilenameAscComp
import org.videolan.vlc.util.getFilenameDescComp
import org.videolan.vlc.util.getTvAscComp
import org.videolan.vlc.util.getTvDescComp
import org.videolan.vlc.util.isBrowserMedia
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

const val TAG = "VLC/BrowserProvider"

abstract class BrowserProvider(val context: Context, val dataset: LiveDataset<MediaLibraryItem>, val url: String?, var sort:Int, var desc:Boolean) : CoroutineScope, HeaderProvider() {

    override val coroutineContext = Dispatchers.Main.immediate + SupervisorJob()
    val loading = MutableLiveData<Boolean>().apply { value = false }

    /**
     * True once the last listing of a remote location was given up because the server did not answer for [BROWSE_IDLE_TIMEOUT_MS]
     * (libvlc waits for ever for a server that does not answer). The screen then shows that, with a way to try again.
     */
    val noAnswer = MutableLiveData<Boolean>().apply { value = false }

    var mediabrowser: MediaBrowser? = null

    val coroutineContextProvider: CoroutineContextProvider
    private var parsingJob : Job? = null
    private var discoveryJob : Job? = null

    private val foldersContentMap = SimpleArrayMap<MediaLibraryItem, MutableList<MediaLibraryItem>>()
    private var showOnlyMultimedia = Settings.getInstance(context).getBoolean(BROWSER_SHOW_ONLY_MULTIMEDIA, false)

    val descriptionUpdate = MutableLiveData<Pair<Int, String>>()
    internal val medialibrary = Medialibrary.getInstance()
    fun isComparatorAboutFilename() = when {
        Settings.showTvUi && sort == Medialibrary.SORT_ALPHA && desc -> false
        Settings.showTvUi && sort == Medialibrary.SORT_ALPHA && !desc -> false
        sort == Medialibrary.SORT_ALPHA && desc -> false
        sort == Medialibrary.SORT_ALPHA && !desc -> false
        (sort == Medialibrary.SORT_FILENAME || sort == Medialibrary.SORT_DEFAULT) && desc -> true
        else -> true
    }
    fun getComparator(nbOfDigits: Int): Comparator<MediaLibraryItem>? = when {
            Settings.showTvUi && sort in arrayOf(Medialibrary.SORT_ALPHA, Medialibrary.SORT_DEFAULT) && desc -> getTvDescComp(Settings.tvFoldersFirst)
            Settings.showTvUi && sort in arrayOf(Medialibrary.SORT_ALPHA, Medialibrary.SORT_DEFAULT) && !desc -> getTvAscComp(Settings.tvFoldersFirst)
            url != null && url.toUri().scheme == "upnp" -> null
            sort == Medialibrary.SORT_ALPHA && desc -> descComp
            sort == Medialibrary.SORT_ALPHA && !desc -> ascComp
            (sort == Medialibrary.SORT_FILENAME || sort == Medialibrary.SORT_DEFAULT) && desc -> getFilenameDescComp(nbOfDigits)
            else -> getFilenameAscComp(nbOfDigits)
        }

    init {
        registerCreator { CoroutineContextProvider() }
        coroutineContextProvider = get(this)
    }

    private val completionHandler : CompletionHandler = object : CompletionHandler {
        override fun invoke(cause: Throwable?) {
            if (mediabrowser != null) AppScope.launch(coroutineContextProvider.IO) { releaseBrowser() }
        }
    }

    @OptIn(ObsoleteCoroutinesApi::class)
    private val browserActor = actor<BrowserAction>(capacity = Channel.UNLIMITED, onCompletion = completionHandler) {
        for (action in channel) if (isActive) {
            when (action) {
                is Browse -> browseImpl(action.url)
                BrowseRoot -> browseRootImpl()
                Refresh -> {
                    if (url != null) refreshImpl()
                    else browseImpl()
                }
                is ParseSubDirectories -> parseSubDirectoriesImpl(action.list)
                ClearListener -> withContext(coroutineContextProvider.IO) { mediabrowser?.changeEventListener(null) }
                Release -> withContext(coroutineContextProvider.IO) { releaseBrowser() }
                is BrowseUrl -> action.deferred.complete(browseUrlImpl(action.url))
            }
        }
    }

    protected open fun initBrowser() {
        if (mediabrowser == null) {
            // Instantiate per-provider MediaBrowser directly instead of sharing a global
            // DependencyProvider singleton across concurrent BrowserProvider instances.
            mediabrowser = MediaBrowser(VLCInstance.getInstance(context), null, browserHandler)
            if (!showOnlyMultimedia) mediabrowser?.setIgnoreFileTypes(".")
        }
    }

    /**
     * Releases the media browser exactly once. The browser is taken out of the field before it is released: two paths (the
     * Release action and the end of the actor) each released the browser they found there, so a late one could release the
     * same instance a second time.
     */
    private fun releaseBrowser() {
        val browser = synchronized(this) {
            mediabrowser.also { mediabrowser = null }
        } ?: return
        try {
            browser.release()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to release the media browser", e)
        }
    }

    protected abstract suspend fun requestBrowsing(url: String?, eventListener: EventListener, interact : Boolean) : Unit?

    open fun fetch() {
        val list by lazy(LazyThreadSafetyMode.NONE) { prefetchLists[url] }
        when {
            url === null -> {
                browseRoot()
                parseSubDirectories()
            }
            !list.isNullOrEmpty() -> {
                dataset.value = list ?: return
                prefetchLists.remove(url)
                computeHeaders(list!!)
                parseSubDirectories()
            }
            else -> browse(url)
        }
    }

    protected open fun browse(url: String? = null) {
        if (url != null ) {
            noAnswer.postValue(false)
            loading.postValue(true)
        }
        browserActor.post(Browse(url))
    }

    protected open suspend fun browseImpl(url: String? = null) {
        if (url == null) coroutineScope {
            discoveryJob = launch(coroutineContextProvider.Main) { filesFlow(url).collect { findMedia(it)?.let { item -> addMedia(item) } } }
        } else {
            val silence = AtomicBoolean(false)
            val files = listItems(url, silence = silence).toMutableList()
            sort(files)
            dataset.value = files
            computeHeaders(files)
            if (silence.get()) noAnswer.postValue(true)
            parseSubDirectories(files)
        }
        if (url != null ) loading.postValue(false)
    }

    /**
     * Sort the files using the comparator. If the comparator is null (UPnP) it keeps the
     * files order (or reverse it in desc mode)
     *
     * @param files the files to sort
     */
    fun sort(files: MutableList<MediaLibraryItem>) {
        getComparator(if (isComparatorAboutFilename()) files.determineMaxNbOfDigits() else 0)?.let { files.apply { this.sortWith(it) } } ?: if (desc) files.apply { reverse() } else { }
    }

    suspend fun browseUrl(url: String): List<MediaLibraryItem> {
        val deferred = CompletableDeferred<List<MediaLibraryItem>>()
        browserActor.post(BrowseUrl(url, deferred))
        return deferred.await()
    }

    private suspend fun browseUrlImpl(url: String): List<MediaLibraryItem> {
        // libvlc reports nothing for local folders: read them directly, so that adding a local
        // folder to the play queue or to a playlist finds its media
        // Every media of the flow carries a reference taken in onMediaAdded: it is given back here once it is wrapped, also
        // when one of them cannot be wrapped (they were never released on this path, nor in upstream VLC for Android 3.7.2)
        val children = filesFlow(url).toList().mapNotNull { media ->
            try {
                wrapMedia(media)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to generate the media wrapper. It usually happen when the IMedia fields have some encoding issues", e)
                null
            } finally {
                media.release()
            }
        }.ifEmpty { listLocalChildren(url).filterIsInstance<MediaWrapper>() }
        val medias = ArrayList<MediaLibraryItem>()
        val directories = ArrayList<MediaWrapper>()
        children.forEach {
            when (it.type) {
                MediaWrapper.TYPE_AUDIO, MediaWrapper.TYPE_VIDEO -> medias.add(it)
                MediaWrapper.TYPE_DIR -> directories.add(it)
            }
        }
        directories.forEach {
            medias.addAll(browseUrlImpl(it.uri.toString()))
        }
        return medias.toList()
    }

    protected open suspend fun refreshImpl() {
        val silence = AtomicBoolean(false)
        val files = listItems(url, silence = silence).toMutableList()
        sort(files)
        dataset.value = files
        computeHeaders(files)
        if (silence.get()) noAnswer.postValue(true)
        parseSubDirectories(files)
        loading.postValue(false)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun filesFlow(url: String? = this.url, interact : Boolean = true, silence: AtomicBoolean? = null) = channelFlow<IMedia> {
        val lastEvent = AtomicLong(SystemClock.elapsedRealtime())
        val listener = object : EventListener {
            override fun onMediaAdded(index: Int, media: IMedia) {
                lastEvent.set(SystemClock.elapsedRealtime())
                if (isClosedForSend) return
                media.retain()
                // A reference that nobody will receive is given back at once: the browse can end between the check and the send
                if (!trySend(media).isSuccess) media.release()
            }

            override fun onBrowseEnd() {
                if (!isClosedForSend) close()
            }

            override fun onMediaRemoved(index: Int, media: IMedia) {
                lastEvent.set(SystemClock.elapsedRealtime())
            }
        }
        // libvlc waits for ever for a server that does not answer (the browse is started without a timeout), and the end of the
        // listing never comes: the screen would stay on its loading spinner and the browser, which does one thing at a time,
        // would not do anything else. A remote listing that was silent for a while is ended here, with what it gave.
        val watchdog = if (url != null && isRemote(url)) launch {
            while (isActive) {
                // A login or a question that libvlc asks the user is not a silence of the server
                if (DialogDelegate.isDialogVisible()) lastEvent.set(SystemClock.elapsedRealtime())
                val silent = SystemClock.elapsedRealtime() - lastEvent.get()
                if (silent >= BROWSE_IDLE_TIMEOUT_MS) {
                    Log.w(TAG, "No answer from the server for $silent ms, the listing is given up")
                    silence?.set(true)
                    close()
                    break
                }
                delay(minOf(BROWSE_IDLE_TIMEOUT_MS - silent, BROWSE_CHECK_MS))
            }
        } else null
        requestBrowsing(url, listener, interact)
        awaitClose {
            watchdog?.cancel()
            if (url != null) AppScope.launch(coroutineContextProvider.IO) {
                mediabrowser?.changeEventListener(null)
            }
        }
    }.buffer(Channel.UNLIMITED)

    /**
     * The items of [url] as the browser shows them: what libvlc reports or, when it reports nothing
     * for a local folder (libvlc 4.0.0-eap29 lists no `file://` folders), the folder read directly.
     */
    private suspend fun listItems(url: String?, interact: Boolean = true, silence: AtomicBoolean? = null): List<MediaLibraryItem> {
        val items = filesFlow(url, interact, silence).mapNotNull { findMedia(it) }.toList()
        return if (items.isEmpty() && url != null) listLocalChildren(url) else items
    }

    /** Whether listing [url] needs libvlc to reach another machine, which may not answer */
    private fun isRemote(url: String): Boolean = when (url.toUri().scheme?.lowercase()) {
        null, "file", "content", "otg", "usb" -> false
        else -> true
    }

    /**
     * The local folder behind a `file://` [url], or null when [url] has another scheme or is not
     * a readable directory.
     */
    protected fun resolveLocalDirectory(url: String?): File? {
        if (url == null || !url.startsWith("file://")) return null
        return File(Uri.decode(url.removePrefix("file://"))).takeIf { it.isDirectory && it.canRead() }
    }

    /** Whether [uri] is a `file://` uri of a local folder. */
    protected fun isLocalDirectory(uri: Uri?) = uri?.scheme == "file" && uri.path?.let { File(it).isDirectory } == true

    /**
     * Pure-Java listing of the folder behind a `file://` [url], for when libvlc reports no children.
     * Empty for other schemes.
     */
    protected open fun listLocalChildren(url: String): List<MediaLibraryItem> {
        val children = resolveLocalDirectory(url)?.listFiles() ?: return emptyList()
        val result = ArrayList<MediaLibraryItem>(children.size)
        for (child in children) {
            if (!Settings.showHiddenFiles && child.name.startsWith(".")) continue
            val mw = MLServiceLocator.getAbstractMediaWrapper(Uri.fromFile(child))
            if (child.isDirectory) mw.type = MediaWrapper.TYPE_DIR
            if (isFilteredOut(mw)) continue
            result.add(mw)
        }
        return result
    }

    /** Whether the "show only multimedia files" setting hides [mw] (folders and playlists stay visible). */
    private fun isFilteredOut(mw: MediaWrapper) = showOnlyMultimedia && !mw.isBrowserMedia()

    open fun addMedia(media: MediaLibraryItem) {
        getComparator(if (isComparatorAboutFilename()) dataset.value.determineMaxNbOfDigits() else 0)?.let { dataset.add(media, it) } ?: dataset.add(media)
    }

    open fun refresh() {
        if (url === null) {
            browseRoot()
            return
        }
        parsingJob?.cancel()
        parsingJob = null
        noAnswer.postValue(false)
        loading.postValue(true)
        browserActor.post(Refresh)
    }

    open fun computeHeaders(value: List<MediaLibraryItem>) {
        privateHeaders.clear()
        for ((position, item) in value.withIndex()) {
            val previous = when {
                position > 0 -> value[position - 1]
                else -> null
            }
            ModelsHelper.getHeader(context, Medialibrary.SORT_ALPHA, item, previous)?.let {
                privateHeaders.put(position, it)
            }
        }
        (liveHeaders as MutableLiveData).postValue(privateHeaders.clone())
    }

    internal open fun parseSubDirectories(list : List<MediaLibraryItem>? = null) {
        browserActor.post(ParseSubDirectories(list))
    }

    private suspend fun parseSubDirectoriesImpl(list : List<MediaLibraryItem>? = null) {
        if (list === null && dataset.value.isEmpty()) return
        val currentMediaList = list ?: withContext(coroutineContextProvider.Main) { dataset.value.toList() }
        val directories: MutableList<MediaWrapper> = ArrayList()
        val files: MutableList<MediaWrapper> = ArrayList()
        foldersContentMap.clear()
        coroutineScope {
            parsingJob = launch(coroutineContextProvider.IO) {
                initBrowser()
                var currentParsedPosition = -1
                loop@ while (++currentParsedPosition < currentMediaList.size) {
                    if (!isActive) break@loop
                    val item = currentMediaList[currentParsedPosition]
                    val current = when (item.itemType) {
                        MediaLibraryItem.TYPE_MEDIA -> {
                            val mw = item as MediaWrapper
                            if (mw.type != MediaWrapper.TYPE_DIR && mw.type != MediaWrapper.TYPE_PLAYLIST) {
                                if (mw.length == 0L) {
                                    parseMediaSize(mw)?.let {
                                        withContext(coroutineContextProvider.Main) {
                                            item.description = if (it == 0L) "" else Formatter.formatFileSize(context, it)
                                            descriptionUpdate.value = Pair(currentParsedPosition, item.description)
                                        }
                                    }
                                }
                                continue@loop
                            }
                            if (mw.uri.scheme == "otg" || mw.uri.scheme == "content") continue@loop
                            mw
                        }
                        MediaLibraryItem.TYPE_STORAGE ->
                            MLServiceLocator.getAbstractMediaWrapper((item as Storage).uri).apply { type = MediaWrapper.TYPE_DIR }
                        else -> continue@loop
                    }
                    for (child in listItems(current.uri.toString(), false)) {
                        when (child) {
                            is MediaWrapper -> if (child.type == MediaWrapper.TYPE_DIR) directories.add(child) else files.add(child)
                            is Storage -> directories.add(MLServiceLocator.getAbstractMediaWrapper(child.uri).apply { type = MediaWrapper.TYPE_DIR })
                        }
                    }
                    getDescription(directories.size, files.size).takeIf { it.isNotEmpty() }?.let {
                        val position = currentParsedPosition
                        withContext(coroutineContextProvider.Main) {
                            item.description = it
                            descriptionUpdate.value = Pair(position, it)
                        }
                        directories.addAll(files)
                        @Suppress("UNCHECKED_CAST")
                        sort(directories as MutableList<MediaLibraryItem>)
                        withContext(coroutineContextProvider.Main) { foldersContentMap.put(item, directories.toMutableList()) }
                    }
                    directories.clear()
                    files.clear()
                }
            }
        }
        parsingJob = null
    }

    private fun parseMediaSize(mw: MediaWrapper): Long? {
        mw.uri?.path?.let {
            val file = File(it)
            if (file.isDirectory) return null
            return file.length()
        }
        return null
    }

    private fun wrapMedia(media: IMedia): MediaWrapper {
        val mw = MLServiceLocator.getAbstractMediaWrapper(media)
        if (mw.type != MediaWrapper.TYPE_DIR) {
            val uri = mw.uri
            val isDirByType = media.type == IMedia.Type.Directory
            val isDirByUri = uri?.toString()?.endsWith("/") == true || isLocalDirectory(uri)
            if (isDirByType || isDirByUri) {
                mw.type = MediaWrapper.TYPE_DIR
            }
        }
        return mw
    }

    fun hasSubfolders(media: MediaWrapper): Boolean = foldersContentMap.get(media)?.map { it as MediaWrapper }?.filter { it.type == MediaWrapper.TYPE_DIR }?.size ?: 0 > 0
    fun hasMedias(media: MediaWrapper): Boolean = foldersContentMap.get(media)?.map { it as MediaWrapper }?.filter { it.type != MediaWrapper.TYPE_DIR }?.size ?: 0 > 0

    open fun getDescription(folderCount: Int, mediaFileCount: Int): String {
        val res = context.resources
        val texts = ArrayList<String>()
        if (folderCount > 0) texts.add("$folderCount $folderReplacementMarker")
        if (mediaFileCount > 0) texts.add("$mediaFileCount $fileReplacementMarker")
        if (texts.isEmpty()) texts.add(res.getString(R.string.empty_directory))
        return TextUtils.separatedString(texts.toTypedArray())
    }

    protected open suspend fun findMedia(media: IMedia): MediaLibraryItem? {
        val mw: MediaWrapper = try {
            wrapMedia(media)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to generate the media wrapper. It usually happen when the IMedia fields have some encoding issues", e)
            return null
        } finally {
            // The reference taken in onMediaAdded is given back exactly once, also when the wrapper could not be built
            media.release()
        }
        if (isFilteredOut(mw)) return null
        val uri = mw.uri
        if ((mw.type == MediaWrapper.TYPE_AUDIO || mw.type == MediaWrapper.TYPE_VIDEO)) return withContext(coroutineContextProvider.IO) {
            medialibrary.getMedia(uri).apply { if (this != null && this.artworkURL.isNullOrEmpty() && mw.artworkURL?.isNotEmpty() == true) this.artworkURL = mw.artworkURL } ?: mw
        }
        return mw
    }

    fun browseRoot() = browserActor.post(BrowseRoot)

    abstract suspend fun browseRootImpl()

    open fun getFlags(interact : Boolean) : Int {
        var flags = if (interact) MediaBrowser.Flag.Interact else 0
        if (Settings.showHiddenFiles) flags = flags or MediaBrowser.Flag.ShowHiddenFiles
        return flags
    }

    open fun stop() {
        browserActor.trySend(Release)
        discoveryJob?.cancel()
        discoveryJob = null
        parsingJob?.cancel()
        parsingJob = null
    }

    protected fun clearListener() = browserActor.post(ClearListener)

    open fun release() {
        cancel()
        if (url != null) loading.postValue(false)
    }

    fun updateShowAllFiles(value: Boolean) {
        showOnlyMultimedia = value
        refresh()
    }

    protected fun getList(url: String) = prefetchLists[url]

    protected fun removeList(url: String) = prefetchLists.remove(url)

    fun saveList(media: MediaWrapper) = foldersContentMap[media]?.let { if (it.isNotEmpty()) prefetchLists[media.location] = it }

    fun isFolderEmpty(mw: MediaWrapper) = foldersContentMap[mw]?.isEmpty() != false

    companion object : DependencyProvider<BrowserProvider>() {
        private val browserHandler by lazy {
            val handlerThread = HandlerThread("vlc-provider", Process.THREAD_PRIORITY_DEFAULT + Process.THREAD_PRIORITY_LESS_FAVORABLE)
            handlerThread.start()
            Handler(handlerThread.looper)
        }
        private val prefetchLists = mutableMapOf<String, MutableList<MediaLibraryItem>>()

        /** How long a remote listing may stay without any news from the server before it is given up, and how often that is checked */
        private const val BROWSE_IDLE_TIMEOUT_MS = 30_000L
        private const val BROWSE_CHECK_MS = 2_000L
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <E> SendChannel<E>.post(element: E) = isActive && !isClosedForSend && trySend(element).isSuccess
}

private sealed class BrowserAction
private class Browse(val url: String?) : BrowserAction()
private object BrowseRoot : BrowserAction()
private object Refresh : BrowserAction()
private class ParseSubDirectories(val list : List<MediaLibraryItem>? = null) : BrowserAction()
private object ClearListener : BrowserAction()
private object Release : BrowserAction()
private class BrowseUrl(val url: String, val deferred: CompletableDeferred<List<MediaLibraryItem>>) : BrowserAction()
