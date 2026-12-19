package org.videolan.vlc.cloud

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest

/** What a [SyncRecord] says something about */
enum class SyncKind(val key: String) {
    /** How far the user got in a recording: one record per recording */
    PROGRESS("progress"),

    /** A place in a recording that the user marked, with a name: one record per recording and place */
    BOOKMARK("bookmark");

    companion object {
        fun fromKey(key: String?): SyncKind? = values().firstOrNull { it.key == key }
    }
}

/**
 * One fact of the sync manifest: where the user stopped in a recording, or a bookmark in it, as one phone wrote it.
 * Every fact has a [key]; two records with the same key are two versions of the same fact, and [compareVersion] says
 * which one is newer. That is the whole conflict rule: the newest version of every fact wins, on every phone, whatever
 * order the phones read the files in.
 *
 * @property recordingId the id of the recording in the shared library ([DvrEntry.id], the same on every phone)
 * @property positionMs the place in the recording (milliseconds); for a [SyncKind.BOOKMARK] it is also what tells two bookmarks apart
 * @property durationMs the length of the recording, 0 when it is not known
 * @property title the name of a bookmark, empty for the others
 * @property stamp when the phone wrote the fact (milliseconds since the epoch, but never before what the phone had seen of the others, see [CloudStorageSyncManager])
 * @property device the id of the phone that wrote it ([CloudDvr.deviceId])
 * @property deleted the phone took the fact back: the record stays, so that the other phones learn that it is gone
 */
class SyncRecord(
        val kind: SyncKind,
        val recordingId: String,
        val positionMs: Long,
        val durationMs: Long,
        val title: String,
        val stamp: Long,
        val device: String,
        val deleted: Boolean
) {

    /** What the record is about: the same for all the versions of one fact */
    val key: String = keyOf(kind, recordingId, positionMs)

    /** True when the user has seen (nearly) all of the recording */
    val watched: Boolean
        get() = kind == SyncKind.PROGRESS && !deleted && durationMs > 0L && positionMs.toDouble() >= durationMs * WATCHED_FRACTION

    /**
     * Positive when this version is newer than [other], negative when it is older. The order is total: the newer stamp
     * wins; with the same stamp the larger device id; and with the same device (a phone that wrote twice in one
     * millisecond) whatever is larger in the fields that follow. Only identical records compare as 0.
     */
    fun compareVersion(other: SyncRecord): Int {
        var result = stamp.compareTo(other.stamp)
        if (result != 0) return result
        result = device.compareTo(other.device)
        if (result != 0) return result
        result = deleted.compareTo(other.deleted)
        if (result != 0) return result
        result = positionMs.compareTo(other.positionMs)
        if (result != 0) return result
        result = durationMs.compareTo(other.durationMs)
        if (result != 0) return result
        return title.compareTo(other.title)
    }

    fun toJson(): JSONObject = JSONObject()
            .put("kind", kind.key)
            .put("recording", recordingId)
            .put("positionMs", positionMs)
            .put("durationMs", durationMs)
            .put("title", title)
            .put("stamp", stamp)
            .put("device", device)
            .put("deleted", deleted)

    companion object {
        /** From this share of the length on, a recording counts as watched */
        const val WATCHED_FRACTION = 0.95

        private const val MAX_ID = 300
        private const val MAX_DEVICE = 64
        private const val MAX_TITLE = 200

        /** The place does not belong to the key of a progress record: there is one per recording */
        fun keyOf(kind: SyncKind, recordingId: String, positionMs: Long): String =
                if (kind == SyncKind.PROGRESS) "p|$recordingId" else "b|$recordingId|$positionMs"

        /** The record that [toJson] wrote. Null for anything that is not a usable record (a kind this version does not know, no id, no stamp). */
        fun fromJson(json: JSONObject): SyncRecord? {
            val kind = SyncKind.fromKey(json.optString("kind")) ?: return null
            val recording = json.optString("recording")
            val device = json.optString("device")
            val stamp = json.optLong("stamp")
            if (recording.isEmpty() || recording == "null" || device.isEmpty() || device == "null" || stamp <= 0L) return null
            return SyncRecord(
                    kind = kind,
                    recordingId = recording.take(MAX_ID),
                    positionMs = json.optLong("positionMs").coerceAtLeast(0L),
                    durationMs = json.optLong("durationMs").coerceAtLeast(0L),
                    title = json.optString("title").take(MAX_TITLE),
                    stamp = stamp,
                    device = device.take(MAX_DEVICE),
                    deleted = json.optBoolean("deleted")
            )
        }
    }
}

/**
 * The sync manifest of one phone: the facts that this phone wrote, as a JSON file in the "EVLC DVR" folder of the cloud
 * storage (`sync-manifest-<id of the phone>.json`, see [CloudStorageSyncManager]). Like the index files of Cloud DVR, each
 * phone writes only its own file, so two phones never overwrite each other: a single shared file would lose the facts of
 * whichever phone wrote first, because neither Google Drive nor OneDrive lets a write say "only if nobody changed it". What
 * a phone knows is the [merge] of all the files.
 *
 * The file looks like this (version 1):
 * ```
 * {"version":1,"device":"ab12cd34","deviceName":"motorola moto g power","written":1766150000000,
 *  "records":[{"kind":"progress","recording":"ab12cd34/EVLC_2026-12-19.ts","positionMs":123000,"durationMs":3600000,
 *              "title":"","stamp":1766149999000,"device":"ab12cd34","deleted":false}]}
 * ```
 * A file with more than that (from a later version) is read for what this version knows, and a file that is damaged is
 * ignored, never an error.
 */
class SyncManifest(val device: String, val deviceName: String, val written: Long, records: Collection<SyncRecord>) {

    /** The newest version of every fact, in the order of the keys: the same facts always give the same text */
    val records: List<SyncRecord> = merge(listOf(records)).values.sortedBy { it.key }

    fun toJson(): String = JSONObject()
            .put("version", VERSION)
            .put("device", device)
            .put("deviceName", deviceName)
            .put("written", written)
            .put("records", recordsJson())
            .toString()

    /** A fingerprint of the facts (not of when the file was written): it changes exactly when there is something new to publish */
    fun digest(): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(recordsJson().toString().toByteArray(Charsets.UTF_8))
        val text = StringBuilder()
        for (b in bytes) text.append(String.format("%02x", b.toInt() and 0xff))
        return text.toString()
    }

    private fun recordsJson(): JSONArray {
        val array = JSONArray()
        for (record in records) array.put(record.toJson())
        return array
    }

    companion object {
        const val VERSION = 1

        /** Facts that were taken back are kept this long (30 days) so that every phone has time to learn it; a phone that was off for longer may bring a taken-back fact back */
        const val TOMBSTONE_KEEP_MS = 30L * 24 * 3600 * 1000

        /** The most facts one phone keeps and publishes: the newest ones. A watched-position list this long is a lot of evenings. */
        const val MAX_RECORDS = 2000

        /** What [parse] gives for a text that is not a manifest: null, never an exception */
        fun parse(text: String?): SyncManifest? {
            if (text.isNullOrBlank()) return null
            return try {
                val json = JSONObject(text)
                val device = json.optString("device")
                if (device.isEmpty() || device == "null") {
                    null
                } else {
                    val array = json.optJSONArray("records") ?: JSONArray()
                    val found = ArrayList<SyncRecord>()
                    for (i in 0 until array.length()) {
                        val item = array.optJSONObject(i) ?: continue
                        SyncRecord.fromJson(item)?.let { found.add(it) }
                    }
                    SyncManifest(device, json.optString("deviceName"), json.optLong("written"), found)
                }
            } catch (e: JSONException) {
                null
            }
        }

        /**
         * The facts of all the [groups] put together, the newest version of each ([SyncRecord.compareVersion]). The answer does
         * not depend on the order of the groups or of the records, nor on merging twice: that is what makes every phone end
         * up with the same facts.
         */
        fun merge(groups: Iterable<Collection<SyncRecord>>): Map<String, SyncRecord> {
            val newest = HashMap<String, SyncRecord>()
            for (group in groups) {
                for (record in group) {
                    val known = newest[record.key]
                    if (known == null || record.compareVersion(known) > 0) newest[record.key] = record
                }
            }
            return newest
        }

        /** What a phone keeps of [records]: no facts that were taken back long ago, and no more than [MAX_RECORDS], the newest */
        fun prune(records: Collection<SyncRecord>, now: Long): List<SyncRecord> {
            val kept = records.filter { !(it.deleted && it.stamp < now - TOMBSTONE_KEEP_MS) }
            if (kept.size <= MAX_RECORDS) return kept
            return kept.sortedWith(Comparator { a, b -> b.compareVersion(a) }).take(MAX_RECORDS)
        }
    }
}
