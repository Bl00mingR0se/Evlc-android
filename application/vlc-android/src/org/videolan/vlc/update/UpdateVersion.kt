package org.videolan.vlc.update

/**
 * The version of an E-VLC build, as it is written in the version name of the app ("4.0.93" for a stable build, "4.0.93-dev2"
 * for a test build) and in the name of the APK of a release ("EVLC-Media-Player-4.0.93-3893000-release-universal-arm.apk").
 * Builds from before the label was dropped have "-preview" and the version code in the name ("4.0.92-preview - 3892000"):
 * they are read too, as stable builds. Builds are in order by the three numbers; for the same three numbers the test builds
 * ("dev1", "dev2", ...) come in order of their number and before the stable build.
 *
 * Pure Kotlin: the rules are mirrored in the checks of the build tools (update_mirror.py).
 */
class BuildVersion private constructor(
        val major: Int,
        val minor: Int,
        val patch: Int,
        /** The version as it is shown to the user: "4.0.93", "4.0.93-dev2" */
        val text: String,
        /** True for a test build ("-devN") */
        val isTest: Boolean,
        /** Where it stands among the builds of the same three numbers: the number of a test build, the highest for a stable one */
        private val rank: Int
) : Comparable<BuildVersion> {

    override fun compareTo(other: BuildVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        return rank.compareTo(other.rank)
    }

    override fun equals(other: Any?) = other is BuildVersion && compareTo(other) == 0

    override fun hashCode() = ((major * 31 + minor) * 31 + patch) * 31 + rank

    override fun toString() = text

    companion object {
        private val PATTERN = Regex("""(\d+)\.(\d+)\.(\d+)(?:-([A-Za-z]+)(\d*))?""")

        /** The version in a version name or in the name of an APK, or null when there is none */
        fun parse(text: String?): BuildVersion? {
            if (text == null) return null
            val found = PATTERN.find(text) ?: return null
            val major = found.groupValues[1].toIntOrNull() ?: return null
            val minor = found.groupValues[2].toIntOrNull() ?: return null
            val patch = found.groupValues[3].toIntOrNull() ?: return null
            val isTest = found.groupValues[4].equals("dev", ignoreCase = true)
            val number = if (isTest) found.groupValues[5].toIntOrNull() ?: 0 else 0
            val rank = if (isTest) number else Int.MAX_VALUE
            return BuildVersion(major, minor, patch, found.value, isTest, rank)
        }
    }
}
