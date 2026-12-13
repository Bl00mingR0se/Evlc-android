package org.videolan.vlc.addons

import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * The small store that an add-on keeps its own settings in (evlc.storage): text values under short keys, in one file of the
 * folder of the add-on. It is limited in the number of keys, the size of a value and the size of the file, so an add-on cannot
 * fill the phone with it. The folder is removed together with the add-on.
 */
class AddonStorage(private val file: File) {
    private val lock = Any()

    private fun load(): JSONObject = try {
        if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else JSONObject()
    } catch (e: JSONException) {
        JSONObject()
    } catch (e: IOException) {
        JSONObject()
    }

    /** The value under [key], null when there is none */
    fun get(key: String): String? = synchronized(lock) {
        if (!isValidKey(key)) return@synchronized null
        val obj = load()
        if (!obj.has(key) || obj.isNull(key)) null else obj.get(key) as? String
    }

    /** False when the key or the value is not allowed, the store is full or the file could not be written */
    fun set(key: String, value: String): Boolean = synchronized(lock) {
        if (!isValidKey(key) || value.length > MAX_VALUE_LENGTH) return@synchronized false
        val obj = load()
        if (!obj.has(key) && obj.length() >= MAX_KEYS) return@synchronized false
        obj.put(key, value)
        write(obj)
    }

    fun remove(key: String) {
        if (!isValidKey(key)) return
        synchronized(lock) {
            val obj = load()
            if (obj.has(key)) {
                obj.remove(key)
                write(obj)
            } else {
                false
            }
        }
    }

    private fun write(obj: JSONObject): Boolean {
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FILE_BYTES) return false
        return try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(bytes)
            tmp.renameTo(file)
        } catch (e: IOException) {
            false
        }
    }

    companion object {
        const val MAX_KEYS = 200
        const val MAX_VALUE_LENGTH = 16 * 1024
        const val MAX_FILE_BYTES = 128 * 1024
        private val KEY = Regex("^[A-Za-z0-9_.:-]{1,64}$")

        fun isValidKey(key: String) = KEY.matches(key)
    }
}
