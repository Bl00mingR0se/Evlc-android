package org.videolan.mobile.app.spike

import android.app.Activity
import android.os.Build
import android.os.Handler
import org.json.JSONObject
import org.videolan.vlc.update.BuildVersion
import org.videolan.vlc.update.ReleaseAsset
import org.videolan.vlc.update.ReleaseInfo
import org.videolan.vlc.update.UpdateChannel
import org.videolan.vlc.update.UpdateDownloader
import org.videolan.vlc.update.UpdateInstaller
import org.videolan.vlc.update.UpdateSource
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * EVLC: add-on engine test (branch py-spike). The button "Install or update the engine app" of the Backend tests: it looks at the latest test
 * release on GitHub, takes the engine APK for the CPU of this phone, downloads it with the same code as the updater of EVLC itself and hands
 * it to the installer of Android, which only accepts it when it is signed with the key of the engine app that is installed already.
 * The updater of EVLC does not pick these files: the CPU is before "-debug" in their names on purpose.
 */
class EngineInstaller(
    private val activity: Activity,
    private val ui: Handler,
    private val say: (String) -> Unit
) {
    private sealed class Lookup {
        class Found(val release: ReleaseInfo) : Lookup()
        class Failed(val text: String) : Lookup()
    }

    @Volatile
    private var stopped = false
    private var working = false
    private var anyway = false
    private var downloadId = -1L
    private var polls = 0

    /** The screen is closed: nothing more is done here (a download that runs goes on in the download manager of Android) */
    fun stop() {
        stopped = true
    }

    /** The button */
    fun start() {
        if (working) {
            say("(the engine installer is still working: wait for it)")
            return
        }
        working = true
        say("")
        say("== H. INSTALL OR UPDATE THE ENGINE APP ==")
        say("asking GitHub for the latest test release...")
        Thread {
            val answer = lookUp()
            ui.post { if (!stopped) found(answer) }
        }.start()
    }

    private fun lookUp(): Lookup {
        var connection: HttpURLConnection? = null
        try {
            val c = URL(UpdateSource.RELEASE_API + UpdateChannel.BETA.tag).openConnection() as HttpURLConnection
            connection = c
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "EVLC-engine-installer")
            val code = c.responseCode
            if (code != 200) {
                return Lookup.Failed("GitHub answered " + code + (if (code == 403) " (it limits the questions: wait a few minutes)" else ""))
            }
            val body = c.inputStream.use { it.readBytes() }
            return pick(String(body, Charsets.UTF_8))
        } catch (e: Exception) {
            return Lookup.Failed("GitHub could not be reached or answered something else than expected: " + e.javaClass.simpleName)
        } finally {
            connection?.disconnect()
        }
    }

    /** The engine file for the CPU of this phone (the one the phone prefers first), as a release that the downloader of EVLC can fetch */
    private fun pick(json: String): Lookup {
        val root = JSONObject(json)
        val list = root.optJSONArray("assets") ?: return Lookup.Failed("the release has no files")
        val abis = Build.SUPPORTED_ABIS.map { it.lowercase(Locale.ROOT) }
        var best: ReleaseAsset? = null
        var bestIndex = Int.MAX_VALUE
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optString("state") != "uploaded") continue
            val name = item.optString("name")
            val lower = name.lowercase(Locale.ROOT)
            if (!lower.startsWith("evlc-add-on-engine-") || !lower.endsWith("-debug.apk")) continue
            val index = abis.indexOfFirst { lower.endsWith("-" + it + "-debug.apk") }
            if (index < 0 || index >= bestIndex) continue
            val digest = item.optString("digest").lowercase(Locale.ROOT)
            val sha = if (digest.startsWith("sha256:")) digest.substring(7) else null
            best = ReleaseAsset(name, item.optLong("size", 0L), item.optString("browser_download_url"), sha)
            bestIndex = index
        }
        val asset = best ?: return Lookup.Failed("the release has no engine app for the CPU of this phone (" + abis.joinToString(", ") + ")")
        if (!UpdateSource.isTrusted(asset.url)) return Lookup.Failed("the engine file is not from the release page of this project: refused")
        val version = BuildVersion.parse(asset.name) ?: return Lookup.Failed("the version cannot be read in " + asset.name)
        return Lookup.Found(ReleaseInfo(UpdateChannel.BETA, root.optString("name"), "", 0L, asset, version))
    }

    private fun found(answer: Lookup) {
        when (answer) {
            is Lookup.Failed -> {
                working = false
                say(answer.text)
            }
            is Lookup.Found -> compare(answer.release)
        }
    }

    private fun installedVersion(): String? = try {
        activity.packageManager.getPackageInfo(EngineClient.ENGINE_PACKAGE, 0).versionName
    } catch (e: Exception) {
        null
    }

    private fun compare(release: ReleaseInfo) {
        val installed = installedVersion()
        val have = BuildVersion.parse(installed)
        say("in the release: " + release.asset.name + " (" + release.asset.size / 1024 + " KB)")
        say("installed on this phone: " + (installed ?: "no engine app"))
        if (have != null && have >= release.version && !anyway) {
            working = false
            anyway = true
            say("The engine app is up to date. Tap the button again to install the file anyway.")
            return
        }
        anyway = false
        download(release)
    }

    private fun download(release: ReleaseInfo) {
        val ready = UpdateDownloader.readyFile(activity, release)
        if (ready != null && UpdateDownloader.isComplete(ready, release)) {
            say("the file is on the phone already")
            finish(ready)
            return
        }
        val id = UpdateDownloader.start(activity, release, false)
        if (id == null) {
            working = false
            say("the phone has no place to save the download to")
            return
        }
        downloadId = id
        polls = 0
        say("downloading (Android also shows it in the notifications)...")
        poll(release)
    }

    private fun poll(release: ReleaseInfo) {
        if (stopped) return
        val progress = UpdateDownloader.progress(activity, downloadId)
        when (progress.status) {
            UpdateDownloader.Status.DONE -> {
                val file = UpdateDownloader.fileOf(activity, release)
                if (file == null || !UpdateDownloader.isComplete(file, release)) {
                    working = false
                    say("the downloaded file is not complete, or its checksum does not match: it is not installed")
                } else {
                    finish(file)
                }
            }
            UpdateDownloader.Status.FAILED, UpdateDownloader.Status.GONE -> {
                working = false
                say("the download did not work (reason code " + progress.reason + ")")
            }
            else -> {
                polls++
                if (polls > 1200) {
                    UpdateDownloader.cancel(activity, downloadId)
                    working = false
                    say("the download did not finish in 20 minutes: stopped")
                    return
                }
                if (polls % 5 == 1) {
                    val total = if (progress.total > 0) (progress.total / 1024).toString() + " KB" else "?"
                    say("downloading: " + progress.done / 1024 + " KB of " + total)
                }
                ui.postDelayed({ poll(release) }, 1000)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun finish(file: File) {
        working = false
        val name = activity.packageManager.getPackageArchiveInfo(file.absolutePath, 0)?.packageName
        if (name != EngineClient.ENGINE_PACKAGE) {
            say("the file is not the engine app (it says: " + (name ?: "unreadable") + "): it is not installed")
            return
        }
        if (!UpdateInstaller.mayInstall(activity)) {
            say("EVLC may not install apps yet. Android opens the page for it: allow it there, come back and tap the button again.")
            UpdateInstaller.openPermissionScreen(activity)
            return
        }
        say("the file is ready: Android asks you to confirm the install now")
        if (!UpdateInstaller.install(activity, file)) say("the installer of Android could not be opened")
    }
}
