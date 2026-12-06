/*
 * ************************************************************************
 *  ScanQuarantine.kt
 * *************************************************************************
 * E-VLC: keeps one broken media file from crashing the app at every start.
 *
 * The medialibrary reads the files it finds inside this process, in native code, and it never says
 * which file it is on. So the app cannot write "I am about to read X" before each file. What it can do:
 *
 *  1. write a marker (process id + time) to disk before the library is initialised, and remove it when the
 *     scan is over. A marker still there at the next start means the scan did not end properly;
 *  2. ask Android why that process ended. When it was a native crash (Android 12 and later), the crash
 *     report lists the files the process had open. The media files in that list are the suspects;
 *  3. a file that is a suspect in two native crashes in a row, and the only one both times, is put on the
 *     quarantine list. The medialibrary cannot skip a single file, only a whole folder, so the folder
 *     of a quarantined file is left out of the library until the list is cleared (Advanced settings);
 *  4. a quarantined file that is deleted or replaced is taken off the list by itself.
 *
 * It cannot help on Android 11 and older (no crash report), when the crash is not native, or when the
 * file sits directly in a library root (a root cannot be left out). Everything here is best effort:
 * no failure in this file is allowed to get in the way of the scan.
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
 * **************************************************************************
 */

package org.videolan.vlc.media

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.widget.Toast
import androidx.annotation.WorkerThread
import androidx.core.content.edit
import org.videolan.medialibrary.interfaces.Medialibrary
import org.videolan.tools.KEY_CURRENT_AUDIO
import org.videolan.tools.KEY_CURRENT_MEDIA
import org.videolan.tools.KEY_CURRENT_MEDIA_RESUME
import org.videolan.tools.Settings
import org.videolan.vlc.R
import org.videolan.vlc.gui.helpers.MedialibraryUtils
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors

object ScanQuarantine {
    const val TAG = "VLC/ScanQuarantine"

    /** Key of the entry in Advanced settings */
    const val KEY_PREFERENCE = "scan_quarantine"

    /** Native crashes in a row with the same single file open before that file is quarantined */
    const val MAX_ABORTS = 2

    /** After so many crashes that never narrowed down to one file, the history is dropped rather than guessed from */
    private const val MAX_UNDECIDED = 5

    /** Crashes further apart than this are not "in a row" */
    private const val HISTORY_TTL_MS = 24L * 60L * 60L * 1000L

    private const val MAX_REPORT_BYTES = 4 * 1024 * 1024

    private const val PREFS = "scan_quarantine"
    private const val KEY_SCAN_PID = "scan_pid"
    private const val KEY_SCAN_STARTED = "scan_started_at"
    private const val KEY_ABORTS = "aborts"
    private const val KEY_LAST_ABORT = "last_abort_at"
    private const val KEY_SUSPECTS = "suspects"
    private const val KEY_FILES = "files"
    private const val KEY_BANNED_FOLDERS = "banned_folders"
    private const val KEY_PENDING_UNBAN = "pending_unban"

    // Field numbers of the tombstone protobuf Android gives for a native crash (system/core/debuggerd/proto/tombstone.proto)
    private const val TOMBSTONE_MEMORY_MAPPINGS = 17
    private const val TOMBSTONE_OPEN_FDS = 19
    private const val MAPPING_NAME = 7
    private const val FD_PATH = 2

    private val MEDIA_EXTENSIONS = setOf(
            "mkv", "mp4", "m4v", "avi", "mov", "wmv", "flv", "webm", "ts", "m2ts", "mts", "mpg", "mpeg", "vob",
            "3gp", "3g2", "ogv", "ogm", "divx", "rm", "rmvb", "asf", "f4v", "mxf",
            "mp3", "m4a", "m4b", "aac", "ogg", "oga", "opus", "flac", "wav", "wma", "ape", "alac", "aiff", "aif",
            "wv", "mka", "mpc", "dts", "ac3", "eac3", "ec3", "amr", "mid", "midi")

    private val STORAGE_PREFIXES = listOf("/storage/", "/sdcard/", "/mnt/")

    private val lock = Any()

    private val writer by lazy {
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, TAG).apply { isDaemon = true } }
    }

    private var watching = false

    @Volatile
    private var sawBusy = false

    /** One media file on the quarantine list, with what it looked like then so a repaired or replaced file is noticed */
    private class Entry(val path: String, val size: Long, val modified: Long) {
        val name: String get() = File(path).name

        fun encode() = "$size:$modified:$path"

        fun isStale(): Boolean {
            val file = File(path)
            return !file.isFile || file.length() != size || file.lastModified() != modified
        }

        companion object {
            fun of(path: String): Entry {
                val file = File(path)
                return Entry(path, file.length(), file.lastModified())
            }

            fun decode(text: String): Entry? {
                val parts = text.split(':', limit = 3)
                if (parts.size != 3) return null
                val size = parts[0].toLongOrNull() ?: return null
                val modified = parts[1].toLongOrNull() ?: return null
                if (!parts[2].startsWith("/")) return null
                return Entry(parts[2], size, modified)
            }
        }
    }

    /** Reads the fields of a protobuf message that lies in [pos, end) of [data] */
    private class Proto(private val data: ByteArray, var pos: Int, val end: Int) {
        var broken = false
        val more: Boolean get() = !broken && pos < end

        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (pos < end && shift < 64) {
                val b = data[pos++].toInt()
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            broken = true
            return 0L
        }
    }

    private fun prefs(context: Context): SharedPreferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun SharedPreferences.strings(key: String): MutableSet<String> = getStringSet(key, null)?.toMutableSet() ?: mutableSetOf()

    private fun entries(p: SharedPreferences): List<Entry> = p.strings(KEY_FILES).mapNotNull { Entry.decode(it) }.sortedBy { it.path.lowercase() }

    /** What the Advanced settings entry shows */
    fun count(context: Context): Int = try {
        entries(prefs(context)).size
    } catch (t: Throwable) {
        Log.w(TAG, "The quarantine list could not be read", t)
        0
    }

    /** The quarantined files, for the Advanced settings entry */
    fun files(context: Context): List<String> = try {
        entries(prefs(context)).map { it.path }
    } catch (t: Throwable) {
        Log.w(TAG, "The quarantine list could not be read", t)
        emptyList()
    }

    /**
     * Follows the state of the library scan for as long as the app lives, also after MediaParsingService is gone.
     * Call it once, from the main thread.
     */
    fun watch(context: Context) {
        if (watching) return
        watching = true
        val app = context.applicationContext
        Medialibrary.getState().observeForever { running ->
            if (running == true) {
                sawBusy = true
                scanStateChanged(app, true)
            } else if (sawBusy) {
                // The idle report that comes before any work was seen must not wipe the marker
                sawBusy = false
                scanStateChanged(app, false)
            }
        }
    }

    /** The scan became busy or idle. Cheap, can be called from any thread: the marker is written on a worker. */
    fun scanStateChanged(context: Context, active: Boolean) {
        val app = context.applicationContext
        try {
            writer.execute {
                try {
                    markScan(app, active)
                } catch (t: Throwable) {
                    Log.w(TAG, "The scan marker could not be written", t)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "The scan marker could not be queued", t)
        }
    }

    /**
     * Puts the scan marker on disk, or takes it off, and returns once that is done. Call it from a worker thread
     * before the medialibrary is initialised: the native library may start reading files as soon as it is,
     * and a crash can come right after.
     */
    @WorkerThread
    fun markScan(context: Context, active: Boolean) {
        val app = context.applicationContext
        synchronized(lock) { markScanLocked(app, active) }
    }

    private fun markScanLocked(context: Context, active: Boolean) {
        val p = prefs(context)
        // A marker left by an earlier process is judged before it is replaced
        judgeEarlierProcess(context, p)
        val marked = p.getInt(KEY_SCAN_PID, 0)
        if (active) {
            if (marked != Process.myPid()) {
                p.edit(commit = true) {
                    putInt(KEY_SCAN_PID, Process.myPid())
                    putLong(KEY_SCAN_STARTED, System.currentTimeMillis())
                }
            }
        } else if (marked != 0) {
            p.edit(commit = true) {
                remove(KEY_SCAN_PID)
                remove(KEY_SCAN_STARTED)
            }
        }
    }

    /**
     * Looks at how the process of the last run ended, if it left a scan marker behind, and counts a native crash
     * against the files it had open. Run it before the medialibrary is initialised.
     */
    @WorkerThread
    fun recoverFromAbort(context: Context) {
        val app = context.applicationContext
        try {
            synchronized(lock) { judgeEarlierProcess(app, prefs(app)) }
        } catch (t: Throwable) {
            Log.w(TAG, "The end of the earlier scan could not be checked", t)
        }
    }

    /**
     * Leaves the folders of the quarantined files out of the library, takes back what is no longer needed.
     * Run it as soon as the medialibrary is initialised, before the scan is asked to start.
     */
    @WorkerThread
    fun enforce(context: Context, medialibrary: Medialibrary) {
        val app = context.applicationContext
        try {
            synchronized(lock) { enforceLocked(prefs(app), medialibrary) }
        } catch (t: Throwable) {
            Log.w(TAG, "The quarantine could not be applied", t)
        }
    }

    /** Empties the quarantine list and gives the folders back to the library. Returns how many files were on the list. */
    @WorkerThread
    fun clear(context: Context): Int {
        val app = context.applicationContext
        return try {
            synchronized(lock) {
                val p = prefs(app)
                val removed = entries(p).size
                val unban = p.strings(KEY_PENDING_UNBAN)
                unban.addAll(p.strings(KEY_BANNED_FOLDERS))
                p.edit(commit = true) {
                    remove(KEY_FILES)
                    remove(KEY_BANNED_FOLDERS)
                    remove(KEY_ABORTS)
                    remove(KEY_LAST_ABORT)
                    remove(KEY_SUSPECTS)
                    putStringSet(KEY_PENDING_UNBAN, unban)
                }
                releaseFolders(p, Medialibrary.getInstance())
                Log.i(TAG, "The quarantine list was cleared ($removed files)")
                removed
            }
        } catch (t: Throwable) {
            Log.w(TAG, "The quarantine list could not be cleared", t)
            0
        }
    }

    private fun judgeEarlierProcess(context: Context, p: SharedPreferences) {
        val pid = p.getInt(KEY_SCAN_PID, 0)
        if (pid == 0 || pid == Process.myPid()) return
        // The marker is taken off first: it is judged once, whatever happens next
        p.edit(commit = true) {
            remove(KEY_SCAN_PID)
            remove(KEY_SCAN_STARTED)
        }
        try {
            judgeExit(context, p, pid)
        } catch (t: Throwable) {
            Log.w(TAG, "The end of the earlier scan could not be judged", t)
        }
    }

    private fun judgeExit(context: Context, p: SharedPreferences, pid: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.i(TAG, "The last scan did not finish, but this Android version does not say why the app ended")
            return
        }
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val exit = manager.getHistoricalProcessExitReasons(context.packageName, pid, 1).firstOrNull()
        if (exit == null) {
            Log.i(TAG, "The last scan did not finish and Android has no record of how process $pid ended")
            return
        }
        if (exit.reason != ApplicationExitInfo.REASON_CRASH_NATIVE) {
            Log.i(TAG, "The last scan did not finish: process $pid ended with the reason ${exit.reason}, which is not a native crash. Nothing is blamed")
            return
        }
        val seen = openMediaFiles(exit)
        val skip = HashSet<String>()
        skip.addAll(playingNow(context))
        for (entry in entries(p)) skip.add(entry.path)
        val candidates = seen.filter { it !in skip }.toCollection(LinkedHashSet())
        if (candidates.isEmpty()) {
            Log.i(TAG, "The scan ended in a native crash, but no media file that could be blamed was open (${seen.size} seen)")
            return
        }

        val now = System.currentTimeMillis()
        var aborts = p.getInt(KEY_ABORTS, 0)
        var suspects: Set<String> = p.strings(KEY_SUSPECTS)
        if (aborts == 0 || suspects.isEmpty() || now - p.getLong(KEY_LAST_ABORT, 0L) > HISTORY_TTL_MS) {
            aborts = 1
            suspects = candidates
        } else {
            val common = suspects.intersect(candidates)
            if (common.isEmpty()) {
                // other files this time: this is a new story
                aborts = 1
                suspects = candidates
            } else {
                aborts += 1
                suspects = common
            }
        }
        Log.i(TAG, "Native crash number $aborts during the scan, ${suspects.size} media file(s) open every time")

        if (aborts >= MAX_ABORTS && suspects.size == 1) {
            quarantine(context, p, suspects.first())
        } else if (aborts >= MAX_UNDECIDED) {
            Log.w(TAG, "$aborts crashes never pointed at one file. The history is dropped")
            p.edit(commit = true) {
                remove(KEY_ABORTS)
                remove(KEY_LAST_ABORT)
                remove(KEY_SUSPECTS)
            }
        } else {
            val kept = suspects
            p.edit(commit = true) {
                putInt(KEY_ABORTS, aborts)
                putLong(KEY_LAST_ABORT, now)
                putStringSet(KEY_SUSPECTS, kept)
            }
        }
    }

    private fun quarantine(context: Context, p: SharedPreferences, path: String) {
        val files = p.strings(KEY_FILES)
        files.add(Entry.of(path).encode())
        p.edit(commit = true) {
            putStringSet(KEY_FILES, files)
            remove(KEY_ABORTS)
            remove(KEY_LAST_ABORT)
            remove(KEY_SUSPECTS)
        }
        val name = File(path).name
        Log.w(TAG, "$name made the library scan crash $MAX_ABORTS times in a row. It is quarantined")
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, context.getString(R.string.scan_quarantine_toast, name), Toast.LENGTH_LONG).show()
        }
    }

    private fun enforceLocked(p: SharedPreferences, medialibrary: Medialibrary) {
        val live = ArrayList<Entry>()
        for (entry in entries(p)) {
            if (entry.isStale()) Log.i(TAG, "${entry.name} is gone or has changed. It is taken off the quarantine list")
            else live.add(entry)
        }
        val wanted = live.mapNotNull { folderOf(it.path) }.toSet()
        val banned = p.strings(KEY_BANNED_FOLDERS)
        val unban = p.strings(KEY_PENDING_UNBAN)

        // Folders held back for files that are no longer quarantined go back to the library
        for (folder in banned.toList()) {
            if (folder !in wanted) {
                banned.remove(folder)
                unban.add(folder)
            }
        }

        if (wanted.isNotEmpty() && medialibrary.isInitiated) {
            val roots = medialibrary.foldersList.map { Uri.decode(it.removePrefix("file://")).trimEnd('/') }
            val alreadyBanned = medialibrary.bannedFolders().toList()
            for (folder in wanted) {
                if (folder.trimEnd('/') in roots) {
                    Log.w(TAG, "The folder ${File(folder).name} is a library root: the quarantined file in it cannot be left out")
                    continue
                }
                if (!File(folder).isDirectory) continue
                if (!MedialibraryUtils.isBanned(folder, alreadyBanned)) {
                    Log.i(TAG, "Leaving the folder ${File(folder).name} out of the library")
                    medialibrary.banFolder(folder)
                }
                banned.add(folder)
            }
        }

        val kept = live.map { it.encode() }.toSet()
        p.edit(commit = true) {
            putStringSet(KEY_FILES, kept)
            putStringSet(KEY_BANNED_FOLDERS, banned)
            putStringSet(KEY_PENDING_UNBAN, unban)
        }
        releaseFolders(p, medialibrary)
    }

    /** Hands the folders waiting to be taken off the ban list back to the library, once the library is up */
    private fun releaseFolders(p: SharedPreferences, medialibrary: Medialibrary) {
        if (!medialibrary.isInitiated) return
        val pending = p.strings(KEY_PENDING_UNBAN)
        if (pending.isEmpty()) return
        val wanted = entries(p).mapNotNull { folderOf(it.path) }.toSet()
        for (folder in pending) {
            if (folder !in wanted) medialibrary.unbanFolder(folder)
        }
        p.edit(commit = true) { remove(KEY_PENDING_UNBAN) }
    }

    private fun folderOf(path: String): String? {
        val parent = File(path).parent ?: return null
        return if (parent.endsWith("/")) parent else "$parent/"
    }

    private fun canonical(path: String): String = try {
        File(path).canonicalPath
    } catch (e: IOException) {
        path
    }

    /** The media the player had open when the process ended, as recorded by the last playback state */
    private fun playingNow(context: Context): Set<String> {
        val settings = Settings.getInstance(context)
        val result = HashSet<String>()
        for (key in listOf(KEY_CURRENT_MEDIA, KEY_CURRENT_AUDIO, KEY_CURRENT_MEDIA_RESUME)) {
            val location = settings.getString(key, null) ?: continue
            val path = when {
                location.startsWith("/") -> location
                location.startsWith("file:") -> try {
                    Uri.parse(location).path
                } catch (e: Exception) {
                    null
                }
                else -> null
            }
            if (path != null) result.add(canonical(path))
        }
        return result
    }

    /** The media files the crashed process had open or mapped, taken from its crash report */
    private fun openMediaFiles(exit: ApplicationExitInfo): Set<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return emptySet()
        val report: ByteArray? = try {
            exit.traceInputStream?.use { readCapped(it) }
        } catch (t: Throwable) {
            Log.w(TAG, "The crash report could not be read", t)
            null
        }
        if (report == null) return emptySet()
        val result = LinkedHashSet<String>()
        for (path in pathsInReport(report)) {
            if (STORAGE_PREFIXES.none { path.startsWith(it) }) continue
            if (File(path).extension.lowercase() !in MEDIA_EXTENSIONS) continue
            if (!File(path).isFile) continue
            result.add(canonical(path))
        }
        return result
    }

    private fun readCapped(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (out.size() < MAX_REPORT_BYTES) {
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /** The paths of the open files and of the mapped files in a tombstone protobuf */
    private fun pathsInReport(report: ByteArray): Set<String> {
        val paths = LinkedHashSet<String>()
        val top = Proto(report, 0, report.size)
        while (top.more) {
            val tag = top.varint()
            val field = (tag ushr 3).toInt()
            when ((tag and 7L).toInt()) {
                0 -> top.varint()
                1 -> top.pos += 8
                5 -> top.pos += 4
                2 -> {
                    val length = top.varint()
                    if (top.broken || length < 0 || length > top.end - top.pos) break
                    val from = top.pos
                    val to = from + length.toInt()
                    top.pos = to
                    val path = when (field) {
                        TOMBSTONE_OPEN_FDS -> stringField(report, from, to, FD_PATH)
                        TOMBSTONE_MEMORY_MAPPINGS -> stringField(report, from, to, MAPPING_NAME)
                        else -> null
                    }
                    if (path != null) paths.add(path)
                }
                else -> break
            }
        }
        return paths
    }

    /** The text field number [wanted] of the protobuf message in [from, to) of [data], if it has one */
    private fun stringField(data: ByteArray, from: Int, to: Int, wanted: Int): String? {
        val message = Proto(data, from, to)
        while (message.more) {
            val tag = message.varint()
            val field = (tag ushr 3).toInt()
            when ((tag and 7L).toInt()) {
                0 -> message.varint()
                1 -> message.pos += 8
                5 -> message.pos += 4
                2 -> {
                    val length = message.varint()
                    if (message.broken || length < 0 || length > message.end - message.pos) return null
                    val start = message.pos
                    message.pos += length.toInt()
                    if (field == wanted) return String(data, start, length.toInt(), Charsets.UTF_8)
                }
                else -> return null
            }
        }
        return null
    }
}
