package org.videolan.vlc.cloud

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * What a sync did.
 * @property phones how many other phones have a manifest file in the folder
 * @property positions how many recordings have a saved watch position, from all the phones
 * @property bookmarks how many bookmarks there are, from all the phones
 * @property published true when this phone wrote its own manifest file (it had something new to say, or had no file there yet)
 */
class SyncResult(val phones: Int, val positions: Int, val bookmarks: Int, val published: Boolean)

/** Where [SyncEngine] reads the manifests of the phones from and writes its own to: the folder in the cloud storage */
internal interface StateFiles {

    /** The text of the manifest file of every phone in the folder, this phone's included */
    suspend fun readAll(): List<String>

    /** Writes the manifest file of this phone */
    suspend fun write(name: String, text: String)
}

/**
 * What this phone keeps between two syncs.
 * @property own the facts this phone wrote, the newest version of each: they are what its manifest file holds
 * @property remote the facts it read from the other phones the last time, the newest version of each
 * @property published the fingerprint ([SyncManifest.digest]) of the manifest that was written to the cloud storage last, "" when none was
 * @property lastSync when the last sync read the other phones (milliseconds since the epoch), 0 when none did
 */
internal class SyncState(
        val own: Map<String, SyncRecord>,
        val remote: Map<String, SyncRecord>,
        val published: String,
        val lastSync: Long
) {

    /** What the phone knows: the newest version of every fact, from all the phones */
    fun view(): Map<String, SyncRecord> = SyncManifest.merge(listOf(own.values, remote.values))

    /** The newest stamp of everything the phone has seen, 0 when it has seen nothing */
    fun maxStamp(): Long {
        var max = 0L
        for (record in own.values) if (record.stamp > max) max = record.stamp
        for (record in remote.values) if (record.stamp > max) max = record.stamp
        return max
    }

    fun withOwn(record: SyncRecord): SyncState {
        val changed = HashMap<String, SyncRecord>(own)
        changed[record.key] = record
        return SyncState(changed, remote, published, lastSync)
    }

    fun withRemote(found: Map<String, SyncRecord>, now: Long): SyncState = SyncState(own, found, published, now)

    fun withPublished(digest: String): SyncState = SyncState(own, remote, digest, lastSync)

    /** Without the facts that were taken back long ago, and without the oldest ones beyond [SyncManifest.MAX_RECORDS] */
    fun pruned(now: Long): SyncState = SyncState(prune(own, now), prune(remote, now), published, lastSync)

    private fun prune(facts: Map<String, SyncRecord>, now: Long): Map<String, SyncRecord> {
        val kept = SyncManifest.prune(facts.values, now)
        if (kept.size == facts.size) return facts
        val result = HashMap<String, SyncRecord>()
        for (record in kept) result[record.key] = record
        return result
    }

    fun toJson(): String {
        val own = JSONArray()
        for (record in this.own.values.sortedBy { it.key }) own.put(record.toJson())
        val remote = JSONArray()
        for (record in this.remote.values.sortedBy { it.key }) remote.put(record.toJson())
        return JSONObject()
                .put("version", 1)
                .put("published", published)
                .put("lastSync", lastSync)
                .put("own", own)
                .put("remote", remote)
                .toString()
    }

    companion object {
        val EMPTY = SyncState(emptyMap(), emptyMap(), "", 0L)

        /** What [toJson] wrote. Anything else (damaged, empty) gives the empty state: the facts come back with the next sync. */
        fun parse(text: String?): SyncState {
            if (text.isNullOrBlank()) return EMPTY
            return try {
                val json = JSONObject(text)
                SyncState(
                        own = records(json.optJSONArray("own")),
                        remote = records(json.optJSONArray("remote")),
                        published = json.optString("published").takeIf { it != "null" }.orEmpty(),
                        lastSync = json.optLong("lastSync")
                )
            } catch (e: JSONException) {
                EMPTY
            }
        }

        private fun records(array: JSONArray?): Map<String, SyncRecord> {
            val found = ArrayList<SyncRecord>()
            if (array != null) {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    SyncRecord.fromJson(item)?.let { found.add(it) }
                }
            }
            return SyncManifest.merge(listOf(found))
        }
    }
}

/** The file that holds the [SyncState] of this phone. Every change is read, made and written while no other thread changes it, and the file is replaced as a whole. */
internal class SyncStore(private val file: File) {

    fun read(): SyncState = synchronized(LOCK) { load() }

    /** Gives [change] the state as it is now and keeps what it returns. Returning the state that came in changes nothing. */
    fun edit(change: (SyncState) -> SyncState): SyncState = synchronized(LOCK) {
        val current = load()
        val next = change(current)
        if (next !== current) save(next)
        next
    }

    private fun load(): SyncState = try {
        if (file.isFile) SyncState.parse(file.readText(Charsets.UTF_8)) else SyncState.EMPTY
    } catch (e: IOException) {
        SyncState.EMPTY
    }

    private fun save(state: SyncState) {
        try {
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeText(state.toJson(), Charsets.UTF_8)
            if (!temp.renameTo(file)) {
                file.delete()
                if (!temp.renameTo(file)) throw IOException("Cannot replace ${file.name}")
            }
        } catch (e: IOException) {
            // Not kept: a watch position is not worth more than that, and the next change writes the whole state again
            Log.w(TAG, "Could not keep the sync state", e)
        }
    }

    private companion object {
        const val TAG = "VLC/SyncStore"
        val LOCK = Any()
    }
}

/**
 * The rules of the sync, without anything of Android in them: facts are written to a [SyncStore] and published as one
 * manifest file, and the files of the other phones are read, merged and kept in the store.
 *
 * Stamps: a new fact gets the time of the clock of the phone, but never less than one more than the newest stamp this phone
 * has seen. So a phone whose clock is behind still writes facts that win over the ones it has read (they are older than what
 * it writes now), and a phone never writes a fact that is older than what it knew. Facts dated more than a day ahead of the
 * clock are not read at all (the phone that wrote them has a wrong clock; they would win over everything for good).
 */
internal class SyncEngine(
        private val store: SyncStore,
        private val device: String,
        private val deviceName: String,
        private val fileName: String,
        private val clock: () -> Long = { System.currentTimeMillis() }
) {

    /**
     * Remembers where the user stopped in a recording. A place within two seconds of the one that is known is not news.
     * @return true when something new was written
     */
    fun recordProgress(recordingId: String, positionMs: Long, durationMs: Long): Boolean {
        if (recordingId.isBlank()) return false
        val position = positionMs.coerceAtLeast(0L)
        val duration = durationMs.coerceAtLeast(0L)
        var changed = false
        store.edit { state ->
            val known = state.view()[SyncRecord.keyOf(SyncKind.PROGRESS, recordingId, 0L)]
            if (known != null && !known.deleted && Math.abs(known.positionMs - position) < SAME_SPOT_MS && known.durationMs == duration) {
                state
            } else {
                changed = true
                state.withOwn(SyncRecord(SyncKind.PROGRESS, recordingId, position, duration, "", nextStamp(state), device, false))
            }
        }
        return changed
    }

    /** The user wants the saved position of a recording gone (it is watched again from the start). @return true when there was one */
    fun clearProgress(recordingId: String): Boolean = takeBack(SyncKind.PROGRESS, recordingId, 0L)

    /** Marks a place in a recording. A bookmark at the same place is replaced (its name changes). */
    fun addBookmark(recordingId: String, positionMs: Long, title: String): Boolean {
        if (recordingId.isBlank()) return false
        val position = positionMs.coerceAtLeast(0L)
        var changed = false
        store.edit { state ->
            val known = state.view()[SyncRecord.keyOf(SyncKind.BOOKMARK, recordingId, position)]
            if (known != null && !known.deleted && known.title == title) {
                state
            } else {
                changed = true
                state.withOwn(SyncRecord(SyncKind.BOOKMARK, recordingId, position, 0L, title, nextStamp(state), device, false))
            }
        }
        return changed
    }

    fun removeBookmark(recordingId: String, positionMs: Long): Boolean = takeBack(SyncKind.BOOKMARK, recordingId, positionMs.coerceAtLeast(0L))

    /** The newest saved position of a recording from any phone, null when there is none */
    fun progressOf(recordingId: String): SyncRecord? =
            store.read().view()[SyncRecord.keyOf(SyncKind.PROGRESS, recordingId, 0L)]?.takeIf { !it.deleted }

    /** The bookmarks of a recording from all the phones, in the order of the recording */
    fun bookmarksOf(recordingId: String): List<SyncRecord> =
            store.read().view().values
                    .filter { it.kind == SyncKind.BOOKMARK && !it.deleted && it.recordingId == recordingId }
                    .sortedBy { it.positionMs }

    /**
     * Reads the manifest files of the other phones, keeps what they say, and writes the manifest of this phone when it has
     * something new. Throws what [files] throws (the phone is offline, the account has to be linked again): the facts that
     * this phone wrote are kept, and the next sync publishes them.
     */
    suspend fun sync(files: StateFiles): SyncResult {
        val manifests = files.readAll().mapNotNull { SyncManifest.parse(it) }
        val now = clock()
        val others = manifests.filter { it.device != device }
        val remote = SyncManifest.merge(others.map { manifest -> manifest.records.filter { it.stamp <= now + FUTURE_SLACK_MS } })
        val state = store.edit { it.withRemote(remote, now).pruned(now) }
        val manifest = SyncManifest(device, deviceName, now, state.own.values)
        val digest = manifest.digest()
        var published = false
        if (digest != state.published || manifests.none { it.device == device }) {
            files.write(fileName, manifest.toJson())
            store.edit { it.withPublished(digest) }
            published = true
        }
        val view = state.view().values
        return SyncResult(
                phones = others.map { it.device }.distinct().size,
                positions = view.count { it.kind == SyncKind.PROGRESS && !it.deleted },
                bookmarks = view.count { it.kind == SyncKind.BOOKMARK && !it.deleted },
                published = published
        )
    }

    private fun takeBack(kind: SyncKind, recordingId: String, positionMs: Long): Boolean {
        if (recordingId.isBlank()) return false
        var changed = false
        store.edit { state ->
            val known = state.view()[SyncRecord.keyOf(kind, recordingId, positionMs)]
            if (known == null || known.deleted) {
                state
            } else {
                changed = true
                state.withOwn(SyncRecord(kind, recordingId, positionMs, known.durationMs, known.title, nextStamp(state), device, true))
            }
        }
        return changed
    }

    /** See the notes at the top: the clock, but never less than one more than the newest stamp seen */
    private fun nextStamp(state: SyncState): Long = maxOf(clock(), state.maxStamp() + 1L)

    private companion object {
        /** A place within this many milliseconds of the known one is not worth a new fact */
        const val SAME_SPOT_MS = 2000L

        /** Facts dated further ahead than this (a day) are not read */
        const val FUTURE_SLACK_MS = 24L * 3600 * 1000
    }
}

/**
 * Keeps the watch positions and bookmarks of the recordings of the shared library the same on all the phones of one
 * account: the sync manifest. Every phone writes only its own file in the "EVLC DVR" folder, `sync-manifest-<id>.json`
 * ([SyncManifest]), and reads the files of the others: for every fact (the position in a recording, a bookmark) the newest
 * version wins, and a tie is broken by the id of the phone, so all the phones come to the same answer ([SyncRecord.compareVersion]).
 * A fact that is taken back stays as a note for 30 days so that the other phones learn of it.
 *
 * The recordings are the ones of [DvrIndex] (their ids). The functions that write and read facts only touch a file of this
 * phone and may be called from any thread (not the main one: they read the file); [sync] talks to the cloud storage and
 * suspends. What is written stays on the phone until the next [sync] publishes it, so nothing is lost without a connection.
 */
object CloudStorageSyncManager {

    /** The manifest files in the folder start with this and go on with the id of the phone that wrote them */
    const val FILE_PREFIX = "sync-manifest-"

    private const val STATE_FILE = "evlc_sync_state.json"
    private const val TAG = "VLC/CloudSync"

    /** One sync at a time: the files of the phones are read and this phone's file is written as one step */
    private val running = Mutex()

    /** The name of the manifest file of this phone */
    fun fileName(context: Context): String = "$FILE_PREFIX${CloudDvr.deviceId(context)}.json"

    private fun engine(context: Context): SyncEngine {
        val app = context.applicationContext
        return SyncEngine(SyncStore(File(app.filesDir, STATE_FILE)), CloudDvr.deviceId(app), CloudDvr.deviceName(), fileName(app))
    }

    /** Remembers where the user stopped in the recording [recordingId]. Returns true when it was new. */
    fun recordProgress(context: Context, recordingId: String, positionMs: Long, durationMs: Long): Boolean =
            engine(context).recordProgress(recordingId, positionMs, durationMs)

    /** The saved position wanted gone: the recording is watched again from the start */
    fun clearProgress(context: Context, recordingId: String): Boolean = engine(context).clearProgress(recordingId)

    fun addBookmark(context: Context, recordingId: String, positionMs: Long, title: String): Boolean =
            engine(context).addBookmark(recordingId, positionMs, title)

    fun removeBookmark(context: Context, recordingId: String, positionMs: Long): Boolean =
            engine(context).removeBookmark(recordingId, positionMs)

    /** The newest saved position of the recording from any phone, null when there is none */
    fun progressOf(context: Context, recordingId: String): SyncRecord? = engine(context).progressOf(recordingId)

    /** The bookmarks of the recording from all the phones, in the order of the recording */
    fun bookmarksOf(context: Context, recordingId: String): List<SyncRecord> = engine(context).bookmarksOf(recordingId)

    /**
     * Reads the manifests of the other phones and publishes this phone's own when it has something new.
     * @throws CloudException when no drive is linked, or the drive can't be reached or refuses
     * @throws NeedsLinkException when the account has to be linked again
     */
    suspend fun sync(context: Context): SyncResult = running.withLock {
        val app = context.applicationContext
        withContext(Dispatchers.IO) {
            val service = CloudDvr.service(app) ?: throw CloudException("No Google Drive or OneDrive account is linked")
            try {
                val folderId = CloudDvr.cachedFolderId(app) ?: service.ensureFolder().also { CloudDvr.cacheFolderId(app, it) }
                val files = object : StateFiles {
                    override suspend fun readAll(): List<String> = service.readStateFiles(folderId, FILE_PREFIX)

                    override suspend fun write(name: String, text: String) = service.writeStateFile(folderId, name, text)
                }
                engine(app).sync(files)
            } catch (e: CloudException) {
                // "Not found": the folder may have been deleted by the user, so it is looked for again the next time
                if (e.code == 404) CloudDvr.cacheFolderId(app, null)
                Log.w(TAG, "The sync did not finish", e)
                throw e
            }
        }
    }
}
