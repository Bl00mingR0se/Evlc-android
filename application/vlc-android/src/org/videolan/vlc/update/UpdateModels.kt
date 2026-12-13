package org.videolan.vlc.update

import org.json.JSONException
import org.json.JSONObject
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Where the builds come from: the releases of the E-VLC repository on GitHub */
object UpdateSource {
    const val OWNER = "Bl00mingR0se"
    const val REPO = "Evlc-android"

    /** The answer of GitHub for one release is asked for by its tag */
    const val RELEASE_API = "https://api.github.com/repos/$OWNER/$REPO/releases/tags/"

    private val DOWNLOAD_PREFIX = "https://github.com/$OWNER/$REPO/releases/download/".lowercase(Locale.ENGLISH)

    /** Only a file of a release of this repository, from GitHub, over https, is downloaded */
    fun isTrusted(url: String?) = url != null && url.lowercase(Locale.ENGLISH).startsWith(DOWNLOAD_PREFIX)
}

/**
 * The two places builds are published to. A stable build follows the release, a test (debug) build follows the test
 * builds: the two are different apps (the package name of the test build ends with ".debug", it is signed with another
 * key), so a build never updates into the other kind.
 */
enum class UpdateChannel(val tag: String) {
    STABLE("evlc-release-latest"),
    BETA("evlc-debug-latest");

    companion object {
        fun of(packageName: String) = if (packageName.endsWith(".debug")) BETA else STABLE
    }
}

/** Why a look for an update did not give an answer */
enum class UpdateProblem {
    /** GitHub could not be reached */
    NO_NETWORK,

    /** GitHub asks to wait before the next question */
    RATE_LIMITED,

    /** There is no release for the channel */
    NOT_FOUND,

    /** The release has no APK that fits the CPU of this phone */
    NO_APK,

    /** What GitHub answered could not be read, or points to a file that is not of this repository */
    UNREADABLE
}

/** One file of a release */
class ReleaseAsset(
        val name: String,
        val size: Long,
        val url: String,
        /** The SHA-256 of the file as GitHub reports it (lower case hexadecimal), when it does */
        val sha256: String?
)

/** A release that can be installed */
class ReleaseInfo(
        val channel: UpdateChannel,
        val title: String,
        val notes: String,
        /** When the release was published, in milliseconds since 1970 (0 when unknown) */
        val publishedAt: Long,
        val asset: ReleaseAsset,
        val version: BuildVersion
)

/** What reading the answer of GitHub gave */
sealed class ParsedRelease {
    class Found(val release: ReleaseInfo) : ParsedRelease()
    class Failed(val problem: UpdateProblem) : ParsedRelease()
}

/**
 * Picks the file of a release that fits a phone. The CPU of a file is written in its name ("...-release-universal-arm.apk",
 * "...-debug-arm64-v8a.apk"). Pure Kotlin: the rules are mirrored in update_mirror.py.
 */
object ApkPicker {
    private val CPU = Regex("""-(?:release|debug)-(.+)\.apk$""", RegexOption.IGNORE_CASE)
    private val EXACT = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
    private const val UNIVERSAL_ARM = "universal-arm"

    /** The CPU part of the name of an APK, or null when the name does not have one */
    fun cpuOf(name: String): String? = CPU.find(name)?.groupValues?.get(1)?.lowercase(Locale.ENGLISH)

    /**
     * How well a file fits a phone whose CPU types are [abis] (the one it prefers first), or null when it does not fit. The
     * universal ARM file has the code for both ARM types; a file for one type fits when the phone has it, the more so the
     * earlier the phone lists it.
     */
    fun score(name: String, abis: List<String>): Int? {
        val cpu = cpuOf(name) ?: return null
        val phone = abis.map { it.lowercase(Locale.ENGLISH) }
        if (cpu == UNIVERSAL_ARM) return if (phone.contains("arm64-v8a") || phone.contains("armeabi-v7a")) 1 else null
        if (!EXACT.contains(cpu)) return null
        val index = phone.indexOf(cpu)
        return if (index >= 0) 100 - index * 10 else null
    }

    fun pick(assets: List<ReleaseAsset>, abis: List<String>): ReleaseAsset? {
        val apks = assets.filter { it.name.lowercase(Locale.ENGLISH).endsWith(".apk") }
        var best: ReleaseAsset? = null
        var bestScore = -1
        for (asset in apks) {
            val score = score(asset.name, abis) ?: continue
            if (score > bestScore) {
                best = asset
                bestScore = score
            }
        }
        if (best != null) return best
        // A name that says nothing about the CPU: when it is the only APK, it is the one
        val unnamed = apks.filter { cpuOf(it.name) == null }
        return if (apks.size == 1 && unnamed.size == 1) unnamed[0] else null
    }
}

/** Reads the answer of the GitHub API for one release. Pure apart from org.json: mirrored in update_mirror.py. */
object ReleaseJson {
    const val NOTES_LIMIT = 300

    fun parse(json: String, channel: UpdateChannel, abis: List<String>): ParsedRelease {
        try {
            val root = JSONObject(json)
            val assets = ArrayList<ReleaseAsset>()
            val list = root.optJSONArray("assets")
            if (list != null) {
                for (index in 0 until list.length()) {
                    val item = list.optJSONObject(index) ?: continue
                    // A file that is still being uploaded is not there yet
                    val state = text(item, "state")
                    if (state != null && state != "uploaded") continue
                    val name = text(item, "name") ?: continue
                    val url = text(item, "browser_download_url") ?: continue
                    val digest = text(item, "digest")
                    val sha = if (digest != null && digest.lowercase(Locale.ENGLISH).startsWith("sha256:")) digest.substring(7).lowercase(Locale.ENGLISH) else null
                    assets.add(ReleaseAsset(name, item.optLong("size", 0L), url, sha))
                }
            }
            val asset = ApkPicker.pick(assets, abis) ?: return ParsedRelease.Failed(UpdateProblem.NO_APK)
            if (!UpdateSource.isTrusted(asset.url)) return ParsedRelease.Failed(UpdateProblem.UNREADABLE)
            val version = BuildVersion.parse(asset.name) ?: return ParsedRelease.Failed(UpdateProblem.UNREADABLE)
            return ParsedRelease.Found(ReleaseInfo(channel, text(root, "name").orEmpty(), text(root, "body").orEmpty(),
                    time(text(root, "published_at")), asset, version))
        } catch (e: JSONException) {
            return ParsedRelease.Failed(UpdateProblem.UNREADABLE)
        }
    }

    /** The first line of the notes of a release that has something in it, cut to [limit] letters */
    fun firstLine(notes: String, limit: Int = NOTES_LIMIT): String {
        for (raw in notes.replace("\r", "").split("\n")) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            return if (line.length <= limit) line else line.substring(0, limit - 3).trimEnd() + "..."
        }
        return ""
    }

    /** A value that is a string, or null when it is missing or JSON null (org.json would give the text "null") */
    private fun text(item: JSONObject, key: String): String? = if (item.isNull(key)) null else item.optString(key).ifEmpty { null }

    private fun time(text: String?): Long {
        if (text == null) return 0L
        return try {
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            format.parse(text)?.time ?: 0L
        } catch (e: ParseException) {
            0L
        }
    }
}
