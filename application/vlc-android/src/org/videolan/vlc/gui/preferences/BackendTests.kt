package org.videolan.vlc.gui.preferences

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

/**
 * EVLC: "Backend tests" under Settings > Advanced. It opens the test screens of the add-on engine (the engine tests, the Python
 * test, the add-on browser). Those screens are part of the test (debug) builds only, so the entry is shown there only
 * (PreferenceVisibilityManager). The screen is found by its class name in the manifest of the app itself: the stable build has no
 * such class, and then [intent] gives null.
 */
object BackendTests {
    /** The key of the entry in preferences_adv.xml */
    const val KEY = "evlc_backend_tests"

    /** The test screen (module app, source set debug); an explicit class name, so no intent filter and no icon are needed */
    private const val SCREEN = "org.videolan.mobile.app.spike.EngineSpikeActivity"

    /** The intent that opens the test screen, or null when this build does not have it */
    @Suppress("DEPRECATION")
    fun intent(context: Context): Intent? {
        val component = ComponentName(context.packageName, SCREEN)
        return try {
            context.packageManager.getActivityInfo(component, 0)
            Intent().setComponent(component)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
    }
}
