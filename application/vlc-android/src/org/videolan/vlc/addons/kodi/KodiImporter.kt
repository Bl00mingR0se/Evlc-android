package org.videolan.vlc.addons.kodi

import java.io.InputStream

/** What came out of reading a file into the staging area and unpacking it (see [KodiImporter]) */
sealed class KodiImportResult {
    /** Unpacked, and waiting for the answer of the user: it goes to [KodiAddonHandler.commit] or to [KodiAddonHandler.discard] */
    class Ready(val pending: KodiPending) : KodiImportResult()

    /** Not a Kodi add-on, or one that breaks a rule; [reason] says which. Nothing was left behind. */
    class Invalid(val reason: String) : KodiImportResult()

    /** The file is bigger than [limitBytes], the most that is taken. Nothing was left behind. */
    class TooBig(val limitBytes: Long) : KodiImportResult()

    /** The phone has not the room: [neededBytes] were asked for, [availableBytes] are free. Nothing was left behind. */
    class NoSpace(val neededBytes: Long, val availableBytes: Long) : KodiImportResult()

    /** The safety check found something dangerous in [reports]; nothing was installed or left behind */
    class Blocked(val reports: List<KodiScanReport>) : KodiImportResult()

    /** The user stopped it. Nothing was left behind. */
    object Cancelled : KodiImportResult()

    /** The file could not be read to the end; [reason] is a short text for the log and the screen */
    class Failed(val reason: String) : KodiImportResult()
}

/**
 * The whole way of a file into the Kodi area up to the question "install it?": the bytes are copied into the staging area (with their
 * checksum), then read and unpacked, and the result says what the archive holds and how each add-on would stand. A local file and a
 * download from GitHub take this same way; only the stream differs (see [KodiAddonHandler.stageCopy] and [KodiAddonHandler.prepare],
 * which do the work, and [KodiControl] for progress and cancel).
 */
object KodiImporter {
    /**
     * [input] is opened and closed by the caller. [expectedBytes] is what the source says that it holds (-1 when it does not know).
     * Whatever the result, no file of this job is left in the staging area except the unpacked folder of [KodiImportResult.Ready].
     */
    fun fromStream(
        handler: KodiAddonHandler,
        input: InputStream,
        expectedBytes: Long,
        origin: KodiOrigin,
        control: KodiControl = KodiControl.NONE
    ): KodiImportResult {
        val staged = when (val copy = handler.stageCopy(input, expectedBytes, control = control)) {
            is KodiStageResult.Ok -> copy
            is KodiStageResult.TooBig -> return KodiImportResult.TooBig(copy.limit)
            is KodiStageResult.NoSpace -> return KodiImportResult.NoSpace(copy.needed, copy.available)
            is KodiStageResult.Failed -> return KodiImportResult.Failed(copy.reason)
            KodiStageResult.Cancelled -> return KodiImportResult.Cancelled
        }
        return when (val prepared = handler.prepare(staged.file, origin, staged.sha256, control)) {
            is KodiPrepareResult.Ok -> KodiImportResult.Ready(prepared.pending)
            is KodiPrepareResult.Invalid -> KodiImportResult.Invalid(prepared.reason)
            is KodiPrepareResult.NoSpace -> KodiImportResult.NoSpace(prepared.needed, prepared.available)
            is KodiPrepareResult.Blocked -> KodiImportResult.Blocked(prepared.reports)
            KodiPrepareResult.Cancelled -> KodiImportResult.Cancelled
        }
    }
}
