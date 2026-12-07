package org.videolan.vlc.gui.onboarding

import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.fragment.app.activityViewModels
import com.google.android.material.switchmaterial.SwitchMaterial
import org.videolan.resources.KEY_ANIMATED
import org.videolan.tools.*
import org.videolan.vlc.R
import org.videolan.vlc.cloud.CloudDvr
import org.videolan.vlc.cloud.CloudSignIn
import org.videolan.vlc.cloud.GoogleAuth
import org.videolan.vlc.cloud.MicrosoftAuth
import org.videolan.vlc.gui.SecondaryActivity
import org.videolan.vlc.gui.helpers.hf.RecordingFolderPicker.Companion.pickRecordingFolder
import org.videolan.vlc.recording.RecordingDestination
import org.videolan.vlc.recording.RecordingLocation
import org.videolan.vlc.recording.RecordingSetup

/**
 * The media library step of the first-run screens. Besides the scan of the device, it offers where recordings go
 * (a folder, Google Drive or OneDrive, see [RecordingSetup]) so that it can be done right here. Recordings go to one place
 * at a time ([RecordingLocation]): while a drive is signed in, the folder button and the other drive tell the user to sign
 * out first. It can also be done later in the settings, which the screen says.
 */
class OnboardingScanningFragment : OnboardingFragment(), SharedPreferences.OnSharedPreferenceChangeListener {
    private val viewModel: OnboardingViewModel by activityViewModels()
    private lateinit var titleView: TextView
    private var recordingStatus: TextView? = null
    private val preferences by lazy(LazyThreadSafetyMode.NONE) { Settings.getInstance(requireActivity()) }
    private val signIn by lazy(LazyThreadSafetyMode.NONE) { CloudSignIn(requireActivity()) }
    override fun getDefaultViewForTalkback() = titleView

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.onboarding_scanning, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val customizeButton = view.findViewById<Button>(R.id.customizeButton)
        val scanningEnableSwitch = view.findViewById<SwitchMaterial>(R.id.scanningEnableSwitch)
        titleView = view.findViewById(R.id.scanning_title)

        viewModel.scanStorages = scanningEnableSwitch.isChecked
        customizeButton.isEnabled = scanningEnableSwitch.isChecked
        preferences.putSingle(KEY_MEDIALIBRARY_SCAN, if (scanningEnableSwitch.isChecked) ML_SCAN_ON else ML_SCAN_OFF)

        scanningEnableSwitch.setOnCheckedChangeListener { _, isChecked ->
            preferences.putSingle(KEY_MEDIALIBRARY_SCAN, if (isChecked) ML_SCAN_ON else ML_SCAN_OFF)
            viewModel.scanStorages = isChecked
            customizeButton.isEnabled = isChecked
        }
        customizeButton.setOnClickListener {
            val activity = requireActivity()

            val intent = Intent(activity.applicationContext, SecondaryActivity::class.java)
            intent.putExtra("fragment", SecondaryActivity.STORAGE_BROWSER_ONBOARDING)
            intent.putExtra(KEY_ANIMATED, true)
            requireActivity().startActivity(intent)
            activity.overridePendingTransition(R.anim.slide_in_bottom, R.anim.no_animation)
        }
        setupRecording(view)
    }

    /** The recording part: the folder, Google Drive and OneDrive buttons, and the line that says what is set */
    private fun setupRecording(view: View) {
        if (Settings.showTvUi) {
            // Recording has no screens on TV
            view.findViewById<View>(R.id.dvr_block).visibility = View.GONE
            view.findViewById<View>(R.id.view4)?.visibility = View.GONE
            return
        }
        recordingStatus = view.findViewById(R.id.dvr_status)
        view.findViewById<View>(R.id.dvr_folder_button).setOnClickListener { requireActivity().pickRecordingFolder() }
        // A service that this build has no sign-in for (see the Setup information in the settings) can not be chosen
        view.findViewById<View>(R.id.dvr_google_button).apply {
            isEnabled = GoogleAuth.isConfigured
            setOnClickListener { signIn.link(CloudDvr.Provider.GOOGLE) }
        }
        view.findViewById<View>(R.id.dvr_onedrive_button).apply {
            isEnabled = MicrosoftAuth.isConfigured
            setOnClickListener { signIn.link(CloudDvr.Provider.MICROSOFT) }
        }
        refreshRecordingStatus()
    }

    private fun refreshRecordingStatus() {
        val status = recordingStatus ?: return
        val app = context?.applicationContext ?: return
        status.text = when (RecordingLocation.kind(app)) {
            RecordingLocation.Kind.FOLDER -> getString(R.string.record_folder_saved, RecordingLocation.describe(app))
            RecordingLocation.Kind.CLOUD -> getString(R.string.onboarding_dvr_cloud, RecordingLocation.describe(app))
            RecordingLocation.Kind.NONE -> getString(R.string.onboarding_dvr_off)
        }
    }

    override fun onStart() {
        super.onStart()
        preferences.registerOnSharedPreferenceChangeListener(this)
    }

    override fun onResume() {
        super.onResume()
        // Back from the folder picker or from the sign-in page of the browser
        refreshRecordingStatus()
    }

    override fun onStop() {
        super.onStop()
        preferences.unregisterOnSharedPreferenceChangeListener(this)
    }

    override fun onDestroyView() {
        recordingStatus = null
        super.onDestroyView()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (key == RecordingDestination.KEY_FOLDER || key == CloudDvr.KEY_PROVIDER) {
            recordingStatus?.post { refreshRecordingStatus() }
        }
    }

    companion object {
        fun newInstance() = OnboardingScanningFragment()
    }
}
