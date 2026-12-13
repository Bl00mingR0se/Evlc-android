package org.videolan.vlc.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/** What a look for a newer build found */
sealed class CheckResult {
    /** A build newer than the one that runs is published; [installed] is the version of the one that runs */
    class Available(val release: ReleaseInfo, val installed: String) : CheckResult()

    class UpToDate(val installed: String) : CheckResult()

    class Failed(val problem: UpdateProblem) : CheckResult()
}

/** The answer of GitHub is not one the updater can use (see [UpdateProblem]) */
class UpdateException(val problem: UpdateProblem) : Exception(problem.name)

/**
 * Looks at the release of the channel of this build (see [UpdateChannel]) on GitHub and says whether it is newer than the
 * build that runs. One small question to the public API of GitHub, with nothing about the user in it: the address is the
 * repository and the tag of the release, and the only header that is not the usual is the name of the app.
 */
object GitHubReleaseChecker {
    private const val TAG = "VLC/UpdateCheck"

    private val client by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
    }

    suspend fun check(context: Context): CheckResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val channel = UpdateChannel.of(app.packageName)
        val running = BuildVersion.parse(installedName(app))
        try {
            when (val parsed = ReleaseJson.parse(fetch(channel), channel, Build.SUPPORTED_ABIS.toList())) {
                is ParsedRelease.Failed -> CheckResult.Failed(parsed.problem)
                is ParsedRelease.Found -> {
                    val shown = running?.text ?: installedName(app)
                    if (running == null || parsed.release.version > running) {
                        CheckResult.Available(parsed.release, shown)
                    } else {
                        CheckResult.UpToDate(shown)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UpdateException) {
            CheckResult.Failed(e.problem)
        } catch (e: IOException) {
            Log.w(TAG, "GitHub could not be reached", e)
            CheckResult.Failed(UpdateProblem.NO_NETWORK)
        }
    }

    /** The version name of the app that runs ("4.0.93", or "4.0.93-dev2" for a test build) */
    fun installedName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    } catch (e: PackageManager.NameNotFoundException) {
        ""
    }

    private fun fetch(channel: UpdateChannel): String {
        val request = Request.Builder()
                .url(UpdateSource.RELEASE_API + channel.tag)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "E-VLC-Updater")
                .build()
        return client.newCall(request).execute().use { response ->
            when {
                response.isSuccessful -> response.body?.string() ?: throw UpdateException(UpdateProblem.UNREADABLE)
                response.code == 404 -> throw UpdateException(UpdateProblem.NOT_FOUND)
                response.code == 403 || response.code == 429 -> throw UpdateException(UpdateProblem.RATE_LIMITED)
                else -> throw IOException("HTTP " + response.code)
            }
        }
    }
}
