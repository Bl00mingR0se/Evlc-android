package org.videolan.mobile.app.spike

import android.app.Application
import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SharedMemory
import android.os.SystemClock
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * EVLC: Python engine test (branch py-spike). Runs in an ISOLATED process (no permissions, own temporary user id) and reports
 * what that process can and cannot do. It decides how the add-on sandbox can be built. Every step that could block runs on its
 * own thread with a time limit, and the text so far is sent back after every line, so a hang shows where it happened.
 */
class IsolatedProbeService : Service() {
    companion object {
        const val WHAT_PROBE = 10
        const val WHAT_HANG = 11
    }

    private val born = SystemClock.elapsedRealtime()
    private var replyTo: Messenger? = null
    private val handler = Handler(Looper.getMainLooper()) { msg ->
        replyTo = msg.replyTo
        when (msg.what) {
            WHAT_PROBE -> send(try { probe() } catch (t: Throwable) { "probe failed: $t" }, true)
            WHAT_HANG -> {
                send("hanging now: the main thread of this process loops forever", true)
                while (true) { }
            }
        }
        true
    }
    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun send(text: String, last: Boolean) {
        try {
            replyTo?.send(Message.obtain().apply {
                what = if (last) 0 else 1
                data = Bundle().apply { putString("text", text) }
            })
        } catch (e: Exception) {
        }
    }

    private fun probe(): String {
        val sb = StringBuilder()
        fun line(s: String) {
            sb.append(s).append('\n')
            send(sb.toString(), false)
        }
        fun attempt(name: String, timeoutMs: Long = 5000, block: () -> String) {
            var result: String? = null
            var error: Throwable? = null
            val t = Thread { try { result = block() } catch (e: Throwable) { error = e } }
            t.isDaemon = true
            t.start()
            t.join(timeoutMs)
            val e = error
            when {
                t.isAlive -> line("TIMEOUT $name: no answer after $timeoutMs ms")
                e != null -> line("DENIED  $name: ${e.javaClass.simpleName}: ${e.message?.take(80)}")
                else -> line("ok      $name: $result")
            }
        }
        line("ISOLATED PROCESS PROBE")
        line("isolated=${Process.isIsolated()} uid=${Process.myUid()} pid=${Process.myPid()}")
        if (Build.VERSION.SDK_INT >= 28) line("process name: ${Application.getProcessName()}")
        line("service created ${born - Process.getStartElapsedRealtime()} ms after the process started")
        attempt("SELinux context") { File("/proc/self/attr/current").readText().trim() }
        attempt("process status") {
            File("/proc/self/status").readLines()
                .filter { it.startsWith("Seccomp") || it.startsWith("NoNewPrivs") || it.startsWith("Groups") || it.startsWith("Uid") }
                .joinToString(" | ") { it.replace(Regex("\\s+"), " ") }
        }
        val dirs = listOfNotNull(filesDir, cacheDir, codeCacheDir, noBackupFilesDir, File(System.getProperty("java.io.tmpdir") ?: "/tmp"),
            File("/data/local/tmp"), File("/sdcard"), File("/dev/shm"))
        for (d in dirs) attempt("write in ${d.path}") {
            val f = File(d, "evlc-probe.tmp")
            f.writeText("x")
            f.delete()
            "yes"
        }
        attempt("read the APK") { File(applicationInfo.sourceDir).inputStream().use { it.read(ByteArray(4)) }.toString() + " bytes of " + applicationInfo.sourceDir }
        attempt("list native library dir") {
            val names = File(applicationInfo.nativeLibraryDir).list()?.sorted() ?: emptyList()
            names.size.toString() + " entries: " + names.take(14).joinToString()
        }
        attempt("load native library chaquopy_java") { System.loadLibrary("chaquopy_java"); "loaded" }
        attempt("list the app's data dir") { File(applicationInfo.dataDir).list()?.joinToString() ?: "not listable" }
        attempt("list /system/etc/security/cacerts") { (File("/system/etc/security/cacerts").list()?.size ?: -1).toString() + " entries" }
        attempt("list /sdcard") { File("/sdcard").list()?.size?.toString() ?: "not listable" }
        attempt("shared memory") {
            if (Build.VERSION.SDK_INT < 27) "needs Android 8.1" else SharedMemory.create("evlc", 4096).let { it.close(); "created" }
        }
        attempt("TCP connect 1.1.1.1:443") {
            Socket().use { it.connect(InetSocketAddress("1.1.1.1", 443), 3000) }
            "CONNECTED"
        }
        attempt("DNS example.com", 8000) { InetAddress.getByName("example.com").hostAddress ?: "?" }
        line("starting Chaquopy (about 2 s if it can start at all)...")
        attempt("Chaquopy start", 60000) {
            val dir = listOfNotNull(filesDir, cacheDir, codeCacheDir, File("/data/local/tmp")).firstOrNull { d ->
                try {
                    d.mkdirs()
                    val t = File(d, "w.tmp")
                    t.writeText("x")
                    t.delete()
                    true
                } catch (e: Throwable) { false }
            } ?: throw IllegalStateException("no writable directory: Chaquopy cannot extract its files here")
            val base = applicationContext
            val ctx = object : ContextWrapper(base) {
                override fun getFilesDir(): File = dir
                override fun getCacheDir(): File = dir
                override fun getApplicationContext(): Context = this
            }
            Python.start(AndroidPlatform(ctx))
            "started in ${dir.path}"
        }
        return sb.toString()
    }
}
