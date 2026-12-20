package org.videolan.vlc.addons

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonRouterTest {
    @Test
    fun kodiNamesGoToTheKodiSide() {
        assertEquals(AddonRoute.KODI, AddonRouter.routeForName("plugin.video.otaku.kodi"))
        assertEquals(AddonRoute.KODI, AddonRouter.routeForName("Otaku.KODI"))
        assertEquals(AddonRoute.KODI, AddonRouter.routeForName("  my addon.kodi  "))
    }

    @Test
    fun everythingElseStaysOnTheStandardPath() {
        assertEquals(AddonRoute.STANDARD, AddonRouter.routeForName("theme.zip"))
        assertEquals(AddonRoute.STANDARD, AddonRouter.routeForName("addon.kodi.zip"))
        assertEquals(AddonRoute.STANDARD, AddonRouter.routeForName("kodi"))
        assertEquals(AddonRoute.STANDARD, AddonRouter.routeForName("notkodi"))
        assertEquals(AddonRoute.STANDARD, AddonRouter.routeForName(""))
        assertEquals(AddonRoute.STANDARD, AddonRouter.routeForName(null))
    }

    @Test
    fun aNameThatIsOnlyTheExtensionIsNotAKodiFile() {
        assertEquals(AddonRoute.STANDARD, AddonRouter.routeForName(".kodi"))
    }

    @Test
    fun theKodiButtonAlsoTakesZipFiles() {
        assertTrue(AddonRouter.isKodiPickerName("script.module.soupsieve-2.4.1.zip"))
        assertTrue(AddonRouter.isKodiPickerName("Otaku.KODI"))
        assertFalse(AddonRouter.isKodiPickerName(".zip"))
        assertFalse(AddonRouter.isKodiPickerName("notes.txt"))
        assertFalse(AddonRouter.isKodiPickerName(null))
        // the general button still sends a .zip to the standard side
        assertEquals(AddonRoute.STANDARD, AddonRouter.routeForName("x.zip"))
    }

    @Test
    fun theGitHubImportIsAlwaysKodi() {
        assertEquals(AddonRoute.KODI, AddonRouter.routeForGitHub())
    }
}
