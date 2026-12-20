package org.videolan.vlc.addons.kodi

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/** An add-on that an archive holds, and what is known about the one that is installed with the same id */
class KodiCandidate internal constructor(
    val manifest: KodiManifest,
    val files: Int,
    val bytes: Long,
    /** The installed add-on with this id, null when it is new */
    val installed: KodiRecord?,
    /**
     * How it would stand if it were installed now, and in which order it comes with what it needs (see [KodiInstallOrder]). The
     * state of the phone can change while the user thinks about it, so [KodiAddonHandler.commit] works it out again.
     */
    val planned: KodiPlanned,
    internal val dir: File,
    /** What the safety check found in it ([KodiSanitizer]); an add-on that is to be blocked never gets this far */
    val scan: KodiScanReport = KodiScanReport.clean(manifest.id)
) {
    /** 1 when the archive has a newer version than the installed one, 0 the same, -1 an older one (a downgrade), null when it is new */
    val change: Int? get() = installed?.let { KodiRules.compareVersions(manifest.version, it.version).coerceIn(-1, 1) }
}

/**
 * An archive that has been read and unpacked into the staging area, and waits for the answer of the user (install or not). It
 * is used up by [KodiAddonHandler.commit] or [KodiAddonHandler.discard]. The archive itself is already gone: it was deleted as
 * soon as it was unpacked, so that the phone does not hold both.
 */
class KodiPending internal constructor(
    val origin: KodiOrigin,
    /** SHA-256 of the archive, in lower case hex */
    val sha256: String,
    val candidates: List<KodiCandidate>,
    internal val work: File
) {
    /** What the files of all the add-ons of the archive take once they are installed */
    val totalBytes: Long get() = candidates.sumOf { it.bytes }
}

sealed class KodiPrepareResult {
    class Ok(val pending: KodiPending) : KodiPrepareResult()
    class Invalid(val reason: String) : KodiPrepareResult()

    /** The phone has not the room: [needed] bytes were asked for and [available] are free. Nothing was left behind. */
    class NoSpace(val needed: Long, val available: Long) : KodiPrepareResult()

    /** The safety check found something dangerous in [reports] (the add-ons that it was found in). Nothing was installed or left behind. */
    class Blocked(val reports: List<KodiScanReport>) : KodiPrepareResult()

    /** The user stopped it. Nothing was left behind. */
    object Cancelled : KodiPrepareResult()
}

/** One add-on that was installed: [planned] says how it stood when it came (dependencies first, add-on first ...) */
class KodiInstalled(val record: KodiRecord, val replaced: Boolean, val previousVersion: String?, val planned: KodiPlanned)

sealed class KodiInstallResult {
    /**
     * [installed] are the add-ons of the archive. [dependents] are the add-ons that were there before and that this changed: the
     * ones that were waiting for what came and work now ([KodiDependentChange.unlocked]), and the ones that still wait.
     */
    class Ok(val installed: List<KodiInstalled>, val dependents: List<KodiDependentChange> = emptyList()) : KodiInstallResult()

    class Failed(val reason: String) : KodiInstallResult()
}

sealed class KodiStageResult {
    /** [file] is the copy in the staging area, [sha256] the checksum of what was copied (made while it was copied) */
    class Ok(val file: File, val bytes: Long, val sha256: String) : KodiStageResult()
    class TooBig(val limit: Long) : KodiStageResult()
    class NoSpace(val needed: Long, val available: Long) : KodiStageResult()
    object Cancelled : KodiStageResult()
    class Failed(val reason: String) : KodiStageResult()
}

/** What a removal or a switch did: [ok] false when there was nothing to do it to, [affected] the add-ons that it changed */
class KodiChangeResult(val ok: Boolean, val affected: List<KodiDependentChange>)

/**
 * The Kodi add-ons of E-VLC: installing, listing, turning on and off, removing. This is the only way into the Kodi area, and it
 * is separate from the standard add-ons of E-VLC (AddonManager): other folder, other list, other rules, and no file is ever
 * given to the other side when a check fails.
 *
 * Everything is in one folder, [root] (files/kodi/ of the app):
 *
 *     addons/<id>/     the files of each add-on (what the archive held)
 *     data/<id>/       what the add-on itself keeps (its settings and caches); it stays when the add-on is updated
 *     staging/         archives and unpacked folders that wait for the user's answer; swept when the screen opens
 *     index.json       the list: origin, version, on/off, what it needs ...
 *
 * It is not files/addons/kodi/: the standard installer treats a standard add-on with the id "kodi" as that very folder and
 * would move it aside and delete it.
 *
 * Big add-ons. An add-on can come as one archive of up to a gigabyte, or split into several add-ons that need each other (a
 * plugin and its modules), in one archive or in several. The long work (copying the file, reading it, unpacking it) takes
 * minutes on a phone, so it never holds the lock that listing and switching need ([LOCK]): the screen stays alive, the work can
 * be stopped ([KodiControl]), and its progress is heard. Only the last step of an install, which moves folders into place, is under
 * the lock, and it takes no time whatever the size (a folder is renamed, not copied). The archive is deleted as soon as it is
 * unpacked, because the phone should not hold it and the unpacked files at once.
 *
 * What an add-on needs. An add-on installs whatever it needs, and waits when something is missing: see [KodiDependencies]. The
 * results of an install, a removal and a switch say what they did to the other add-ons: what was unlocked by a dependency that
 * came after the add-on ("add-on first"), how the add-on stood when it came after its dependencies ("dependencies first"), and
 * what stops when a dependency goes away or is turned off.
 *
 * Nothing runs here. Nothing of an add-on is started, there is no timer and no background work, and no network is used by this
 * class at all. How an archive reaches the staging area (picked on the phone, or downloaded when the user asks for it) is the
 * business of the caller; it hands the bytes over as a stream ([stageCopy]).
 */
class KodiAddonHandler(
    private val root: File,
    /** Where problems go (Android's log in the app): a text and the exception, if there is one */
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
    private val limits: KodiLimits = KodiLimits.DEFAULT,
    /** How many bytes are free where a folder is: the phone's answer, or the one of a test */
    private val freeSpace: (File) -> Long = { it.usableSpace }
) {
    val addonsDir: File get() = File(root, "addons")
    val dataDir: File get() = File(root, "data")
    val stagingDir: File get() = File(root, "staging")
    private val index get() = KodiIndexStore(File(root, "index.json"))

    fun addonDir(id: String): File? = if (KodiRules.isValidId(id)) File(addonsDir, id) else null

    fun dataDirOf(id: String): File? = if (KodiRules.isValidId(id)) File(dataDir, id) else null

    // ------------------------------------------------------------------ listing

    /** The installed Kodi add-ons, by name */
    fun list(): List<KodiRecord> = synchronized(LOCK) { listUnlocked() }

    fun get(id: String): KodiRecord? = list().firstOrNull { it.id == id }

    /** What the installed add-ons need of each other: [KodiGraph.outlookOf] says whether one of them has everything it needs */
    fun graph(): KodiGraph = KodiGraph(list())

    /** The installed add-ons that name [id] among what they need */
    fun dependentsOf(id: String): List<KodiRecord> = graph().dependentsOf(id)

    private fun listUnlocked(): List<KodiRecord> {
        val known = index.load().records.filter { File(addonsDir, it.id + "/" + KodiRules.ADDON_XML).isFile }
        val ids = known.map { it.id }.toSet()
        // A folder that the list does not know (the list was lost or damaged) is still an add-on
        val folders = addonsDir.listFiles { f -> f.isDirectory && KodiRules.isValidId(f.name) && f.name !in ids } ?: emptyArray()
        val found = folders.mapNotNull { recordOfFolder(it) }
        return (known + found).sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    private fun recordOfFolder(dir: File): KodiRecord? {
        val file = File(dir, KodiRules.ADDON_XML)
        if (!file.isFile || file.length() > KodiRules.MAX_ADDON_XML_BYTES) return null
        return try {
            val parsed = KodiManifestParser.parse(file.readBytes())
            if (parsed !is KodiManifestResult.Ok || parsed.manifest.id != dir.name) null
            else recordOf(parsed.manifest, KodiOrigin.Local(), null, dir.lastModified(), true, 0, 0L)
        } catch (e: IOException) {
            log("Could not read ${dir.name}/addon.xml", e)
            null
        }
    }

    private fun recordOf(m: KodiManifest, origin: KodiOrigin, sha256: String?, installedAt: Long, enabled: Boolean, files: Int, bytes: Long): KodiRecord {
        val ref = (origin as? KodiOrigin.GitHub)?.ref
        val asset = when (origin) {
            is KodiOrigin.GitHub -> origin.asset
            is KodiOrigin.Local -> origin.fileName
        }
        return KodiRecord(
            id = m.id, name = m.name, version = m.version, provider = m.provider, summary = m.summary,
            origin = origin.encode(), ref = ref, asset = asset?.let { KodiRules.printable(it, 100) }, sha256 = sha256,
            installedAt = installedAt, enabled = enabled,
            requires = m.requires,
            isPlugin = m.isPlugin, hasService = m.hasService,
            sizeBytes = bytes, files = files
        )
    }

    // ------------------------------------------------------------------ getting an archive into the staging area

    /**
     * Copies what [input] gives to a new file in the staging area, and works out its SHA-256 on the way (so the file is read
     * once, not twice). [expectedBytes] is what the source says that it will give (the size of the picked file, the length of the
     * download), -1 when it does not know: it is used to see before the first byte that the phone has the room, and for the bar of
     * progress. It is not believed: the copy stops with [KodiStageResult.TooBig] as soon as it is more than [maxBytes], and with
     * [KodiStageResult.NoSpace] when the free space falls too low while it runs. The caller opens and closes the stream (a file
     * that the user picked, or the body of a download). The staged file is not swept while this runs or afterwards, until it
     * is handed to [prepare] (which deletes it) or [deleteStagedFile].
     */
    fun stageCopy(
        input: InputStream,
        expectedBytes: Long = -1L,
        maxBytes: Long = limits.maxArchiveBytes,
        control: KodiControl = KodiControl.NONE
    ): KodiStageResult {
        val dir = stagingDir
        if (!dir.isDirectory && !dir.mkdirs()) return KodiStageResult.Failed("the folder for unpacking could not be made")
        if (expectedBytes > maxBytes) return KodiStageResult.TooBig(maxBytes)
        val needed = maxOf(expectedBytes, 0L) + limits.freeSpaceReserveBytes
        val available = freeSpace(dir)
        if (available < needed) return KodiStageResult.NoSpace(needed, available)
        if (control.isCancelled()) return KodiStageResult.Cancelled
        val file = File(dir, "in-" + token() + ".kodi")
        activate(file)
        val digest = MessageDigest.getInstance("SHA-256")
        val progress = KodiProgressGate(control, KodiPhase.COPYING, expectedBytes)
        var size = 0L
        var sinceSpaceCheck = 0L
        var outcome: KodiStageResult? = null
        try {
            FileOutputStream(file).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (control.isCancelled()) {
                        outcome = KodiStageResult.Cancelled
                        break
                    }
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    sinceSpaceCheck += n
                    if (size > maxBytes) {
                        outcome = KodiStageResult.TooBig(maxBytes)
                        break
                    }
                    digest.update(buffer, 0, n)
                    out.write(buffer, 0, n)
                    if (sinceSpaceCheck >= limits.freeSpaceCheckEveryBytes) {
                        sinceSpaceCheck = 0L
                        val left = freeSpace(dir)
                        if (left < limits.freeSpaceFloorBytes) {
                            outcome = KodiStageResult.NoSpace(limits.freeSpaceFloorBytes, left)
                            break
                        }
                    }
                    progress.update(size)
                }
            }
        } catch (e: IOException) {
            file.delete()
            deactivate(file)
            return if (KodiArchiveReader.isOutOfSpace(e)) KodiStageResult.NoSpace(limits.freeSpaceFloorBytes, safeFree(dir))
            else KodiStageResult.Failed("the file could not be copied (${e.javaClass.simpleName})")
        }
        val stopped = outcome
        if (stopped != null) {
            file.delete()
            deactivate(file)
            return stopped
        }
        progress.finish(size)
        return KodiStageResult.Ok(file, size, hex(digest.digest()))
    }

    /** Deletes a file that [stageCopy] made and that [prepare] will not be given (the caller changed its mind) */
    fun deleteStagedFile(file: File) {
        deleteStaged(file)
        deactivate(file)
    }

    private fun safeFree(dir: File): Long = try {
        freeSpace(dir)
    } catch (e: Exception) {
        0L
    }

    // ------------------------------------------------------------------ install

    /**
     * Reads the archive [archive] (normally a file of the staging area, see [stageCopy]) and unpacks it into the staging area.
     * Nothing is installed yet: the result tells what the archive holds and how each add-on would stand (see
     * [KodiCandidate.planned]), so that the user can say yes or no. [sha256] is the checksum that [stageCopy] worked out; when
     * it is not given the file is read once more for it (a phase of its own, [KodiPhase.CHECKING]). A file that is not a valid
     * Kodi archive is [KodiPrepareResult.Invalid]; it is never handed to any other reader. The archive file is deleted when it
     * is in the staging area, whatever the result: it is not needed after it was unpacked.
     *
     * This does not hold the lock of the area while it works, so the list stays usable during a long unpacking.
     */
    fun prepare(archive: File, origin: KodiOrigin, sha256: String? = null, control: KodiControl = KodiControl.NONE): KodiPrepareResult {
        activate(archive)
        val work = KodiArchiveReader.newWorkDir(stagingDir)
        activate(work)
        var kept = false
        try {
            val sha = sha256 ?: try {
                sha256(archive, control)
            } catch (e: KodiCancelled) {
                return KodiPrepareResult.Cancelled
            } catch (e: IOException) {
                return KodiPrepareResult.Invalid("the file could not be read")
            }
            return when (val result = KodiArchiveReader.extract(archive, stagingDir, control, limits, freeSpace, work)) {
                is KodiExtractResult.Invalid -> KodiPrepareResult.Invalid(result.reason)
                is KodiExtractResult.NoSpace -> KodiPrepareResult.NoSpace(result.needed, result.available)
                is KodiExtractResult.Cancelled -> KodiPrepareResult.Cancelled
                is KodiExtractResult.Ok -> {
                    // What the archive held is unpacked: the file is not needed any more, and it can be a gigabyte
                    deleteStaged(archive)
                    val records = synchronized(LOCK) { listUnlocked() }
                    // The same id in other capitals would be a second folder that some systems see as the first
                    val clash = result.addons.firstNotNullOfOrNull { x ->
                        records.firstOrNull { it.id != x.manifest.id && it.id.equals(x.manifest.id, ignoreCase = true) }
                    }
                    if (clash != null) {
                        KodiPrepareResult.Invalid("an add-on called ${clash.id} is installed already; the one in the archive has the same name with other capitals")
                    } else {
                        // Before the user is asked anything: look at every file for danger (nothing is run)
                        val reports = try {
                            result.addons.map { KodiSanitizer.scan(it.manifest.id, it.dir, control) }
                        } catch (e: KodiCancelled) {
                            return KodiPrepareResult.Cancelled
                        } catch (e: Exception) {
                            log("The safety check broke down", e)
                            result.addons.map { KodiScanReport.unfinished(it.manifest.id) }
                        }
                        val blocked = reports.filter { it.verdict == KodiVerdict.BLOCK }
                        if (blocked.isNotEmpty()) return KodiPrepareResult.Blocked(blocked)
                        val now = System.currentTimeMillis()
                        val incoming = result.addons.map { recordOf(it.manifest, origin, sha, now, true, it.files, it.bytes) }
                        val planned = KodiDependencies.plan(records, incoming)
                        val candidates = result.addons.mapIndexed { i, x ->
                            KodiCandidate(x.manifest, x.files, x.bytes, records.firstOrNull { it.id == x.manifest.id }, planned[i], x.dir, reports[i])
                        }
                        kept = true
                        KodiPrepareResult.Ok(KodiPending(origin, sha, candidates, work))
                    }
                }
            }
        } finally {
            // The archive is used up, and so is the unpacked folder unless it is waiting for the user's answer
            deleteStaged(archive)
            deactivate(archive)
            if (!kept) {
                work.deleteRecursively()
                deactivate(work)
            }
        }
    }

    /**
     * Installs what [pending] holds: every add-on of it, or none. Each add-on is moved into its folder in one step, and the old
     * version of the same id is kept aside until everything is in place; when anything fails the old state is brought back.
     * An update keeps the data of the add-on ([dataDirOf]) and whether it was turned on. The pending install is used up, success
     * or not. The result says how each add-on stands ([KodiInstalled.planned]) and what the install did to the add-ons that were
     * there before ([KodiInstallResult.Ok.dependents]): what it unlocked, and what still waits.
     */
    fun commit(pending: KodiPending): KodiInstallResult {
        try {
            return synchronized(LOCK) { doCommit(pending) }
        } finally {
            // Outside the lock: what is left of a big unpacked folder takes a while to delete
            pending.work.deleteRecursively()
            deactivate(pending.work)
        }
    }

    /** The user said no: everything of the pending install is deleted */
    fun discard(pending: KodiPending) {
        pending.work.deleteRecursively()
        deactivate(pending.work)
    }

    private fun doCommit(pending: KodiPending): KodiInstallResult {
        if (pending.candidates.isEmpty()) return KodiInstallResult.Failed("there is nothing to install")
        for (c in pending.candidates) {
            if (c.scan.verdict == KodiVerdict.BLOCK) return KodiInstallResult.Failed("the safety check blocked ${c.manifest.id}")
            if (!c.dir.isDirectory || !File(c.dir, KodiRules.ADDON_XML).isFile) {
                return KodiInstallResult.Failed("the unpacked files are gone (the import took too long); import the file again")
            }
        }
        if (!addonsDir.isDirectory && !addonsDir.mkdirs()) return KodiInstallResult.Failed("the folder for add-ons could not be made")
        val loaded = index.load()
        val before = listUnlocked()
        val undo = ArrayList<() -> Unit>()
        val now = System.currentTimeMillis()
        fun rollback(reason: String): KodiInstallResult {
            for (step in undo.asReversed()) {
                try {
                    step()
                } catch (e: Exception) {
                    log("Could not undo a step of the install", e)
                }
            }
            return KodiInstallResult.Failed(reason)
        }

        val asides = ArrayList<File>()
        val incoming = ArrayList<KodiRecord>()
        val replacedFlags = ArrayList<Boolean>()
        val previousVersions = ArrayList<String?>()
        for (c in pending.candidates) {
            val id = c.manifest.id
            val finalDir = File(addonsDir, id)
            val aside = File(addonsDir, ".old-$id")
            aside.deleteRecursively()
            val replaced = finalDir.isDirectory
            if (replaced) {
                if (!finalDir.renameTo(aside)) return rollback("the old version of $id could not be moved aside")
                undo.add { if (!aside.renameTo(finalDir)) log("Could not bring the old $id back", null) }
            }
            if (!c.dir.renameTo(finalDir)) return rollback("$id could not be moved into place")
            undo.add { finalDir.deleteRecursively() }
            asides.add(aside)
            val previous = before.firstOrNull { it.id == id }
            incoming.add(recordOf(c.manifest, pending.origin, pending.sha256, now, previous?.enabled ?: true, c.files, c.bytes))
            replacedFlags.add(replaced)
            previousVersions.add(previous?.version)
        }
        val ids = incoming.map { it.id }.toSet()
        val records = loaded.records.filter { it.id !in ids } + incoming
        if (!index.save(records)) return rollback("the list of Kodi add-ons could not be written")
        // Everything is in place: the old versions can go
        for (aside in asides) aside.deleteRecursively()
        val planned = KodiDependencies.plan(before, incoming)
        val installed = incoming.mapIndexed { i, record -> KodiInstalled(record, replacedFlags[i], previousVersions[i], planned[i]) }
        val after = before.filter { it.id !in ids } + incoming
        return KodiInstallResult.Ok(installed, KodiDependencies.changes(before, after, ids))
    }

    // ------------------------------------------------------------------ remove, turn on and off

    /** What removing [id] would do to the add-ons that need it (they stop), to tell the user before it is done */
    fun previewRemove(id: String): List<KodiDependentChange> = synchronized(LOCK) {
        val before = listUnlocked()
        KodiDependencies.changes(before, KodiDependencies.without(before, id), setOf(id))
    }

    /** What turning [id] on or off would do to the add-ons that need it */
    fun previewEnabled(id: String, enabled: Boolean): List<KodiDependentChange> = synchronized(LOCK) {
        val before = listUnlocked()
        KodiDependencies.changes(before, KodiDependencies.withEnabled(before, id, enabled), setOf(id))
    }

    /**
     * Removes the add-on with its files and its data. [KodiChangeResult.ok] is false when it is not installed. The add-ons that
     * needed it are not removed: they wait for it ([KodiChangeResult.affected] says which ones).
     */
    fun remove(id: String): KodiChangeResult = synchronized(LOCK) {
        if (!KodiRules.isValidId(id)) return@synchronized KodiChangeResult(false, emptyList())
        val dir = File(addonsDir, id)
        val records = index.load().records
        if (!dir.isDirectory && records.none { it.id == id }) return@synchronized KodiChangeResult(false, emptyList())
        val before = listUnlocked()
        val affected = KodiDependencies.changes(before, KodiDependencies.without(before, id), setOf(id))
        // Moved away first and deleted then, so that a folder that is half deleted never looks like an add-on
        val gone = File(addonsDir, ".gone-$id")
        gone.deleteRecursively()
        if (dir.isDirectory && !dir.renameTo(gone)) {
            if (!dir.deleteRecursively()) return@synchronized KodiChangeResult(false, emptyList())
        }
        gone.deleteRecursively()
        // what an add-on keeps for itself can hold links once add-ons may write there: a link is removed, never followed
        KodiStorage.deleteTree(File(dataDir, id))
        index.save(records.filter { it.id != id })
        KodiChangeResult(true, affected)
    }

    /** [KodiChangeResult.ok] is false when the add-on is not installed or the list could not be written */
    fun setEnabled(id: String, enabled: Boolean): KodiChangeResult = synchronized(LOCK) {
        val all = listUnlocked()
        val current = all.firstOrNull { it.id == id } ?: return@synchronized KodiChangeResult(false, emptyList())
        if (current.enabled == enabled) return@synchronized KodiChangeResult(true, emptyList())
        val after = KodiDependencies.withEnabled(all, id, enabled)
        val affected = KodiDependencies.changes(all, after, setOf(id))
        KodiChangeResult(index.save(after), affected)
    }

    // ------------------------------------------------------------------ clean-up

    /**
     * Cleans up what an interrupted install or removal left: unpacked folders and archives in the staging area that are older
     * than [maxAgeMillis] (the ones that a job of this run still works on or waits for the user with are left alone, for up to
     * [ACTIVE_MAX_AGE_MILLIS]), folders of removed add-ons, and the old version of an add-on whose update was interrupted (it is
     * brought back when the new one is not there). To be called when the Kodi screen opens; nothing calls it in the background.
     */
    fun sweep(now: Long = System.currentTimeMillis(), maxAgeMillis: Long = STAGING_MAX_AGE_MILLIS) {
        // The staging area first and without the lock: what it holds can be a gigabyte
        stagingDir.listFiles()?.forEach { f ->
            val age = now - f.lastModified()
            val activeSince = activeSince(f)
            val stale = if (activeSince != null) now - activeSince > ACTIVE_MAX_AGE_MILLIS else age > maxAgeMillis
            if (stale) {
                f.deleteRecursively()
                deactivate(f)
            }
        }
        synchronized(LOCK) {
            addonsDir.listFiles()?.forEach { f ->
                when {
                    f.name.startsWith(".gone-") || f.name.startsWith(".tmp-") -> f.deleteRecursively()
                    f.name.startsWith(".old-") -> {
                        val id = f.name.removePrefix(".old-")
                        val target = File(addonsDir, id)
                        if (KodiRules.isValidId(id) && !target.exists()) {
                            if (!f.renameTo(target)) log("Could not bring back $id", null) else log("Brought back $id after an interrupted update", null)
                        } else {
                            f.deleteRecursively()
                        }
                    }
                }
            }
        }
    }

    private fun deleteStaged(file: File?) {
        if (file == null) return
        val inside = try {
            file.canonicalPath.startsWith(stagingDir.canonicalPath + File.separator)
        } catch (e: IOException) {
            false
        }
        if (inside) file.delete()
    }

    private fun token(): String = UUID.randomUUID().toString().replace("-", "").take(16)

    private fun activate(file: File) {
        synchronized(ACTIVE) { ACTIVE[file.absolutePath] = System.currentTimeMillis() }
    }

    private fun deactivate(file: File) {
        synchronized(ACTIVE) { ACTIVE.remove(file.absolutePath) }
    }

    private fun activeSince(file: File): Long? = synchronized(ACTIVE) { ACTIVE[file.absolutePath] }

    companion object {
        /** All instances work on the same folder of the app, so they share one lock (held for short steps only) */
        private val LOCK = Any()

        /** The files and folders of the staging area that a job of this run works on or waits with, and since when */
        private val ACTIVE = HashMap<String, Long>()

        const val STAGING_MAX_AGE_MILLIS = 30L * 60 * 1000

        /** What a job keeps its staging files safe for: after this a forgotten one is swept like the others */
        const val ACTIVE_MAX_AGE_MILLIS = 12L * 60 * 60 * 1000

        fun sha256(file: File, control: KodiControl = KodiControl.NONE): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val total = file.length()
            val progress = KodiProgressGate(control, KodiPhase.CHECKING, total)
            var done = 0L
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (control.isCancelled()) throw KodiCancelled()
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                    done += n
                    progress.update(done)
                }
            }
            progress.finish(done)
            return hex(digest.digest())
        }

        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
