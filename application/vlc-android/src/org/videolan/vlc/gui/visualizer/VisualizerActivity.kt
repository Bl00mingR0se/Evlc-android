package org.videolan.vlc.gui.visualizer

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import org.videolan.resources.VLCOptions
import org.videolan.vlc.R
import org.videolan.vlc.gui.BaseActivity
import org.videolan.vlc.util.Permissions
import kotlin.math.max

/** The keys of the visualizer in the preferences of the app */
object VisualizerSettings {
    const val KEY_EFFECT = "visualizer_effect"
    const val KEY_BANDS_80 = "visualizer_bands_80"
    const val KEY_PEAKS = "visualizer_peaks"
    const val KEY_WINDOW = "visualizer_fft_window"
    const val KEY_AUTO_GAIN = "visualizer_auto_gain"
}

/**
 * Full screen visualization of the sound that is playing: the effects of the "visual" module of VLC (spectrum,
 * spectrometer, scope and vuMeter). A tap goes to the next effect, the button at the top right opens the settings.
 */
class VisualizerActivity : BaseActivity() {

    override var isEdgeToEdge = false

    override fun getSnackAnchorView(overAudioPlayer: Boolean): View? = findViewById(R.id.visualizer_root)

    private lateinit var visualizerView: VisualizerView
    private lateinit var effectTitle: TextView
    private lateinit var messageBox: View
    private lateinit var message: TextView
    private lateinit var action: Button

    private val capture = AudioCapture()
    private val effects: List<String> = VisualEffects.BUILT_IN
    private var effectIndex = 0
    private var autoGain = true
    private var onAction: () -> Unit = {}

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCapture() else showPermissionMessage(denied = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.visualizer_activity)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        visualizerView = findViewById(R.id.visualizer_view)
        effectTitle = findViewById(R.id.visualizer_title)
        messageBox = findViewById(R.id.visualizer_message_box)
        message = findViewById(R.id.visualizer_message)
        action = findViewById(R.id.visualizer_action)

        // the bar at the top stays out of the notch
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.visualizer_bar)) { bar, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            bar.updatePadding(left = cutout.left, top = cutout.top, right = cutout.right)
            insets
        }
        findViewById<View>(R.id.visualizer_close).setOnClickListener { finish() }
        findViewById<View>(R.id.visualizer_options).setOnClickListener { showOptions() }
        visualizerView.setOnClickListener { nextEffect() }
        action.setOnClickListener { onAction() }

        loadSettings()
    }

    override fun onStart() {
        super.onStart()
        startCapture()
    }

    override fun onStop() {
        visualizerView.capture = null
        capture.stop()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            // full screen: the bars of the system come back with a swipe from the edge
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun loadSettings() {
        val options = visualizerView.options
        val saved = settings.getString(VisualizerSettings.KEY_EFFECT, VisualEffects.SPECTRUM) ?: VisualEffects.SPECTRUM
        effectIndex = max(effects.indexOf(saved), 0)
        options.bands80 = settings.getBoolean(VisualizerSettings.KEY_BANDS_80, true)
        options.peaks = settings.getBoolean(VisualizerSettings.KEY_PEAKS, true)
        options.window = FftWindow.fromId(settings.getString(VisualizerSettings.KEY_WINDOW, FftWindow.NONE.id))
        autoGain = settings.getBoolean(VisualizerSettings.KEY_AUTO_GAIN, true)
        applyEffect()
    }

    private fun applyEffect() {
        val id = effects[effectIndex]
        visualizerView.effect = VisualEffects.create(id)
        effectTitle.text = effectName(id)
    }

    private fun nextEffect() {
        effectIndex = (effectIndex + 1) % effects.size
        settings.edit().putString(VisualizerSettings.KEY_EFFECT, effects[effectIndex]).apply()
        applyEffect()
    }

    private fun effectName(id: String): String = getString(when (id) {
        VisualEffects.SPECTROMETER -> R.string.visualizer_effect_spectrometer
        VisualEffects.SCOPE -> R.string.visualizer_effect_scope
        VisualEffects.VU_METER -> R.string.visualizer_effect_vumeter
        else -> R.string.visualizer_effect_spectrum
    })

    private fun windowName(type: FftWindow): String = getString(when (type) {
        FftWindow.NONE -> R.string.visualizer_window_none
        FftWindow.HANN -> R.string.visualizer_window_hann
        FftWindow.FLAT_TOP -> R.string.visualizer_window_flattop
        FftWindow.BLACKMAN_HARRIS -> R.string.visualizer_window_blackmanharris
        FftWindow.KAISER -> R.string.visualizer_window_kaiser
    })

    private fun onOff(value: Boolean): String = getString(if (value) R.string.visualizer_on else R.string.visualizer_off)

    /** The list of settings, a tap on one changes it (or goes to the next value) and the list is shown again */
    private fun showOptions() {
        val options = visualizerView.options
        val labels = arrayOf(
                getString(R.string.visualizer_option_effect, effectName(effects[effectIndex])),
                getString(R.string.visualizer_option_bands, onOff(options.bands80)),
                getString(R.string.visualizer_option_peaks, onOff(options.peaks)),
                getString(R.string.visualizer_option_window, windowName(options.window)),
                getString(R.string.visualizer_option_gain, onOff(autoGain)))
        AlertDialog.Builder(this)
                .setTitle(R.string.visualizer_settings_title)
                .setItems(labels) { _, which ->
                    changeOption(which)
                    showOptions()
                }
                .setNegativeButton(R.string.close, null)
                .show()
    }

    private fun changeOption(which: Int) {
        val options = visualizerView.options
        val edit = settings.edit()
        when (which) {
            0 -> nextEffect()
            1 -> {
                options.bands80 = !options.bands80
                edit.putBoolean(VisualizerSettings.KEY_BANDS_80, options.bands80)
            }
            2 -> {
                options.peaks = !options.peaks
                edit.putBoolean(VisualizerSettings.KEY_PEAKS, options.peaks)
            }
            3 -> {
                options.window = options.window.next()
                edit.putString(VisualizerSettings.KEY_WINDOW, options.window.id)
            }
            4 -> {
                autoGain = !autoGain
                edit.putBoolean(VisualizerSettings.KEY_AUTO_GAIN, autoGain)
                startCapture()
            }
        }
        edit.apply()
    }

    /** Starts to read the sound, or says what is missing */
    private fun startCapture() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showPermissionMessage(denied = false)
            return
        }
        val sessionId = VLCOptions.audiotrackSessionId
        if (sessionId == 0) {
            visualizerView.capture = null
            showMessage(getString(R.string.visualizer_no_session), null) {}
            return
        }
        val problem = capture.start(sessionId, autoGain)
        if (problem != null) {
            visualizerView.capture = null
            showMessage(getString(R.string.visualizer_unavailable, problem), null) {}
            return
        }
        visualizerView.capture = capture
        messageBox.visibility = View.GONE
    }

    /**
     * Android gives the sound of the app to the app only with the permission to record audio: it is asked for here,
     * after saying why.
     *
     * @param denied true after the person said no
     */
    private fun showPermissionMessage(denied: Boolean) {
        visualizerView.capture = null
        capture.stop()
        // after a second no Android does not ask any more: the permission is given in the settings of the app
        val blocked = denied && !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECORD_AUDIO)
        if (blocked) {
            showMessage(getString(R.string.visualizer_permission_denied), getString(R.string.visualizer_open_settings)) {
                Permissions.showAppSettingsPage(this)
            }
        } else {
            showMessage(getString(if (denied) R.string.visualizer_permission_denied else R.string.visualizer_permission_message),
                    getString(R.string.visualizer_allow)) {
                microphone.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun showMessage(text: String, actionText: String?, click: () -> Unit) {
        message.text = text
        onAction = click
        if (actionText == null) {
            action.visibility = View.GONE
        } else {
            action.text = actionText
            action.visibility = View.VISIBLE
        }
        messageBox.visibility = View.VISIBLE
    }
}
