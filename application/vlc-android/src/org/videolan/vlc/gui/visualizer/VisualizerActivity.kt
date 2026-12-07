package org.videolan.vlc.gui.visualizer

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.resources.VLCOptions
import org.videolan.vlc.R
import org.videolan.vlc.gui.BaseActivity
import org.videolan.vlc.gui.visualizer.projectm.PresetImporter
import org.videolan.vlc.gui.visualizer.projectm.PresetStore
import org.videolan.vlc.gui.visualizer.projectm.ProjectMNative
import org.videolan.vlc.gui.visualizer.projectm.ProjectMView
import org.videolan.vlc.util.Permissions
import java.io.File
import kotlin.math.max
import kotlin.random.Random

/** The keys of the visualizer in the preferences of the app */
object VisualizerSettings {
    const val KEY_EFFECT = "visualizer_effect"
    const val KEY_BANDS_80 = "visualizer_bands_80"
    const val KEY_PEAKS = "visualizer_peaks"
    const val KEY_WINDOW = "visualizer_fft_window"
    const val KEY_AUTO_GAIN = "visualizer_auto_gain"

    /** The Milkdrop preset that was shown last (its file name) */
    const val KEY_PRESET = "visualizer_preset"

    /** true: the next preset is a random one, false: the next in the alphabet */
    const val KEY_PRESET_SHUFFLE = "visualizer_preset_shuffle"

    /** Seconds after which the preset changes by itself, 0 for never */
    const val KEY_PRESET_AUTO = "visualizer_preset_auto_seconds"

    /** 0 low, 1 medium, 2 high: the size of the picture that a preset is drawn in */
    const val KEY_PRESET_DETAIL = "visualizer_preset_detail"

    /** The presets that are not loaded any more (the engine refused them, or the app died while they were shown) */
    const val KEY_PRESET_BAD = "visualizer_preset_bad"

    /** The preset that the engine has now: still set when the screen opens means that the app died with it */
    const val KEY_PRESET_PENDING = "visualizer_preset_pending"
}

/**
 * Full screen visualization of the sound that is playing: the effects of the "visual" module of VLC (spectrum,
 * spectrometer, scope and vuMeter) and, once the user imported some, Milkdrop presets drawn by libprojectM. A tap goes to
 * the next effect (with a preset on the screen: to the next preset), the button at the top right opens the settings, where
 * presets are imported.
 */
class VisualizerActivity : BaseActivity(), ProjectMView.Listener {

    override var isEdgeToEdge = false

    override fun getSnackAnchorView(overAudioPlayer: Boolean): View? = findViewById(R.id.visualizer_root)

    private lateinit var root: FrameLayout
    private lateinit var visualizerView: VisualizerView
    private lateinit var effectTitle: TextView
    private lateinit var messageBox: View
    private lateinit var message: TextView
    private lateinit var action: Button

    private val capture = AudioCapture()

    /** true while [capture] reads the sound */
    private var capturing = false

    private var effects: List<String> = VisualEffects.BUILT_IN
    private var effectIndex = 0
    private var autoGain = true
    private var onAction: () -> Unit = {}

    // Milkdrop presets
    private lateinit var presets: PresetStore
    private var presetView: ProjectMView? = null
    private var presetNames: List<String> = emptyList()
    private var presetIndex = 0
    private var presetShuffle = false
    private var presetAutoSeconds = 0
    private var presetDetail = DETAIL_MEDIUM

    /** How many presets in a row were refused: when none of the first few can be loaded the screen gives up */
    private var presetFailures = 0
    private val handler = Handler(Looper.getMainLooper())
    private val changePreset = Runnable { nextPreset() }

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCapture() else showPermissionMessage(denied = true)
    }

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) importDocuments(uris)
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder ->
        if (folder != null) importFolder(folder)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.visualizer_activity)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        root = findViewById(R.id.visualizer_root)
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

        presets = PresetStore(this, settings)
        // A preset that was still "pending" when the screen opens was loaded or shown when the app died: it is not
        // loaded again
        presets.takePending()?.let { crashed ->
            presets.skip(crashed)
            Toast.makeText(this, getString(R.string.visualizer_preset_crashed, presetTitle(crashed)), Toast.LENGTH_LONG).show()
        }

        loadSettings()
    }

    override fun onStart() {
        super.onStart()
        startCapture()
    }

    override fun onResume() {
        super.onResume()
        val view = presetView ?: return
        view.onResume()
        // the engine is made again and gets the preset again: the marker is set again too
        presetNames.getOrNull(presetIndex)?.let { presets.setPending(it) }
        scheduleChange()
    }

    override fun onPause() {
        handler.removeCallbacks(changePreset)
        presetView?.onPause()
        // the screen is left in the normal way: nothing is pending any more
        presets.setPending(null)
        super.onPause()
    }

    override fun onStop() {
        attachCapture(null)
        capture.stop()
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        presetView?.listener = null
        super.onDestroy()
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
        options.bands80 = settings.getBoolean(VisualizerSettings.KEY_BANDS_80, true)
        options.peaks = settings.getBoolean(VisualizerSettings.KEY_PEAKS, true)
        options.window = FftWindow.fromId(settings.getString(VisualizerSettings.KEY_WINDOW, FftWindow.NONE.id))
        autoGain = settings.getBoolean(VisualizerSettings.KEY_AUTO_GAIN, true)
        presetShuffle = settings.getBoolean(VisualizerSettings.KEY_PRESET_SHUFFLE, false)
        presetAutoSeconds = settings.getInt(VisualizerSettings.KEY_PRESET_AUTO, 0)
        presetDetail = settings.getInt(VisualizerSettings.KEY_PRESET_DETAIL, DETAIL_MEDIUM).coerceIn(DETAIL_LOW, DETAIL_HIGH)
        refreshEffects()
        val saved = settings.getString(VisualizerSettings.KEY_EFFECT, VisualEffects.SPECTRUM) ?: VisualEffects.SPECTRUM
        effectIndex = max(effects.indexOf(saved), 0)
        applyEffect()
    }

    /** The effects to go through: the built-in ones, and the Milkdrop presets when the engine is there and there are some */
    private fun refreshEffects() {
        val current = presetNames.getOrNull(presetIndex)
        presetNames = if (ProjectMNative.available) presets.usable() else emptyList()
        // the list changed (presets were added, or came back): the index still points at the preset that is on the screen
        if (current != null) {
            val position = presetNames.indexOf(current)
            if (position >= 0) presetIndex = position
        }
        effects = if (presetNames.isEmpty()) VisualEffects.BUILT_IN else VisualEffects.BUILT_IN + VisualEffects.MILKDROP
    }

    private fun applyEffect() {
        if (effectIndex !in effects.indices) effectIndex = 0
        if (effects[effectIndex] == VisualEffects.MILKDROP) {
            if (startMilkdrop()) return
            // it could not start: the first of the other effects
            effectIndex = 0
        }
        showBuiltIn(effects[effectIndex])
    }

    private fun showBuiltIn(id: String) {
        stopMilkdrop()
        visualizerView.visibility = View.VISIBLE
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
        VisualEffects.MILKDROP -> R.string.visualizer_effect_milkdrop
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

    // ------------------------------------------------------------------------------------------------------------
    // Milkdrop presets
    // ------------------------------------------------------------------------------------------------------------

    /** The name of a preset as it is shown: the file name without ".milk" */
    private fun presetTitle(fileName: String): String = fileName.substringBeforeLast('.')

    /** Puts the Milkdrop view on the screen and shows a preset. Returns false when that is not possible (the reason is said). */
    private fun startMilkdrop(): Boolean {
        if (presetView != null) return true
        if (presetNames.isEmpty()) return false
        if (!ProjectMView.supported(this)) {
            Toast.makeText(this, R.string.visualizer_no_gles3, Toast.LENGTH_LONG).show()
            return false
        }
        val view = ProjectMView(this)
        view.listener = this
        view.textureFolder = presets.textureFolder.absolutePath
        view.detail = detailScale(presetDetail)
        view.capture = if (capturing) capture else null
        view.contentDescription = getString(R.string.visualizer)
        view.isClickable = true
        view.setOnClickListener { nextPreset() }
        // below the bar and the messages (they come later in the layout), above nothing
        root.addView(view, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        presetView = view
        visualizerView.visibility = View.GONE
        presetIndex = max(presetNames.indexOf(settings.getString(VisualizerSettings.KEY_PRESET, null)), 0)
        presetFailures = 0
        loadCurrentPreset(smooth = false)
        return true
    }

    /** Takes the Milkdrop view off the screen; the engine is destroyed with its OpenGL objects first */
    private fun stopMilkdrop() {
        handler.removeCallbacks(changePreset)
        val view = presetView ?: return
        presetView = null
        view.listener = null
        view.onPause()
        root.removeView(view)
        presets.setPending(null)
    }

    private fun loadCurrentPreset(smooth: Boolean) {
        val view = presetView ?: return
        val name = presetNames.getOrNull(presetIndex) ?: return
        // written to the disk first: when the engine takes the app down with this preset, it is skipped next time
        presets.setPending(name)
        settings.edit().putString(VisualizerSettings.KEY_PRESET, name).apply()
        effectTitle.text = getString(R.string.visualizer_milkdrop_title, presetTitle(name))
        view.showPreset(presets.file(name).absolutePath, smooth)
        scheduleChange()
    }

    private fun nextPreset() {
        if (presetView == null || presetNames.isEmpty()) return
        presetIndex = if (presetShuffle && presetNames.size > 1) {
            var pick = Random.nextInt(presetNames.size)
            while (pick == presetIndex) pick = Random.nextInt(presetNames.size)
            pick
        } else {
            (presetIndex + 1) % presetNames.size
        }
        loadCurrentPreset(smooth = true)
    }

    private fun scheduleChange() {
        handler.removeCallbacks(changePreset)
        if (presetAutoSeconds > 0 && presetView != null) handler.postDelayed(changePreset, presetAutoSeconds * 1000L)
    }

    private fun detailScale(detail: Int): Float = when (detail) {
        DETAIL_LOW -> 0.5f
        DETAIL_MEDIUM -> 0.75f
        else -> 1f
    }

    override fun onEngineStarted(version: String) {
        Log.i(TAG, "The Milkdrop engine runs (libprojectM $version)")
    }

    override fun onEngineFailed(reason: String) {
        Log.w(TAG, "The Milkdrop engine could not start: $reason")
        Toast.makeText(this, getString(R.string.visualizer_engine_failed, reason), Toast.LENGTH_LONG).show()
        // the other effects work
        effectIndex = 0
        showBuiltIn(effects[0])
    }

    override fun onPresetResult(path: String, error: String?) {
        val name = File(path).name
        // the answer for a preset that is not the one on the screen any more says nothing about it
        if (presetView == null || presetNames.getOrNull(presetIndex) != name) return
        if (error == null) {
            presetFailures = 0
            return
        }
        Log.w(TAG, "The preset $name was refused: $error")
        presets.setPending(null)
        presets.skip(name)
        Toast.makeText(this, getString(R.string.visualizer_preset_skipped, presetTitle(name), error), Toast.LENGTH_SHORT).show()
        presetFailures++
        refreshEffects()
        if (presetNames.isEmpty() || presetFailures >= MAX_FAILURES_IN_A_ROW) {
            Toast.makeText(this, R.string.visualizer_presets_failed, Toast.LENGTH_LONG).show()
            effectIndex = 0
            showBuiltIn(effects[0])
            return
        }
        // the list is one shorter: the same place in it is the next preset
        presetIndex %= presetNames.size
        loadCurrentPreset(smooth = false)
    }

    // ------------------------------------------------------------------------------------------------------------
    // Import of presets
    // ------------------------------------------------------------------------------------------------------------

    private fun importDocuments(uris: List<Uri>) {
        runImport { progress -> PresetImporter.importDocuments(applicationContext, presets, uris, progress) }
    }

    private fun importFolder(folder: Uri) {
        runImport { progress -> PresetImporter.importTree(applicationContext, presets, folder, progress) }
    }

    /** Runs an import behind a dialog that says how far it is, then tells what came of it */
    private fun runImport(work: suspend ((Int, Int) -> Unit) -> PresetImporter.Report) {
        val dialog = AlertDialog.Builder(this)
                .setTitle(R.string.visualizer_import_title)
                .setMessage(R.string.visualizer_import_working)
                .setCancelable(false)
                .create()
        dialog.show()
        lifecycleScope.launch {
            var report: PresetImporter.Report? = null
            var failure: String? = null
            try {
                report = withContext(Dispatchers.IO) {
                    work { done, total ->
                        runOnUiThread { dialog.setMessage(getString(R.string.visualizer_import_progress, done, total)) }
                    }
                }
            } catch (e: CancellationException) {
                dialog.dismiss()
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "The import of presets failed", e)
                failure = e.message ?: e.javaClass.simpleName
            }
            dialog.dismiss()
            finishImport(report, failure)
        }
    }

    private fun finishImport(report: PresetImporter.Report?, failure: String?) {
        if (isFinishing || isDestroyed) return
        if (report == null) {
            AlertDialog.Builder(this)
                    .setMessage(getString(R.string.visualizer_import_failed, failure ?: ""))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            return
        }
        refreshEffects()
        val text = StringBuilder()
        if (report.added == 0 && report.alreadyThere == 0 && report.pictures == 0) {
            text.append(getString(R.string.visualizer_import_nothing))
        } else {
            text.append(getString(R.string.visualizer_import_done, report.added, report.alreadyThere, report.skipped, report.pictures))
        }
        if (report.full) text.append("\n\n").append(getString(R.string.visualizer_import_full, PresetImporter.MAX_PRESETS))
        if (report.problems.isNotEmpty()) {
            text.append("\n")
            for (problem in report.problems) text.append("\n").append(problem)
        }
        val builder = AlertDialog.Builder(this).setMessage(text.toString())
        if (presetNames.isNotEmpty() && effects.getOrNull(effectIndex) != VisualEffects.MILKDROP) {
            builder.setPositiveButton(R.string.visualizer_import_show) { _, _ -> showMilkdrop() }
                    .setNegativeButton(R.string.close, null)
        } else {
            builder.setPositiveButton(android.R.string.ok, null)
        }
        builder.show()
    }

    /** Goes to the Milkdrop presets */
    private fun showMilkdrop() {
        val index = effects.indexOf(VisualEffects.MILKDROP)
        if (index < 0) return
        effectIndex = index
        settings.edit().putString(VisualizerSettings.KEY_EFFECT, VisualEffects.MILKDROP).apply()
        applyEffect()
    }

    private fun launchPicker(opener: () -> Unit) {
        try {
            opener()
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.record_folder_no_picker, Toast.LENGTH_LONG).show()
        }
    }

    private fun deleteAllPresets() {
        val count = presets.deleteAll()
        Log.i(TAG, "$count presets deleted")
        refreshEffects()
        effectIndex = 0
        settings.edit().putString(VisualizerSettings.KEY_EFFECT, effects[0]).apply()
        applyEffect()
    }

    // ------------------------------------------------------------------------------------------------------------
    // The list of settings
    // ------------------------------------------------------------------------------------------------------------

    /** One line of the list of settings. [reopen]: the list is shown again after it, as the change is all that it does. */
    private class Option(val label: String, val reopen: Boolean, val onClick: () -> Unit)

    /** The list of settings, a tap on one changes it (or goes to the next value) and the list is shown again */
    private fun showOptions() {
        val options = visualizerView.options
        val list = ArrayList<Option>()
        list.add(Option(getString(R.string.visualizer_option_effect, effectName(effects[effectIndex])), true) { nextEffect() })
        list.add(Option(getString(R.string.visualizer_option_bands, onOff(options.bands80)), true) {
            options.bands80 = !options.bands80
            settings.edit().putBoolean(VisualizerSettings.KEY_BANDS_80, options.bands80).apply()
        })
        list.add(Option(getString(R.string.visualizer_option_peaks, onOff(options.peaks)), true) {
            options.peaks = !options.peaks
            settings.edit().putBoolean(VisualizerSettings.KEY_PEAKS, options.peaks).apply()
        })
        list.add(Option(getString(R.string.visualizer_option_window, windowName(options.window)), true) {
            options.window = options.window.next()
            settings.edit().putString(VisualizerSettings.KEY_WINDOW, options.window.id).apply()
        })
        list.add(Option(getString(R.string.visualizer_option_gain, onOff(autoGain)), true) {
            autoGain = !autoGain
            settings.edit().putBoolean(VisualizerSettings.KEY_AUTO_GAIN, autoGain).apply()
            startCapture()
        })
        addPresetOptions(list)
        val labels = Array(list.size) { list[it].label }
        AlertDialog.Builder(this)
                .setTitle(R.string.visualizer_settings_title)
                .setItems(labels) { _, which ->
                    val option = list[which]
                    option.onClick()
                    if (option.reopen) showOptions()
                }
                .setNegativeButton(R.string.close, null)
                .show()
    }

    /** The settings of the Milkdrop presets: the import, how they change, how detailed they are */
    private fun addPresetOptions(list: ArrayList<Option>) {
        if (!ProjectMNative.available) {
            list.add(Option(getString(R.string.visualizer_option_no_engine), false) {
                AlertDialog.Builder(this)
                        .setMessage(R.string.visualizer_no_engine_message)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
            })
            return
        }
        list.add(Option(getString(R.string.visualizer_option_import_files), false) {
            launchPicker { pickFiles.launch(arrayOf("*/*")) }
        })
        list.add(Option(getString(R.string.visualizer_option_import_folder), false) {
            launchPicker { pickFolder.launch(null) }
        })
        val imported = presets.all().size
        if (imported == 0) return
        val seconds = if (presetAutoSeconds == 0) getString(R.string.visualizer_off) else getString(R.string.visualizer_auto_seconds, presetAutoSeconds)
        list.add(Option(getString(R.string.visualizer_option_auto, seconds), true) {
            presetAutoSeconds = AUTO_SECONDS[(AUTO_SECONDS.indexOf(presetAutoSeconds) + 1) % AUTO_SECONDS.size]
            settings.edit().putInt(VisualizerSettings.KEY_PRESET_AUTO, presetAutoSeconds).apply()
            scheduleChange()
        })
        val order = getString(if (presetShuffle) R.string.visualizer_order_shuffle else R.string.visualizer_order_alphabetical)
        list.add(Option(getString(R.string.visualizer_option_order, order), true) {
            presetShuffle = !presetShuffle
            settings.edit().putBoolean(VisualizerSettings.KEY_PRESET_SHUFFLE, presetShuffle).apply()
        })
        val detail = getString(when (presetDetail) {
            DETAIL_LOW -> R.string.visualizer_detail_low
            DETAIL_MEDIUM -> R.string.visualizer_detail_medium
            else -> R.string.visualizer_detail_high
        })
        list.add(Option(getString(R.string.visualizer_option_detail, detail), true) {
            presetDetail = if (presetDetail >= DETAIL_HIGH) DETAIL_LOW else presetDetail + 1
            settings.edit().putInt(VisualizerSettings.KEY_PRESET_DETAIL, presetDetail).apply()
            presetView?.detail = detailScale(presetDetail)
        })
        val skipped = presets.skippedNames().size
        if (skipped > 0) {
            list.add(Option(getString(R.string.visualizer_option_use_skipped, skipped), true) {
                presets.forgetSkipped()
                refreshEffects()
            })
        }
        list.add(Option(getString(R.string.visualizer_option_delete_presets, imported), false) {
            AlertDialog.Builder(this)
                    .setMessage(getString(R.string.visualizer_delete_presets_confirm, imported))
                    .setPositiveButton(R.string.delete) { _, _ -> deleteAllPresets() }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
        })
    }

    // ------------------------------------------------------------------------------------------------------------
    // The sound
    // ------------------------------------------------------------------------------------------------------------

    /** Gives the sound to the view that is on the screen (null: silence) */
    private fun attachCapture(source: AudioCapture?) {
        capturing = source != null
        visualizerView.capture = source
        presetView?.capture = source
    }

    /** Starts to read the sound, or says what is missing */
    private fun startCapture() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showPermissionMessage(denied = false)
            return
        }
        val sessionId = VLCOptions.audiotrackSessionId
        if (sessionId == 0) {
            attachCapture(null)
            showMessage(getString(R.string.visualizer_no_session), null) {}
            return
        }
        val problem = capture.start(sessionId, autoGain)
        if (problem != null) {
            attachCapture(null)
            showMessage(getString(R.string.visualizer_unavailable, problem), null) {}
            return
        }
        attachCapture(capture)
        messageBox.visibility = View.GONE
    }

    /**
     * Android gives the sound of the app to the app only with the permission to record audio: it is asked for here,
     * after saying why.
     *
     * @param denied true after the person said no
     */
    private fun showPermissionMessage(denied: Boolean) {
        attachCapture(null)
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

    private companion object {
        const val TAG = "VLC/Visualizer"

        const val DETAIL_LOW = 0
        const val DETAIL_MEDIUM = 1
        const val DETAIL_HIGH = 2

        /** The choices for "change the preset by itself", in seconds (0: never) */
        val AUTO_SECONDS = intArrayOf(0, 20, 40, 90)

        /** After so many presets in a row that the engine refused, the screen goes back to the built-in effects */
        const val MAX_FAILURES_IN_A_ROW = 5
    }
}
