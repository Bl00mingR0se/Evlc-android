package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KodiDependenciesTest {
    private fun r(id: String, version: String = "1.0.0", enabled: Boolean = true, vararg requires: String) =
        TestSupport.record(id, version, enabled, *requires)

    private fun dep(spec: String): KodiDependency {
        val optional = spec.endsWith("?")
        val body = spec.removeSuffix("?")
        return KodiDependency(body.substringBefore('@'), if (body.contains('@')) body.substringAfter('@') else null, optional)
    }

    private fun needs(outlook: KodiOutlook) = outlook.needs.map { "${it.action}:${it.id}" }

    // ------------------------------------------------------------------ what the app provides

    @Test
    fun theInterfacesOfKodiAreProvidedByTheApp() {
        assertTrue(KodiHost.provides("xbmc.python"))
        assertTrue(KodiHost.provides("xbmc.gui"))
        assertTrue(KodiHost.provides("kodi.resource.images"))
        assertFalse(KodiHost.provides("script.module.requests"))
        assertFalse(KodiHost.provides("plugin.video.xbmc"))
        assertFalse(KodiHost.provides("xbmcfoo"))
    }

    // ------------------------------------------------------------------ the state of one thing that is needed

    @Test
    fun everyKindOfStatusIsTold() {
        val graph = KodiGraph(
            listOf(
                r("script.module.ok", "2.0.0"),
                r("script.module.old", "1.0.0"),
                r("script.module.off", "1.0.0", false),
                r("script.module.waits", "1.0.0", true, "script.module.missing"),
                r("script.module.fine", "1.0.0", true, "script.module.ok")
            )
        )
        assertEquals(KodiDependencyStatus.PROVIDED_BY_APP, graph.statusOf(dep("xbmc.python@3.0.1")))
        assertEquals(KodiDependencyStatus.INSTALLED, graph.statusOf(dep("script.module.ok")))
        assertEquals(KodiDependencyStatus.INSTALLED, graph.statusOf(dep("script.module.ok@2.0.0")))
        assertEquals(KodiDependencyStatus.INSTALLED, graph.statusOf(dep("script.module.fine")))
        assertEquals(KodiDependencyStatus.TOO_OLD, graph.statusOf(dep("script.module.old@1.5")))
        assertEquals(KodiDependencyStatus.DISABLED, graph.statusOf(dep("script.module.off")))
        assertEquals(KodiDependencyStatus.INSTALLED_NOT_READY, graph.statusOf(dep("script.module.waits")))
        assertEquals(KodiDependencyStatus.MISSING, graph.statusOf(dep("script.module.nowhere")))
    }

    @Test
    fun anAddonThatIsTooOldIsToldBeforeIsOff() {
        val graph = KodiGraph(listOf(r("script.module.x", "1.0.0", false)))
        assertEquals(KodiDependencyStatus.TOO_OLD, graph.statusOf(dep("script.module.x@2.0")))
        assertEquals(KodiDependencyStatus.DISABLED, graph.statusOf(dep("script.module.x@1.0")))
    }

    // ------------------------------------------------------------------ the outlook of an add-on

    @Test
    fun anAddonThatNeedsNothingButKodiIsSelfContained() {
        val graph = KodiGraph(listOf(r("plugin.video.a", "1.0.0", true, "xbmc.python@3.0.1")))
        val outlook = graph.outlookOf("plugin.video.a")!!
        assertEquals(KodiReadiness.SELF_CONTAINED, outlook.readiness)
        assertTrue(outlook.isReady)
        assertTrue(outlook.needs.isEmpty())
        assertTrue(outlook.unmet.isEmpty())
    }

    @Test
    fun anAddonWithAllItsModulesIsReady() {
        val graph = KodiGraph(listOf(r("plugin.video.a", "1.0.0", true, "xbmc.python", "script.module.m"), r("script.module.m")))
        assertEquals(KodiReadiness.READY, graph.outlookOf("plugin.video.a")!!.readiness)
        assertTrue(graph.isUsable("plugin.video.a"))
    }

    @Test
    fun anAddonWithAMissingModuleWaitsAndSaysWhatToInstall() {
        val graph = KodiGraph(listOf(r("plugin.video.a", "1.0.0", true, "script.module.m", "script.module.n@2.0")))
        val outlook = graph.outlookOf("plugin.video.a")!!
        assertEquals(KodiReadiness.WAITING, outlook.readiness)
        assertFalse(outlook.isReady)
        assertEquals(listOf("INSTALL:script.module.m", "INSTALL:script.module.n"), needs(outlook))
        assertEquals("2.0", outlook.needs[1].version)
        assertFalse(graph.isUsable("plugin.video.a"))
    }

    @Test
    fun aModuleThatIsTooOldMustBeUpdatedAndOneThatIsOffMustBeTurnedOn() {
        val graph = KodiGraph(
            listOf(
                r("plugin.video.a", "1.0.0", true, "script.module.old@2.0", "script.module.off"),
                r("script.module.old", "1.0.0"),
                r("script.module.off", "1.0.0", false)
            )
        )
        val outlook = graph.outlookOf("plugin.video.a")!!
        assertEquals(KodiReadiness.WAITING, outlook.readiness)
        assertEquals(listOf("UPDATE:script.module.old", "TURN_ON:script.module.off"), needs(outlook))
    }

    @Test
    fun whatAWaitingModuleNeedsItselfComesBeforeIt() {
        // A needs B, which is off and needs C, which is not installed: C first, then turn B on
        val graph = KodiGraph(listOf(r("plugin.video.a", "1.0.0", true, "script.module.b"), r("script.module.b", "1.0.0", false, "script.module.c")))
        assertEquals(listOf("INSTALL:script.module.c", "TURN_ON:script.module.b"), needs(graph.outlookOf("plugin.video.a")!!))
    }

    @Test
    fun aLongChainBreaksAtItsMissingEndWhateverTheOrderOfTheList() {
        val chain = listOf(r("a.a", "1.0.0", true, "b.b"), r("b.b", "1.0.0", true, "c.c"), r("c.c", "1.0.0", true, "d.d"))
        for (list in listOf(chain, chain.reversed())) {
            val graph = KodiGraph(list)
            assertEquals(KodiReadiness.WAITING, graph.outlookOf("a.a")!!.readiness)
            assertEquals(KodiDependencyStatus.INSTALLED_NOT_READY, graph.statusOf(dep("b.b")))
            assertEquals(listOf("INSTALL:d.d"), needs(graph.outlookOf("a.a")!!))
        }
        // with the end there, all of it works
        val complete = KodiGraph(chain + r("d.d"))
        assertTrue(listOf("a.a", "b.b", "c.c", "d.d").all { complete.isUsable(it) })
    }

    @Test
    fun addonsThatNeedEachOtherWorkWhenTheyAreAllThere() {
        val ring = KodiGraph(listOf(r("a.a", "1.0.0", true, "b.b"), r("b.b", "1.0.0", true, "a.a")))
        assertTrue(ring.isUsable("a.a"))
        assertTrue(ring.isUsable("b.b"))
        assertEquals(KodiReadiness.READY, ring.outlookOf("a.a")!!.readiness)
        // and the ring does not send the list of needs round and round
        val broken = KodiGraph(listOf(r("a.a", "1.0.0", true, "b.b"), r("b.b", "1.0.0", false, "a.a")))
        assertEquals(listOf("TURN_ON:b.b"), needs(broken.outlookOf("a.a")!!))
        assertFalse(broken.isUsable("a.a"))
    }

    @Test
    fun anOptionalModuleNeverMakesAnAddonWait() {
        val graph = KodiGraph(listOf(r("plugin.video.a", "1.0.0", true, "xbmc.python", "script.module.extra?")))
        val outlook = graph.outlookOf("plugin.video.a")!!
        assertEquals(KodiReadiness.SELF_CONTAINED, outlook.readiness)
        assertTrue(outlook.needs.isEmpty())
        assertEquals(listOf("script.module.extra"), outlook.optionalNotSatisfied.map { it.dependency.id })
    }

    @Test
    fun aTurnedOffAddonIsNeverUsable() {
        val graph = KodiGraph(listOf(r("plugin.video.a", "1.0.0", false)))
        assertFalse(graph.isUsable("plugin.video.a"))
    }

    @Test
    fun theOutlookOfSomethingNotInstalledIsNull() {
        assertNull(KodiGraph(emptyList()).outlookOf("plugin.video.a"))
    }

    @Test
    fun dependentsAreTheAddonsThatNameIt() {
        val graph = KodiGraph(
            listOf(
                r("plugin.video.b", "1.0.0", true, "script.module.m"),
                r("plugin.video.a", "1.0.0", true, "script.module.m"),
                r("plugin.video.c", "1.0.0", true, "script.module.m?"),
                r("script.module.m")
            )
        )
        assertEquals(listOf("plugin.video.a", "plugin.video.b"), graph.dependentsOf("script.module.m").map { it.id })
        assertEquals(listOf("plugin.video.a", "plugin.video.b", "plugin.video.c"), graph.dependentsOf("script.module.m", includeOptional = true).map { it.id })
        assertTrue(graph.dependentsOf("plugin.video.a").isEmpty())
    }

    // ------------------------------------------------------------------ in which order the pieces came

    @Test
    fun anAddonThatNeedsNothingIsStandalone() {
        val planned = KodiDependencies.plan(emptyList(), listOf(r("plugin.video.a", "1.0.0", true, "xbmc.python")))
        assertEquals(KodiInstallOrder.STANDALONE, planned.single().order)
        assertEquals(KodiReadiness.SELF_CONTAINED, planned.single().outlook.readiness)
    }

    @Test
    fun dependenciesFirstWorksAtOnce() {
        val installed = listOf(r("script.module.m"))
        val planned = KodiDependencies.plan(installed, listOf(r("plugin.video.a", "1.0.0", true, "xbmc.python", "script.module.m")))
        assertEquals(KodiInstallOrder.DEPENDENCIES_FIRST, planned.single().order)
        assertEquals(KodiReadiness.READY, planned.single().outlook.readiness)
        assertTrue(planned.single().inSameArchive.isEmpty())
    }

    @Test
    fun theAddonFirstWaitsForWhatItNeeds() {
        val planned = KodiDependencies.plan(emptyList(), listOf(r("plugin.video.a", "1.0.0", true, "xbmc.python", "script.module.m", "script.module.n")))
        val one = planned.single()
        assertEquals(KodiInstallOrder.ADDON_FIRST, one.order)
        assertEquals(KodiReadiness.WAITING, one.outlook.readiness)
        assertEquals(listOf("INSTALL:script.module.m", "INSTALL:script.module.n"), needs(one.outlook))
    }

    @Test
    fun anAddonWhoseModuleIsOnlyTurnedOffIsAddonFirstToo() {
        val planned = KodiDependencies.plan(listOf(r("script.module.m", "1.0.0", false)), listOf(r("plugin.video.a", "1.0.0", true, "script.module.m")))
        assertEquals(KodiInstallOrder.ADDON_FIRST, planned.single().order)
        assertEquals(listOf("TURN_ON:script.module.m"), needs(planned.single().outlook))
    }

    @Test
    fun oneModuleThereAndOneMissingWaitsForTheMissingOne() {
        val planned = KodiDependencies.plan(listOf(r("script.module.m")), listOf(r("plugin.video.a", "1.0.0", true, "script.module.m", "script.module.n")))
        assertEquals(KodiInstallOrder.ADDON_FIRST, planned.single().order)
        assertEquals(listOf("INSTALL:script.module.n"), needs(planned.single().outlook))
    }

    @Test
    fun anArchiveWithTheAddonAndItsModuleIsTogether() {
        val planned = KodiDependencies.plan(
            emptyList(),
            listOf(r("plugin.video.a", "1.0.0", true, "xbmc.python", "script.module.m"), r("script.module.m", "1.0.0", true, "xbmc.python"))
        )
        assertEquals(KodiInstallOrder.TOGETHER, planned[0].order)
        assertEquals(listOf("script.module.m"), planned[0].inSameArchive)
        assertEquals(KodiReadiness.READY, planned[0].outlook.readiness)
        assertEquals(KodiInstallOrder.STANDALONE, planned[1].order)
    }

    @Test
    fun theArchiveWithOnlyOneOfTwoModulesIsAddonFirstForTheOther() {
        val planned = KodiDependencies.plan(
            emptyList(),
            listOf(r("plugin.video.a", "1.0.0", true, "script.module.m", "script.module.n"), r("script.module.m"))
        )
        assertEquals(KodiInstallOrder.ADDON_FIRST, planned[0].order)
        assertEquals(listOf("script.module.m"), planned[0].inSameArchive)
        assertEquals(listOf("INSTALL:script.module.n"), needs(planned[0].outlook))
    }

    @Test
    fun anUpdateReplacesTheInstalledAddonWithTheSameId() {
        val installed = listOf(r("plugin.video.a", "1.0.0", true, "script.module.m"))
        val planned = KodiDependencies.plan(installed, listOf(r("plugin.video.a", "2.0.0", true, "xbmc.python")))
        // the new version needs nothing, whatever the old one did
        assertEquals(KodiInstallOrder.STANDALONE, planned.single().order)
    }

    @Test
    fun aModuleThatIsInstalledButTooOldMakesTheAddonWaitForAnUpdate() {
        val planned = KodiDependencies.plan(listOf(r("script.module.m", "1.0.0")), listOf(r("plugin.video.a", "1.0.0", true, "script.module.m@2.0")))
        assertEquals(KodiInstallOrder.ADDON_FIRST, planned.single().order)
        assertEquals(listOf("UPDATE:script.module.m"), needs(planned.single().outlook))
    }

    // ------------------------------------------------------------------ what a change does to the others

    @Test
    fun theModuleThatComesAfterTheAddonUnlocksIt() {
        val before = listOf(r("plugin.video.a", "1.0.0", true, "script.module.m"))
        val after = before + r("script.module.m")
        val changes = KodiDependencies.changes(before, after, setOf("script.module.m"))
        val change = changes.single()
        assertEquals("plugin.video.a", change.record.id)
        assertTrue(change.unlocked)
        assertFalse(change.stopped)
        assertFalse(change.stillWaiting)
        assertEquals(KodiReadiness.WAITING, change.before)
        assertEquals(KodiReadiness.READY, change.after.readiness)
    }

    @Test
    fun takingAModuleAwayStopsWhatNeededIt() {
        val before = listOf(r("plugin.video.a", "1.0.0", true, "script.module.m"), r("script.module.m"))
        val changes = KodiDependencies.changes(before, KodiDependencies.without(before, "script.module.m"), setOf("script.module.m"))
        val change = changes.single()
        assertTrue(change.stopped)
        assertEquals(listOf("INSTALL:script.module.m"), needs(change.after))
    }

    @Test
    fun aModuleThatIsTurnedOffStopsWhatNeededIt() {
        val before = listOf(r("plugin.video.a", "1.0.0", true, "script.module.m"), r("script.module.m"))
        val changes = KodiDependencies.changes(before, KodiDependencies.withEnabled(before, "script.module.m", false), setOf("script.module.m"))
        assertTrue(changes.single().stopped)
        assertEquals(listOf("TURN_ON:script.module.m"), needs(changes.single().after))
        // and turned on again, it works again
        val off = KodiDependencies.withEnabled(before, "script.module.m", false)
        assertTrue(KodiDependencies.changes(off, before, setOf("script.module.m")).single().unlocked)
    }

    @Test
    fun anAddonThatStillLacksSomethingIsToldToo() {
        val before = listOf(r("plugin.video.a", "1.0.0", true, "script.module.m", "script.module.n"))
        val after = before + r("script.module.m")
        val change = KodiDependencies.changes(before, after, setOf("script.module.m")).single()
        assertTrue(change.stillWaiting)
        assertFalse(change.unlocked)
        assertEquals(listOf("INSTALL:script.module.n"), needs(change.after))
    }

    @Test
    fun whatIsNotAffectedIsNotListed() {
        val before = listOf(r("plugin.video.a", "1.0.0", true, "script.module.m"), r("plugin.video.other", "1.0.0", true, "xbmc.python"))
        val after = before + r("script.module.m")
        val changes = KodiDependencies.changes(before, after, setOf("script.module.m"))
        assertEquals(listOf("plugin.video.a"), changes.map { it.record.id })
    }

    @Test
    fun theAddonsThatWereTouchedAreNotTheirOwnDependents() {
        val before = listOf(r("script.module.m", "1.0.0", true, "script.module.n"), r("script.module.n"))
        val after = before.map { if (it.id == "script.module.n") it.copy(enabled = false) else it }
        val changes = KodiDependencies.changes(before, after, setOf("script.module.n"))
        assertEquals(listOf("script.module.m"), changes.map { it.record.id })
    }

    @Test
    fun theDependentsAreListedByName() {
        val before = listOf(r("plugin.video.b", "1.0.0", true, "script.module.m"), r("plugin.video.a", "1.0.0", true, "script.module.m"))
        val after = before + r("script.module.m")
        assertEquals(listOf("plugin.video.a", "plugin.video.b"), KodiDependencies.changes(before, after, setOf("script.module.m")).map { it.record.id })
    }

    @Test
    fun removingAndSwitchingMakeNewListsAndKeepTheOldOnes() {
        val list = listOf(r("a.a"), r("b.b"))
        assertEquals(listOf("a.a"), KodiDependencies.without(list, "b.b").map { it.id })
        assertEquals(2, list.size)
        val switched = KodiDependencies.withEnabled(list, "a.a", false)
        assertFalse(switched[0].enabled)
        assertTrue(switched[1].enabled)
        assertTrue(list[0].enabled)
    }
}
