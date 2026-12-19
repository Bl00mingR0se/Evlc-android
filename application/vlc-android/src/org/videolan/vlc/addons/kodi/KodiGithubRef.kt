package org.videolan.vlc.addons.kodi

import java.util.Locale

/** What the address that the user typed asks for */
enum class KodiGithubKind {
    /** Only the repository: its newest release, or the source code of its main branch when it has no release */
    LATEST,

    /** One release, by its tag (.../releases/tag/v1.0) */
    RELEASE_TAG,

    /** The source code of a branch, a tag or a commit (.../tree/main) */
    SOURCE_REF,

    /** One file of a release (.../releases/download/v1.0/name.kodi) */
    RELEASE_FILE
}

/** An address on GitHub, read and checked. [ref] is the tag, branch or commit, [file] the name of the file of a release. */
class KodiGithubRef(
    val owner: String,
    val repo: String,
    val kind: KodiGithubKind,
    val ref: String? = null,
    val file: String? = null
) {
    val slug: String get() = "$owner/$repo"
}

/** Why an address was not taken */
enum class KodiGithubProblem {
    /** Nothing was typed */
    EMPTY,

    /** It is not an address on github.com, or not one of the form owner/repo */
    NOT_GITHUB,

    /** It is on GitHub, but it is another page than a repository, a branch or a release (a file, an issue, ...) */
    OTHER_PAGE,

    /** A name or a tag has characters that GitHub does not use, or is cut in a way that could reach somewhere else */
    BAD_NAME
}

sealed class KodiGithubRefResult {
    class Ok(val ref: KodiGithubRef) : KodiGithubRefResult()
    class Bad(val problem: KodiGithubProblem) : KodiGithubRefResult()
}

/**
 * Reads what the user typed: "owner/repo", or an address of github.com (https, no user name, no port) of a repository, of a
 * branch or tag (/tree/...), of the releases (/releases, /releases/latest), of one release (/releases/tag/...) or of one file
 * of a release (/releases/download/tag/file). The names are checked with the rules of GitHub's own names, strictly: whatever
 * comes out of here is safe to put into the path of an address.
 */
object KodiGithubRefParser {
    private const val MAX_INPUT = 400
    private val OWNER = Regex("^[A-Za-z0-9][A-Za-z0-9-]{0,38}$")
    private val REPO = Regex("^[A-Za-z0-9._-]{1,100}$")
    private val REF = Regex("^[A-Za-z0-9._/+@-]{1,200}$")
    private val FILE = Regex("^[A-Za-z0-9._+@-]{1,200}$")
    private val SHORT = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")
    private val HOSTS = setOf("github.com", "www.github.com")

    fun parse(input: String): KodiGithubRefResult {
        val text = input.trim()
        if (text.isEmpty()) return bad(KodiGithubProblem.EMPTY)
        if (text.length > MAX_INPUT) return bad(KodiGithubProblem.NOT_GITHUB)
        if (text.any { it.code <= 32 || it.code == 127 }) return bad(KodiGithubProblem.NOT_GITHUB)

        val path: String
        val scheme = text.indexOf("://")
        if (scheme >= 0) {
            if (text.substring(0, scheme).lowercase(Locale.ENGLISH) != "https") return bad(KodiGithubProblem.NOT_GITHUB)
            val rest = text.substring(scheme + 3)
            val end = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
            val authority = rest.substring(0, end)
            // a user name, a password or a port in the address is not something that GitHub's own pages have
            if (authority.contains('@') || authority.contains(':')) return bad(KodiGithubProblem.NOT_GITHUB)
            if (authority.lowercase(Locale.ENGLISH) !in HOSTS) return bad(KodiGithubProblem.NOT_GITHUB)
            path = cut(rest.substring(end))
        } else {
            val lower = text.lowercase(Locale.ENGLISH)
            path = when {
                lower.startsWith("github.com/") -> cut(text.substring("github.com".length))
                lower.startsWith("www.github.com/") -> cut(text.substring("www.github.com".length))
                SHORT.matches(text) -> "/$text"
                else -> return bad(KodiGithubProblem.NOT_GITHUB)
            }
        }

        val parts = ArrayList<String>()
        for (raw in path.split('/')) {
            if (raw.isEmpty()) continue
            parts.add(decode(raw) ?: return bad(KodiGithubProblem.BAD_NAME))
        }
        if (parts.size < 2) return bad(if (parts.isEmpty()) KodiGithubProblem.NOT_GITHUB else KodiGithubProblem.OTHER_PAGE)

        val owner = parts[0]
        var repo = parts[1]
        if (repo.length > 4 && repo.endsWith(".git", ignoreCase = true)) repo = repo.substring(0, repo.length - 4)
        if (!OWNER.matches(owner)) return bad(KodiGithubProblem.BAD_NAME)
        if (!REPO.matches(repo) || repo.all { it == '.' }) return bad(KodiGithubProblem.BAD_NAME)

        val more = parts.subList(2, parts.size)
        if (more.isEmpty()) return ok(KodiGithubRef(owner, repo, KodiGithubKind.LATEST))
        return when (more[0].lowercase(Locale.ENGLISH)) {
            "releases" -> releases(owner, repo, more.subList(1, more.size))
            "tree" -> {
                val ref = more.subList(1, more.size).joinToString("/")
                if (more.size < 2) bad(KodiGithubProblem.OTHER_PAGE)
                else if (!goodRef(ref)) bad(KodiGithubProblem.BAD_NAME)
                else ok(KodiGithubRef(owner, repo, KodiGithubKind.SOURCE_REF, ref))
            }
            else -> bad(KodiGithubProblem.OTHER_PAGE)
        }
    }

    private fun releases(owner: String, repo: String, more: List<String>): KodiGithubRefResult {
        if (more.isEmpty() || (more.size == 1 && more[0].lowercase(Locale.ENGLISH) == "latest")) {
            return ok(KodiGithubRef(owner, repo, KodiGithubKind.LATEST))
        }
        return when (more[0].lowercase(Locale.ENGLISH)) {
            "tag" -> {
                val tag = more.subList(1, more.size).joinToString("/")
                if (more.size < 2) bad(KodiGithubProblem.OTHER_PAGE)
                else if (!goodRef(tag)) bad(KodiGithubProblem.BAD_NAME)
                else ok(KodiGithubRef(owner, repo, KodiGithubKind.RELEASE_TAG, tag))
            }
            "download" -> {
                if (more.size != 3) return bad(KodiGithubProblem.OTHER_PAGE)
                val tag = more[1]
                val file = more[2]
                if (!goodRef(tag) || !FILE.matches(file) || file.contains("..") || file.startsWith(".")) bad(KodiGithubProblem.BAD_NAME)
                else ok(KodiGithubRef(owner, repo, KodiGithubKind.RELEASE_FILE, tag, file))
            }
            else -> bad(KodiGithubProblem.OTHER_PAGE)
        }
    }

    /** A tag, branch or commit as it may go into a path: plain characters, no way up, no way to a hidden or empty part */
    fun goodRef(ref: String): Boolean {
        if (!REF.matches(ref)) return false
        if (ref.startsWith("/") || ref.endsWith("/") || ref.contains("//") || ref.contains("..")) return false
        if (ref.startsWith("-") || ref.startsWith(".") || ref.endsWith(".") || ref.endsWith(".lock")) return false
        if (ref.contains("@{") || ref == "@") return false
        return ref.split('/').none { it.startsWith(".") || it.endsWith(".lock") }
    }

    /** The part of an address before "?" and "#" */
    private fun cut(path: String): String {
        val end = path.indexOfAny(charArrayOf('?', '#'))
        return if (end < 0) path else path.substring(0, end)
    }

    /** Percent escapes of plain ASCII read ("+" stays a plus); null for an escape that is not complete or that is not ASCII (no name that GitHub uses has such a character) */
    private fun decode(part: String): String? {
        if (!part.contains('%')) return part
        val sb = StringBuilder()
        var i = 0
        while (i < part.length) {
            val c = part[i]
            if (c == '%') {
                if (i + 2 >= part.length) return null
                val hi = hex(part[i + 1])
                val lo = hex(part[i + 2])
                if (hi < 0 || lo < 0) return null
                val value = hi * 16 + lo
                if (value >= 128) return null
                sb.append(value.toChar())
                i += 3
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun hex(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun ok(ref: KodiGithubRef) = KodiGithubRefResult.Ok(ref)

    private fun bad(problem: KodiGithubProblem) = KodiGithubRefResult.Bad(problem)

    /** A path part as it is written into an address: letters, digits and "._-" stay, "/" stays where [keepSlash], everything else becomes %XX */
    fun pathEncode(text: String, keepSlash: Boolean = false): String {
        val sb = StringBuilder()
        for (b in text.toByteArray(Charsets.UTF_8)) {
            val c = (b.toInt() and 0xFF).toChar()
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '.' || c == '_' || c == '-' || (keepSlash && c == '/')) {
                sb.append(c)
            } else {
                sb.append('%').append(String.format(Locale.ENGLISH, "%02X", b.toInt() and 0xFF))
            }
        }
        return sb.toString()
    }
}
