package org.videolan.vlc.addons.kodi

/**
 * What the app itself provides to the Kodi add-ons. The ids of Kodi's own interfaces ("xbmc.python", "xbmc.gui", "kodi.*"
 * ...) are not add-ons that could be installed: they name what Kodi offers, so an add-on that needs one of them is not waiting
 * for anything that the user could do. (That the app can really run the Python of such an add-on is a different matter, and
 * not what this is about.)
 */
object KodiHost {
    fun provides(id: String): Boolean = id.startsWith("xbmc.") || id.startsWith("kodi.")
}

/** How one thing that an add-on needs stands right now */
enum class KodiDependencyStatus {
    /** Kodi's own interface: nothing to install */
    PROVIDED_BY_APP,

    /** Installed, turned on, new enough, and itself able to work */
    INSTALLED,

    /** Installed, turned on and new enough, but something that it needs itself is missing: it waits as well */
    INSTALLED_NOT_READY,

    /** Installed, but turned off */
    DISABLED,

    /** Installed, but older than the version that is asked for */
    TOO_OLD,

    /** Not installed */
    MISSING
}

/**
 * Whether an add-on has what it needs. An add-on always installs, whatever is missing: it then waits, and starts to work as soon
 * as the last thing that it needs is there, in whichever order the user installs them.
 */
enum class KodiReadiness {
    /** It needs nothing but Kodi's own interfaces */
    SELF_CONTAINED,

    /** Everything that it needs is there and works */
    READY,

    /** Something that it needs is missing, off, too old, or waiting itself */
    WAITING
}

/** What the user can do about a dependency that is not satisfied */
enum class KodiNeedAction { INSTALL, UPDATE, TURN_ON }

class KodiNeed(val id: String, val action: KodiNeedAction, val version: String?)

class KodiDependencyState(val dependency: KodiDependency, val status: KodiDependencyStatus, val installedVersion: String?) {
    val isSatisfied: Boolean get() = status == KodiDependencyStatus.PROVIDED_BY_APP || status == KodiDependencyStatus.INSTALLED
}

/**
 * The outlook of one add-on: [states] of everything that it names (the optional ones too), what that makes of it ([readiness]),
 * and [needs], the things that the user has to do for it to work, deepest first (what a waiting dependency itself needs comes
 * before it). Optional dependencies never make an add-on wait.
 */
class KodiOutlook(val readiness: KodiReadiness, val states: List<KodiDependencyState>, val needs: List<KodiNeed>) {
    val isReady: Boolean get() = readiness != KodiReadiness.WAITING

    /** The direct dependencies that are required and not satisfied */
    val unmet: List<KodiDependencyState> get() = states.filter { !it.dependency.optional && !it.isSatisfied }

    /** The optional ones that are not there: shown as information, they never block */
    val optionalNotSatisfied: List<KodiDependencyState> get() = states.filter { it.dependency.optional && !it.isSatisfied }
}

/**
 * In which order an add-on and what it needs came to the phone, from the add-on's point of view. The user can install the pieces of
 * a big add-on in any order (a dependency first, or the add-on first), and the screen says which it was.
 */
enum class KodiInstallOrder {
    /** It needs nothing that could be installed */
    STANDALONE,

    /** What it needs was installed before it: it works at once ("dependencies first") */
    DEPENDENCIES_FIRST,

    /** What it needs came in the same archive: it works at once */
    TOGETHER,

    /** It came before something that it needs, or something that it needs is off or too old: it waits ("add-on first") */
    ADDON_FIRST
}

/** An add-on that is about to be installed, and how it will stand once it is */
class KodiPlanned(
    val record: KodiRecord,
    val order: KodiInstallOrder,
    val outlook: KodiOutlook,
    /** The ids that it needs and that the same archive brings */
    val inSameArchive: List<String>
)

/** An add-on that was installed before, and what a change (an install, a removal, turning something off) did to it */
class KodiDependentChange(val record: KodiRecord, val before: KodiReadiness, val after: KodiOutlook) {
    /** It was waiting and has everything now */
    val unlocked: Boolean get() = before == KodiReadiness.WAITING && after.readiness != KodiReadiness.WAITING

    /** It worked and does not any more */
    val stopped: Boolean get() = before != KodiReadiness.WAITING && after.readiness == KodiReadiness.WAITING

    /** It waits, and still did after the change: what it still lacks is in [after] */
    val stillWaiting: Boolean get() = before == KodiReadiness.WAITING && after.readiness == KodiReadiness.WAITING
}

/**
 * The picture of a set of installed add-ons and what they need of each other. Nothing here reads a file: it is made from records,
 * so it can also be made for the set that an install, a removal or turning something off WOULD give, to tell the user first.
 *
 * Whether an add-on is able to work is decided for all of them together (the greatest set in which each one has everything that it
 * needs inside the set), so a ring of add-ons that need each other works when they are all there, and a long chain breaks at
 * its missing end whatever the order of the list.
 */
class KodiGraph(records: Collection<KodiRecord>) {
    private val byId: Map<String, KodiRecord> = records.associateBy { it.id }
    private val usable: Set<String> = computeUsable()

    fun contains(id: String): Boolean = id in byId

    /** True when the add-on is turned on and has everything that it needs (the add-ons that it needs counted the same way) */
    fun isUsable(id: String): Boolean = id in usable

    fun statusOf(dependency: KodiDependency): KodiDependencyStatus {
        if (KodiHost.provides(dependency.id)) return KodiDependencyStatus.PROVIDED_BY_APP
        val have = byId[dependency.id] ?: return KodiDependencyStatus.MISSING
        if (!versionAtLeast(have.version, dependency)) return KodiDependencyStatus.TOO_OLD
        if (!have.enabled) return KodiDependencyStatus.DISABLED
        return if (have.id in usable) KodiDependencyStatus.INSTALLED else KodiDependencyStatus.INSTALLED_NOT_READY
    }

    /** The outlook of an installed add-on, null when it is not in the set */
    fun outlookOf(id: String): KodiOutlook? {
        val record = byId[id] ?: return null
        return outlookFor(record.requires, record.id)
    }

    /** The outlook of a list of dependencies, as the add-on [self] (which a chain of needs does not go back into) would have it */
    fun outlookFor(requires: List<KodiDependency>, self: String? = null): KodiOutlook {
        val states = requires.map { KodiDependencyState(it, statusOf(it), byId[it.id]?.version) }
        val required = states.filter { !it.dependency.optional }
        val readiness = when {
            required.any { !it.isSatisfied } -> KodiReadiness.WAITING
            required.all { it.status == KodiDependencyStatus.PROVIDED_BY_APP } -> KodiReadiness.SELF_CONTAINED
            else -> KodiReadiness.READY
        }
        val visited = HashSet<String>()
        if (self != null) visited.add(self)
        val needs = LinkedHashMap<String, KodiNeed>()
        collectNeeds(states, visited, needs)
        return KodiOutlook(readiness, states, needs.values.toList())
    }

    /** The add-ons that name [id] among what they need (the optional mention does not count unless [includeOptional]) */
    fun dependentsOf(id: String, includeOptional: Boolean = false): List<KodiRecord> =
        byId.values.filter { r -> r.id != id && r.requires.any { it.id == id && (includeOptional || !it.optional) } }
            .sortedBy { it.name.lowercase() }

    private fun collectNeeds(states: List<KodiDependencyState>, visited: MutableSet<String>, needs: MutableMap<String, KodiNeed>) {
        for (state in states) {
            if (state.dependency.optional) continue
            val dependency = state.dependency
            when (state.status) {
                KodiDependencyStatus.MISSING -> needs.putIfAbsent(dependency.id, KodiNeed(dependency.id, KodiNeedAction.INSTALL, dependency.version))
                KodiDependencyStatus.TOO_OLD -> needs.putIfAbsent(dependency.id, KodiNeed(dependency.id, KodiNeedAction.UPDATE, dependency.version))
                KodiDependencyStatus.DISABLED, KodiDependencyStatus.INSTALLED_NOT_READY -> {
                    // What it needs itself comes first: it is what has to be done before this one can work
                    if (visited.add(dependency.id)) {
                        val own = byId[dependency.id]
                        if (own != null) collectNeeds(own.requires.map { KodiDependencyState(it, statusOf(it), byId[it.id]?.version) }, visited, needs)
                    }
                    if (state.status == KodiDependencyStatus.DISABLED) {
                        needs.putIfAbsent(dependency.id, KodiNeed(dependency.id, KodiNeedAction.TURN_ON, dependency.version))
                    }
                }
                else -> {}
            }
        }
    }

    private fun computeUsable(): Set<String> {
        val set = HashSet<String>()
        for (record in byId.values) if (record.enabled) set.add(record.id)
        var changed = true
        while (changed) {
            changed = false
            for (id in set.toList()) {
                val record = byId.getValue(id)
                val has = record.requires.all { dependency ->
                    dependency.optional || KodiHost.provides(dependency.id) ||
                        byId[dependency.id]?.let { it.id in set && versionAtLeast(it.version, dependency) } == true
                }
                if (!has) {
                    set.remove(id)
                    changed = true
                }
            }
        }
        return set
    }

    private fun versionAtLeast(have: String, dependency: KodiDependency): Boolean =
        dependency.version == null || KodiRules.compareVersions(have, dependency.version) >= 0
}

/** What an install, a removal or a switch does to the add-ons around it, computed before and after it is done */
object KodiDependencies {
    /**
     * How the add-ons of [incoming] (the content of one archive) stand once they are installed on top of [installed], and in
     * which order they came: see [KodiInstallOrder]. An add-on of the archive replaces the installed one with the same id.
     */
    fun plan(installed: List<KodiRecord>, incoming: List<KodiRecord>): List<KodiPlanned> {
        val ids = incoming.map { it.id }.toSet()
        val after = KodiGraph(installed.filter { it.id !in ids } + incoming)
        return incoming.map { record ->
            val outlook = after.outlookOf(record.id) ?: after.outlookFor(record.requires, record.id)
            val needed = record.requires.filter { !it.optional && !KodiHost.provides(it.id) }
            val same = needed.map { it.id }.filter { it in ids && it != record.id }
            val order = when {
                needed.isEmpty() -> KodiInstallOrder.STANDALONE
                outlook.readiness == KodiReadiness.WAITING -> KodiInstallOrder.ADDON_FIRST
                same.isNotEmpty() -> KodiInstallOrder.TOGETHER
                else -> KodiInstallOrder.DEPENDENCIES_FIRST
            }
            KodiPlanned(record, order, outlook, same)
        }
    }

    /**
     * What the change from [before] to [after] did to the add-ons that were there before and are not [touched] themselves: the
     * ones whose readiness changed (unlocked or stopped), and the ones that directly name a touched add-on and still wait.
     */
    fun changes(before: List<KodiRecord>, after: List<KodiRecord>, touched: Set<String>): List<KodiDependentChange> {
        val graphBefore = KodiGraph(before)
        val graphAfter = KodiGraph(after)
        val result = ArrayList<KodiDependentChange>()
        for (record in after) {
            if (record.id in touched || !graphBefore.contains(record.id)) continue
            val was = graphBefore.outlookOf(record.id)?.readiness ?: continue
            val now = graphAfter.outlookOf(record.id) ?: continue
            val namesTouched = record.requires.any { !it.optional && it.id in touched }
            if (was != now.readiness || (namesTouched && now.readiness == KodiReadiness.WAITING)) {
                result.add(KodiDependentChange(record, was, now))
            }
        }
        return result.sortedBy { it.record.name.lowercase() }
    }

    /** The records as they would be with [id] gone */
    fun without(records: List<KodiRecord>, id: String): List<KodiRecord> = records.filter { it.id != id }

    /** The records as they would be with [id] turned on or off */
    fun withEnabled(records: List<KodiRecord>, id: String, enabled: Boolean): List<KodiRecord> =
        records.map { if (it.id == id) it.copy(enabled = enabled) else it }
}
