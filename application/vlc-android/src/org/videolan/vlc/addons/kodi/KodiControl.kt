package org.videolan.vlc.addons.kodi

/** The step of an import that a progress report is about */
enum class KodiPhase {
    /** The file is copied into the staging area (picked on the phone, or downloaded) */
    COPYING,

    /** The archive is read to the end once (its checksum) */
    CHECKING,

    /** The files of the archive are written */
    UNPACKING,

    /** The unpacked files are looked at for danger ([KodiSanitizer]) */
    SCANNING,

    /** The unpacked add-ons are moved into place */
    INSTALLING
}

/**
 * What the screen gives to a long job (copying or unpacking up to a gigabyte): a way to ask the job to stop and a place that
 * hears how far it is. Both are called by the thread that does the job. [onProgress] must not do slow work; it is called about
 * eight times a second at most, and once more when a phase is complete.
 */
interface KodiControl {
    fun isCancelled(): Boolean

    /** [done] of [total] bytes of the [phase]; [total] is -1 when it is not known */
    fun onProgress(phase: KodiPhase, done: Long, total: Long)

    companion object {
        /** Never cancelled, hears nothing */
        val NONE: KodiControl = object : KodiControl {
            override fun isCancelled() = false
            override fun onProgress(phase: KodiPhase, done: Long, total: Long) {}
        }
    }
}

/** The job was stopped by the user; it is turned into a result by whoever started it */
internal class KodiCancelled : Exception("cancelled")

/** The phone has not enough free space for the job */
internal class KodiNoSpace(val needed: Long, val available: Long) : Exception("not enough free space")

/** Passes progress on to a [KodiControl] at most every [intervalNanos], so a fast loop does not flood the screen */
internal class KodiProgressGate(
    private val control: KodiControl,
    private val phase: KodiPhase,
    private val total: Long,
    private val intervalNanos: Long = 125_000_000L
) {
    private var last = 0L
    private var started = false

    fun update(done: Long) {
        val now = System.nanoTime()
        if (!started || now - last >= intervalNanos) {
            started = true
            last = now
            control.onProgress(phase, done, total)
        }
    }

    fun finish(done: Long) = control.onProgress(phase, done, total)
}
