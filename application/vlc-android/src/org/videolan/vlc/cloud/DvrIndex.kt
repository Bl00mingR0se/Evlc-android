package org.videolan.vlc.cloud

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * One recording of the shared library.
 * @property id the same on every phone and never used twice: the id of the phone that recorded it, a "/" and the file name
 * @property recordedAt when the recording started (milliseconds since the epoch)
 * @property remoteId the id of the file in the cloud storage
 * @property device the name of the phone that recorded it
 */
class DvrEntry(
        val id: String,
        val title: String,
        val channel: String,
        val recordedAt: Long,
        val sizeBytes: Long,
        val fileName: String,
        val remoteId: String,
        val device: String
) {
    fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("title", title)
            .put("channel", channel)
            .put("recordedAt", recordedAt)
            .put("sizeBytes", sizeBytes)
            .put("fileName", fileName)
            .put("remoteId", remoteId)
            .put("device", device)

    companion object {
        fun fromJson(json: JSONObject): DvrEntry? {
            val id = json.optString("id")
            val remoteId = json.optString("remoteId")
            if (id.isEmpty() || remoteId.isEmpty()) return null
            return DvrEntry(
                    id = id,
                    title = json.optString("title"),
                    channel = json.optString("channel"),
                    recordedAt = json.optLong("recordedAt"),
                    sizeBytes = json.optLong("sizeBytes"),
                    fileName = json.optString("fileName"),
                    remoteId = remoteId,
                    device = json.optString("device")
            )
        }
    }
}

/**
 * The recordings of the shared library, newest first. The library is made of the index files of all the phones
 * ([CloudDvr.INDEX_PREFIX]), each phone writing only its own: [merge] puts them together.
 */
class DvrIndex(entries: List<DvrEntry>) {

    val entries: List<DvrEntry> = entries.sortedByDescending { it.recordedAt }

    /** All the recordings of both, once each (the one of [other] when both hold the same id) */
    fun merge(other: DvrIndex): DvrIndex {
        val byId = LinkedHashMap<String, DvrEntry>()
        for (entry in entries) byId[entry.id] = entry
        for (entry in other.entries) byId[entry.id] = entry
        return DvrIndex(byId.values.toList())
    }

    /** The phones the recordings come from, each name once */
    fun devices(): List<String> = entries.map { it.device }.filter { it.isNotEmpty() }.distinct()

    fun toJson(): String {
        val array = JSONArray()
        for (entry in entries) array.put(entry.toJson())
        return JSONObject()
                .put("version", VERSION)
                .put("updated", System.currentTimeMillis())
                .put("recordings", array)
                .toString()
    }

    companion object {
        private const val VERSION = 1

        /** What [toJson] wrote. A text that is not an index (damaged, empty, from the future) gives an empty index, never an exception. */
        fun parse(text: String?): DvrIndex {
            if (text.isNullOrBlank()) return DvrIndex(emptyList())
            return try {
                val array = JSONObject(text).optJSONArray("recordings") ?: JSONArray()
                val found = ArrayList<DvrEntry>()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    DvrEntry.fromJson(item)?.let { found.add(it) }
                }
                DvrIndex(found)
            } catch (e: JSONException) {
                DvrIndex(emptyList())
            }
        }
    }
}
