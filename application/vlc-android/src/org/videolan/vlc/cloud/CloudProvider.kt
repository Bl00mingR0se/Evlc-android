package org.videolan.vlc.cloud

/**
 * What Cloud DVR needs from a cloud storage service. [GoogleDriveProvider] and [OneDriveProvider] implement it.
 * All the functions talk to the network: they suspend, and run on a background thread.
 * They throw [NeedsLinkException] when the user has to link the account again, and [CloudException] for any other problem.
 */
interface CloudProvider {

    val kind: CloudDvr.Provider

    /** The name of the signed-in account for the screens that show it, null when the service does not tell it */
    suspend fun accountName(): String?

    /**
     * Finds the "EVLC DVR" folder, or creates it when there is none, and returns its id. Asking twice, or from two
     * phones at once, gives the same folder: a folder that is already there is never created again.
     */
    suspend fun ensureFolder(): String

    /** The shared index: what the index files of all the phones in the folder hold, together */
    suspend fun readIndex(folderId: String): DvrIndex

    /**
     * Writes the index file of this phone ([CloudDvr.indexName]) so that it holds exactly [index]. The files of the
     * other phones are left alone.
     */
    suspend fun writeOwnIndex(folderId: String, name: String, index: DvrIndex)

    /**
     * Copies [source] to the folder as a file called [name], in pieces, and returns the id of the file in the cloud.
     * It is meant to be called again after any failure: what the cloud has received is not sent twice, and when a
     * complete file of that name and size is in the folder already, nothing is sent at all.
     * @param onProgress told how many bytes the cloud has received, after each piece
     * @throws CloudFullException when the account has no room left for the file
     */
    suspend fun upload(folderId: String, name: String, source: UploadSource, onProgress: suspend (Long) -> Unit): String

    /**
     * The size in bytes of the file [remoteId] (what [upload] returned) as the cloud holds it now, -1 when the cloud has no such
     * file. The file is asked for by its id, which is answered at once, and not found by a search, which can lag behind.
     * A recording is only deleted from the phone when this is exactly the size of the recording.
     */
    suspend fun remoteSize(remoteId: String): Long

    /**
     * The text of the state files of all the phones in the folder: its JSON files whose name starts with [prefix] (the sync
     * manifests, see [CloudStorageSyncManager]), the newest first. A file that can't be read is left out of the answer.
     */
    suspend fun readStateFiles(folderId: String, prefix: String): List<String> =
            throw CloudException("${kind.title}: state files are not supported")

    /**
     * Writes the state file [name] of this phone so that it holds exactly [text]. The files of the other phones are left
     * alone, and the file is meant to be written again whenever there is something new.
     */
    suspend fun writeStateFile(folderId: String, name: String, text: String): Unit =
            throw CloudException("${kind.title}: state files are not supported")
}
