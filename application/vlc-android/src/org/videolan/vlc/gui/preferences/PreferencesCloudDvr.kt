package org.videolan.vlc.gui.preferences

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.videolan.vlc.R
import org.videolan.vlc.cloud.CloudDvr
import org.videolan.vlc.cloud.CloudSignIn
import org.videolan.vlc.cloud.CloudStorageSyncManager
import org.videolan.vlc.cloud.GoogleAuth
import org.videolan.vlc.cloud.MicrosoftAuth
import org.videolan.vlc.cloud.NeedsLinkException
import org.videolan.vlc.gui.helpers.hf.RecordingFolderPicker.Companion.pickRecordingFolder
import org.videolan.vlc.recording.RecordingDestination
import org.videolan.vlc.recording.RecordingLocation
import org.videolan.vlc.recording.RecordingSetup

/**
 * Settings, Recording and Cloud DVR: where the recordings are saved, which is ONE place at a time (see
 * [RecordingLocation]): the folder that is chosen here, or the Google Drive or OneDrive that is signed in here. To change
 * from a drive to a folder, or to the other drive, the user signs out of the drive first. Signing in while a folder is set
 * moves the recordings of the folder to the drive. It also checks the shared folder of the drive. Recording and the DVR
 * browser are only available once a place is set up ([RecordingSetup]). What the cloud part does is in [CloudDvr], the
 * sign-in itself in [CloudSignIn] (the first-run screen offers it too).
 */
class PreferencesCloudDvr : BasePreferenceFragment(), SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var statusPreference: Preference
    private lateinit var folderPreference: Preference
    private lateinit var accountPreference: Preference
    private lateinit var checkPreference: Preference

    private val signIn by lazy(LazyThreadSafetyMode.NONE) { CloudSignIn(requireActivity()) }

    override fun getTitleId() = R.string.cloud_dvr_title

    override fun getXml() = R.xml.preferences_cloud_dvr

    override fun onCreatePreferences(bundle: Bundle?, s: String?) {
        super.onCreatePreferences(bundle, s)
        statusPreference = findPreference(KEY_STATUS)!!
        folderPreference = findPreference(KEY_FOLDER_ROW)!!
        accountPreference = findPreference(KEY_ACCOUNT_ROW)!!
        checkPreference = findPreference(KEY_CHECK)!!
    }

    override fun onStart() {
        super.onStart()
        preferenceScreen.sharedPreferences!!.registerOnSharedPreferenceChangeListener(this)
        refresh()
        // A recording that is still on the phone, and that an earlier try did not move to the drive, is queued again
        RecordingLocation.startMove(requireContext())
    }

    override fun onStop() {
        super.onStop()
        preferenceScreen.sharedPreferences!!.unregisterOnSharedPreferenceChangeListener(this)
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (key == CloudDvr.KEY_PROVIDER || key == CloudDvr.KEY_ACCOUNT || key == RecordingDestination.KEY_FOLDER) refresh()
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

    /** Shows the one place that recordings go to, and the account, from the settings */
    private fun refresh() {
        val app = requireContext().applicationContext
        val provider = CloudDvr.provider(app)
        val account = CloudDvr.accountName(app)
        val kind = RecordingLocation.kind(app)
        accountPreference.summary = when {
            provider == null -> getString(R.string.cloud_dvr_not_linked)
            account == null -> getString(R.string.cloud_dvr_linked_to, provider.title)
            else -> getString(R.string.cloud_dvr_linked_to_account, provider.title, account)
        }
        folderPreference.summary = when {
            // The drive is the place: the folder is not used, or is being emptied into the drive
            kind == RecordingLocation.Kind.CLOUD && RecordingDestination.getFolder(app) != null ->
                getString(R.string.recording_folder_moving, RecordingDestination.describe(app), provider?.title.orEmpty())
            kind == RecordingLocation.Kind.CLOUD -> getString(R.string.recording_folder_cloud, provider?.title.orEmpty())
            RecordingSetup.hasFolder(app) -> getString(R.string.recording_folder_set, RecordingDestination.describe(app))
            RecordingDestination.getFolder(app) != null -> getString(R.string.recording_folder_lost, RecordingDestination.describe(app))
            else -> getString(R.string.recording_folder_none)
        }
        statusPreference.summary = when (kind) {
            RecordingLocation.Kind.CLOUD -> getString(R.string.recording_status_cloud, provider?.title.orEmpty())
            RecordingLocation.Kind.FOLDER -> getString(R.string.recording_status_folder, RecordingDestination.describe(app))
            RecordingLocation.Kind.NONE -> getString(R.string.recording_status_off)
        }
    }

    /**
     * Opens the folder picker. While a drive is signed in the folder is not used: the user is told to sign out of the drive
     * first. When a folder is already set, asks first whether to choose another one or to stop using it.
     */
    private fun chooseFolder() {
        val app = requireContext().applicationContext
        val drive = CloudDvr.provider(app)
        if (drive != null) {
            android.app.AlertDialog.Builder(requireActivity())
                    .setMessage(getString(R.string.recording_folder_signout_first, drive.title))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            return
        }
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
                .setItems(providers.map { it.title }.toTypedArray()) { _, which -> signIn.link(providers[which]) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
    }

    /**
     * The drive is signed in: signing out is how the recordings can go to a folder or to the other drive. "Sign in again"
     * renews a sign-in that has expired, without signing out.
     */
    private fun askToSignOut() {
        val provider = CloudDvr.provider(requireContext()) ?: return
        android.app.AlertDialog.Builder(requireActivity())
                .setTitle(getString(R.string.cloud_dvr_unlink_title, provider.title))
                .setMessage(getString(R.string.cloud_dvr_unlink_message, provider.title))
                .setPositiveButton(R.string.cloud_dvr_unlink) { _, _ -> CloudDvr.unlink(requireContext()) }
                .setNeutralButton(R.string.cloud_dvr_relink_button) { _, _ -> signIn.link(provider) }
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
                val ready = app.getString(R.string.cloud_dvr_ready, index.entries.size, index.devices().size)
                ready + " " + syncSummary(app)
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

    /**
     * Updates the sync file of this phone (its watch positions and bookmarks, see [CloudStorageSyncManager]) and tells what the
     * phones of the account have saved together. A problem with the sync file is told here and never fails the check of the folder.
     */
    private suspend fun syncSummary(app: Context): String {
        return try {
            val sync = CloudStorageSyncManager.sync(app)
            app.getString(R.string.evlc_sync_summary, sync.positions, sync.bookmarks, sync.phones)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NeedsLinkException) {
            throw e
        } catch (e: Exception) {
            app.getString(R.string.evlc_sync_failed, e.message.orEmpty())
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
