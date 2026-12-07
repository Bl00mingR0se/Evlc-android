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
}
