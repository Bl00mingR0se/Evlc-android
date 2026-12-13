package org.videolan.vlc.update

import android.content.Context
import org.videolan.tools.Settings
import org.videolan.tools.putSingle

/**
 * What the updater remembers (in the settings of the app). The two switches are the ones of the screen
 * res/xml/preferences_updates.xml. The daily look for a newer build is off until the user turns it on: nothing is asked of
 * GitHub on its own before that, a look happens only when the user presses "Check for updates now".
 */
object UpdateSettings {
    const val KEY_AUTO = "evlc_update_auto"
    const val KEY_WIFI_ONLY = "evlc_update_wifi_only"
    private const val KEY_SKIPPED = "evlc_update_skipped"
    private const val KEY_NOTIFIED = "evlc_update_notified"
    private const val KEY_LAST_CHECK = "evlc_update_last_check"

    fun auto(context: Context) = Settings.getInstance(context).getBoolean(KEY_AUTO, false)

    fun wifiOnly(context: Context) = Settings.getInstance(context).getBoolean(KEY_WIFI_ONLY, true)

    /** The version the user chose to skip: the daily look does not tell about it again */
    fun skipped(context: Context): String? = Settings.getInstance(context).getString(KEY_SKIPPED, null)

    fun skip(context: Context, version: String) = Settings.getInstance(context).putSingle(KEY_SKIPPED, version)

    /** The version the user was told about by a notice: it is told about once */
    fun notified(context: Context): String? = Settings.getInstance(context).getString(KEY_NOTIFIED, null)

    fun setNotified(context: Context, version: String) = Settings.getInstance(context).putSingle(KEY_NOTIFIED, version)

    /** When the last look for a newer build ended, in milliseconds since 1970 (0 when there was none) */
    fun lastCheck(context: Context) = Settings.getInstance(context).getLong(KEY_LAST_CHECK, 0L)

    fun markChecked(context: Context) = Settings.getInstance(context).putSingle(KEY_LAST_CHECK, System.currentTimeMillis())
}
