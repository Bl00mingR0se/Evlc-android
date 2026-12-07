package org.videolan.vlc.gui.preferences

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.CheckBoxPreference
import androidx.preference.Preference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.videolan.vlc.R
import org.videolan.vlc.cloud.CloudDvr
import org.videolan.vlc.cloud.CloudSignIn
import org.videolan.vlc.cloud.CloudUploader
import org.videolan.vlc.cloud.GoogleAuth
import org.videolan.vlc.cloud.MicrosoftAuth
import org.videolan.vlc.cloud.NeedsLinkException
import org.videolan.vlc.gui.helpers.hf.RecordingFolderPicker.Companion.pickRecordingFolder
import org.videolan.vlc.recording.RecordingDestination
import org.videolan.vlc.recording.RecordingSetup

/**
 * Settings, Recording and Cloud DVR: choose the folder the recordings are saved to, or turn the copy of the recordings
 * to Google Drive or OneDrive on, sign in to the account, and check the shared folder. Recording and the DVR browser
 * are only available once one of them is set up ([RecordingSetup]). What the cloud part does is in [CloudDvr], the
 * sign-in itself in [CloudSignIn] (the first-run screen offers it too).
 */
class PreferencesCloudDvr : BasePreferenceFragment(), SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var statusPreference: Preference
    private lateinit var folderPreference: Preference
    private lateinit var enablePreference: CheckBoxPreference
    private lateinit var accountPreference: Preference
    private lateinit var checkPreference: Preference

    private val signIn by lazy(LazyThreadSafetyMode.NONE) { CloudSignIn(requireActivity()) }

    override fun getTitleId() = R.string.cloud_dvr_title

    override fun getXml() = R.xml.preferences_cloud_dvr

    override fun onCreatePreferences(bundle: Bundle?, s: String?) {
        super.onCreatePreferences(bundle, s)
        statusPreference = findPreference(KEY_STATUS)!!
        folderPreference = findPreference(KEY_FOLDER_ROW)!!
        enablePreference = findPreference(CloudDvr.KEY_ENABLED)!!
        accountPreference = findPreference(KEY_ACCOUNT_ROW)!!
        checkPreference = findPreference(KEY_CHECK)!!
        enablePreference.setOnPreferenceChangeListener { _, newValue ->
            if (newValue == true && !CloudDvr.isLinked(requireContext())) {
                // Nothing to copy to yet: ask which service to sign in to. The switch turns itself on once that worked.
                chooseService()
                false
            } else {
                true
            }
        }
    }

    override fun onStart() {
        super.onStart()
        preferenceScreen.sharedPreferences!!.registerOnSharedPreferenceChangeListener(this)
        refresh()
    }

    override fun onStop() {
        super.onStop()
        preferenceScreen.sharedPreferences!!.unregisterOnSharedPreferenceChangeListener(this)
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        // Switched off: the uploads that are queued or under way stop
        if (key == CloudDvr.KEY_ENABLED && !CloudDvr.isEnabled(requireContext())) CloudUploader.cancelAll(requireContext())
        if (key == CloudDvr.KEY_ENABLED || key == CloudDvr.KEY_PROVIDER || key == CloudDvr.KEY_ACCOUNT || key == RecordingDestination.KEY_FOLDER) refresh()
    }

    override fun onPreferenceTreeClick(preference: Preference): Boolean {
        when (preference.key) {
            KEY_FOLDER_ROW -> chooseFolder()
            KEY_ACCOUNT_ROW -> if (CloudDvr.isLinked(requireContext())) askToSignOut() else chooseService()
            KEY_CHECK -> checkFolder()
            KEY_SETUP -> showSetupInformation()
            else -> return super.onPreferenceTreeClick(preference)
        }
        return true
    }

    /** Shows which account is linked, and the state of the switch, from the settings */
    private fun refresh() {
        val app = requireContext().applicationContext
        val provider = CloudDvr.provider(app)
        val account = CloudDvr.accountName(app)
        accountPreference.summary = when {
            provider == null -> getString(R.string.cloud_dvr_not_linked)
            account == null -> getString(R.string.cloud_dvr_linked_to, provider.title)
            else -> getString(R.string.cloud_dvr_linked_to_account, provider.title, account)
        }
        val enabled = CloudDvr.isEnabled(app)
        if (enablePreference.isChecked != enabled) enablePreference.isChecked = enabled
        folderPreference.summary = when {
            RecordingSetup.hasFolder(app) -> getString(R.string.recording_folder_set, RecordingDestination.describe(app))
            RecordingDestination.getFolder(app) != null -> getString(R.string.recording_folder_lost, RecordingDestination.describe(app))
            else -> getString(R.string.recording_folder_none)
        }
        statusPreference.summary = getString(if (RecordingSetup.isDone(app)) R.string.recording_status_on else R.string.recording_status_off)
    }

    /** Opens the folder picker. When a folder is already set, asks first whether to choose another one or to stop using it. */
    private fun chooseFolder() {
        val app = requireContext().applicationContext
        if (RecordingDestination.getFolder(app) == null) {
            requireActivity().pickRecordingFolder()
            return
        }
        val choices = arrayOf(getString(R.string.recording_folder_choose_another), getString(R.string.recording_folder_remove))
        android.app.AlertDialog.Builder(requireActivity())
                .setTitle(RecordingDestination.describe(app))
                .setItems(choices) { _, which ->
                    if (which == 0) {
                        requireActivity().pickRecordingFolder()
                    } else {
                        RecordingDestination.clear(app)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
    }

    /** Asks which service to sign in to, then starts that sign-in */
    private fun chooseService() {
        val providers = CloudDvr.Provider.values()
        android.app.AlertDialog.Builder(requireActivity())
                .setTitle(R.string.cloud_dvr_choose_title)
                .setItems(providers.map { it.title }.toTypedArray()) { _, which ->
                    when (providers[which]) {
                        CloudDvr.Provider.GOOGLE -> signIn.linkGoogle()
                        CloudDvr.Provider.MICROSOFT -> signIn.linkMicrosoft()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
    }

    private fun askToSignOut() {
        val provider = CloudDvr.provider(requireContext()) ?: return
        android.app.AlertDialog.Builder(requireActivity())
                .setTitle(getString(R.string.cloud_dvr_unlink_title, provider.title))
                .setMessage(R.string.cloud_dvr_unlink_message)
                .setPositiveButton(R.string.cloud_dvr_unlink) { _, _ -> CloudDvr.unlink(requireContext()) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
    }

    /** Finds or creates the EVLC DVR folder of the account and counts what the index files of the phones hold */
    private fun checkFolder() {
        val app = requireContext().applicationContext
        val service = CloudDvr.service(app)
        if (service == null) {
            showToast(app, app.getString(R.string.cloud_dvr_not_linked))
            return
        }
        checkPreference.summary = app.getString(R.string.cloud_dvr_checking)
        lifecycleScope.launch {
            val result = try {
                val folder = service.ensureFolder()
                CloudDvr.cacheFolderId(app, folder)
                val index = service.readIndex(folder)
                app.getString(R.string.cloud_dvr_ready, index.entries.size, index.devices().size)
            } catch (e: CancellationException) {
                throw e
            } catch (e: NeedsLinkException) {
                app.getString(R.string.cloud_dvr_relink)
            } catch (e: Exception) {
                app.getString(R.string.cloud_dvr_check_failed, e.message.orEmpty())
            }
            checkPreference.summary = result
        }
    }

    /** What has to be registered at Google and Microsoft for this build, and whether the build has the IDs */
    private fun showSetupInformation() {
        val app = requireContext().applicationContext
        val unknown = getString(R.string.cloud_dvr_unknown)
        val sha1 = try {
            MicrosoftAuth.certificateSha1(app)
        } catch (e: Exception) {
            unknown
        }
        val hash = try {
            MicrosoftAuth.signatureHash(app)
        } catch (e: Exception) {
            unknown
        }
        val redirect = try {
            MicrosoftAuth.redirectUri(app)
        } catch (e: Exception) {
            unknown
        }
        val googleSet = getString(if (GoogleAuth.isConfigured) R.string.yes else R.string.no)
        val microsoftSet = getString(if (MicrosoftAuth.isConfigured) R.string.yes else R.string.no)
        val text = getString(R.string.cloud_dvr_setup_text, app.packageName, sha1, hash, redirect, googleSet, microsoftSet)
        val dialog = android.app.AlertDialog.Builder(requireActivity())
                .setTitle(R.string.cloud_dvr_setup_title)
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.cloud_dvr_copy) { _, _ -> copyText(text, R.string.cloud_dvr_code_copied) }
                .show()
        // So that a part of it can be selected and copied
        dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }

    private fun copyText(text: String, confirmation: Int) {
        val context = requireContext()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("E-VLC", text))
        Toast.makeText(context, confirmation, Toast.LENGTH_SHORT).show()
    }

    private fun showToast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val KEY_STATUS = "recording_status"
        const val KEY_FOLDER_ROW = "recording_folder"
        const val KEY_ACCOUNT_ROW = "cloud_dvr_account"
        const val KEY_CHECK = "cloud_dvr_check"
        const val KEY_SETUP = "cloud_dvr_setup"
    }
}
