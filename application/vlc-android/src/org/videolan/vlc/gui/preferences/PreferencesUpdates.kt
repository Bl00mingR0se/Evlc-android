package org.videolan.vlc.gui.preferences

import android.content.SharedPreferences
import android.os.Bundle
import android.text.format.DateUtils
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.videolan.vlc.R
import org.videolan.vlc.gui.update.UpdateAvailableDialog
import org.videolan.vlc.update.BuildVersion
import org.videolan.vlc.update.CheckResult
import org.videolan.vlc.update.GitHubReleaseChecker
import org.videolan.vlc.update.UpdateChannel
import org.videolan.vlc.update.UpdateDownloader
import org.videolan.vlc.update.UpdateScheduler
import org.videolan.vlc.update.UpdateSettings

/**
 * Settings, Updates: which kind of build this is and so which releases it follows (a stable build follows the releases,
 * a test build the test builds), the version that runs, the daily look for a newer build (off until it is turned on here)
 * and "Check for updates now", which looks at once and offers the newer build. What the look does is in
 * [GitHubReleaseChecker], the offer in [UpdateAvailableDialog].
 */
class PreferencesUpdates : BasePreferenceFragment(), SharedPreferences.OnSharedPreferenceChangeListener {

    private var checking: Job? = null

    override fun getTitleId() = R.string.evlc_update_title

    override fun getXml() = R.xml.preferences_updates

    override fun onCreatePreferences(bundle: Bundle?, s: String?) {
        super.onCreatePreferences(bundle, s)
        val app = requireContext().applicationContext
        val beta = UpdateChannel.of(app.packageName) == UpdateChannel.BETA
        findPreference<Preference>(KEY_CHANNEL)?.summary = getString(if (beta) R.string.evlc_update_channel_beta else R.string.evlc_update_channel_stable)
        findPreference<Preference>(KEY_INSTALLED)?.summary = GitHubReleaseChecker.installedName(app)
    }

    override fun onStart() {
        super.onStart()
        preferenceScreen.sharedPreferences!!.registerOnSharedPreferenceChangeListener(this)
        val app = requireContext().applicationContext
        // A downloaded file of a build that is installed now (or of an older one) is of no use
        UpdateDownloader.cleanInstalled(app, BuildVersion.parse(GitHubReleaseChecker.installedName(app)))
        showLastCheck()
        // Opened from the notice of a newer build: look again and offer it
        if (arguments?.getBoolean(ARG_CHECK, false) == true) {
            arguments?.putBoolean(ARG_CHECK, false)
            checkNow()
        }
    }

    override fun onStop() {
        super.onStop()
        preferenceScreen.sharedPreferences!!.unregisterOnSharedPreferenceChangeListener(this)
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (key == UpdateSettings.KEY_AUTO || key == UpdateSettings.KEY_WIFI_ONLY) UpdateScheduler.apply(requireContext())
    }

    override fun onPreferenceTreeClick(preference: Preference): Boolean {
        if (preference.key == KEY_CHECK) {
            checkNow()
            return true
        }
        return super.onPreferenceTreeClick(preference)
    }

    private fun showLastCheck() {
        val context = requireContext()
        val last = UpdateSettings.lastCheck(context)
        findPreference<Preference>(KEY_CHECK)?.summary = if (last == 0L) {
            getString(R.string.evlc_update_check_never)
        } else {
            getString(R.string.evlc_update_check_last, DateUtils.formatDateTime(context, last, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME))
        }
    }

    /** Looks at once, and offers the newer build, or says why there is no answer */
    private fun checkNow() {
        if (checking?.isActive == true) return
        val activity = activity as? AppCompatActivity ?: return
        findPreference<Preference>(KEY_CHECK)?.summary = getString(R.string.evlc_update_checking)
        checking = viewLifecycleOwner.lifecycleScope.launch {
            val outcome = GitHubReleaseChecker.check(activity)
            UpdateSettings.markChecked(activity)
            showLastCheck()
            when (outcome) {
                is CheckResult.Available -> UpdateAvailableDialog.show(activity, outcome)
                is CheckResult.UpToDate -> Toast.makeText(activity, activity.getString(R.string.evlc_update_up_to_date, outcome.installed), Toast.LENGTH_LONG).show()
                is CheckResult.Failed -> Toast.makeText(activity, UpdateAvailableDialog.messageOf(outcome.problem), Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        /** Set in the arguments to look for a newer build as soon as the screen is open (the notice of a newer build does) */
        const val ARG_CHECK = "check_now"
        private const val KEY_CHANNEL = "update_channel"
        private const val KEY_INSTALLED = "update_installed"
        private const val KEY_CHECK = "update_check"
    }
}
