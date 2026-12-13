package org.videolan.vlc.gui.dialogs

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.tools.AppScope
import org.videolan.vlc.R
import org.videolan.vlc.gui.helpers.UiTools.showPinIfNeeded
import org.videolan.vlc.tags.AudioTagEditor
import org.videolan.vlc.tags.TagFailure
import org.videolan.vlc.tags.TagField
import org.videolan.vlc.tags.TagFileEditor
import org.videolan.vlc.tags.TagWriteResult
import java.io.File

/**
 * The Edit tags sheet (E-VLC): shows the title, artist, album, genre and year that are in a music file (MP3 or FLAC) and writes the
 * changed ones back into the file. The work is done by [AudioTagEditor] (what is written) and [TagFileEditor] (getting write access).
 */
class TrackInfoBottomSheetDialog : VLCBottomSheetDialogFragment() {

    private var path = ""
    private lateinit var noteView: TextView
    private lateinit var problemView: TextView
    private lateinit var progressView: ProgressBar
    private lateinit var saveButton: Button
    private lateinit var cancelButton: Button
    private val inputs = LinkedHashMap<TagField, TextInputEditText>()
    private val layouts = LinkedHashMap<TagField, TextInputLayout>()

    /** The tags as they were read from the file ("" for a field without a value); null until the file was read */
    private var baseline: Map<TagField, String>? = null

    /** The file cannot be edited: the fields stay locked */
    private var blocked = false

    /** The text of the last problem, 0 for none */
    private var problemRes = 0
    private var busy = false
    private var saving = false

    /** What waits for the answer of the system dialog that asks for permission to change the file */
    private var pendingChanges: Map<TagField, String>? = null
    private var pendingUri: Uri? = null

    private val consent = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        onConsentResult(result.resultCode == Activity.RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        path = arguments?.getString(ARG_PATH) ?: ""
        if (savedInstanceState != null) restore(savedInstanceState)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val view = inflate(inflater, container, R.layout.dialog_track_tags) ?: return null
        view.findViewById<TextView>(R.id.evlc_tags_file_name).text = File(path).name
        noteView = view.findViewById(R.id.evlc_tags_note)
        problemView = view.findViewById(R.id.evlc_tags_problem)
        progressView = view.findViewById(R.id.evlc_tags_progress)
        saveButton = view.findViewById(R.id.evlc_tags_save)
        cancelButton = view.findViewById(R.id.evlc_tags_cancel)
        bind(view, TagField.TITLE, R.id.evlc_tags_title_layout, R.id.evlc_tags_title_input)
        bind(view, TagField.ARTIST, R.id.evlc_tags_artist_layout, R.id.evlc_tags_artist_input)
        bind(view, TagField.ALBUM, R.id.evlc_tags_album_layout, R.id.evlc_tags_album_input)
        bind(view, TagField.GENRE, R.id.evlc_tags_genre_layout, R.id.evlc_tags_genre_input)
        bind(view, TagField.YEAR, R.id.evlc_tags_year_layout, R.id.evlc_tags_year_input)
        inputs.getValue(TagField.YEAR).setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                if (saveButton.isEnabled) save()
                true
            } else false
        }
        saveButton.setOnClickListener { save() }
        cancelButton.setOnClickListener { dismiss() }
        val known = baseline
        if (known != null) {
            // the sheet was made again (a rotation, say): what the user typed is put back over these values by the system
            fill(known)
            render()
        } else {
            load()
        }
        return view
    }

    private fun bind(view: View, field: TagField, layoutId: Int, inputId: Int) {
        val layout = view.findViewById<TextInputLayout>(layoutId)
        val input = view.findViewById<TextInputEditText>(inputId)
        layouts[field] = layout
        inputs[field] = input
        input.doAfterTextChanged { layout.error = null }
    }

    private fun fill(values: Map<TagField, String>) {
        for ((field, input) in inputs) input.setText(values[field] ?: "")
    }

    /** Reads the tags that are in the file now */
    private fun load() {
        busy = true
        saving = false
        render()
        val file = File(path)
        viewLifecycleOwner.lifecycleScope.launch {
            val inspection = withContext(Dispatchers.IO) { TagFileEditor.inspect(file) }
            busy = false
            val problem = inspection.problem
            if (problem != null) {
                blocked = true
                problemRes = messageFor(problem)
            } else {
                val values = LinkedHashMap<TagField, String>()
                for (field in TagField.values()) values[field] = inspection.fields[field] ?: ""
                baseline = values
                fill(values)
            }
            render()
        }
    }

    /** Shows the state in the views: what is locked, what is shown, what is hidden */
    private fun render() {
        if (!::progressView.isInitialized) return
        val editable = baseline != null && !blocked && !busy
        progressView.visibility = if (busy) View.VISIBLE else View.GONE
        for (input in inputs.values) input.isEnabled = editable
        saveButton.isEnabled = editable
        cancelButton.isEnabled = !busy
        isCancelable = !busy
        noteView.setText(if (saving) R.string.evlc_tags_saving else R.string.evlc_tags_intro)
        noteView.visibility = if (blocked) View.GONE else View.VISIBLE
        if (problemRes != 0) {
            problemView.setText(problemRes)
            problemView.visibility = View.VISIBLE
        } else {
            problemView.visibility = View.GONE
        }
    }

    /** Collects what the user changed and starts writing it */
    private fun save() {
        val base = baseline ?: return
        if (busy || blocked) return
        val changes = LinkedHashMap<TagField, String>()
        for (field in TagField.values()) {
            val text = AudioTagEditor.clean(inputs.getValue(field).text?.toString() ?: "")
            if (text != AudioTagEditor.clean(base[field] ?: "")) changes[field] = text
        }
        val year = changes[TagField.YEAR]
        if (year != null && !AudioTagEditor.isValidYear(year)) {
            layouts.getValue(TagField.YEAR).error = getString(R.string.evlc_tags_bad_year)
            return
        }
        if (changes.isEmpty()) {
            Toast.makeText(requireContext(), R.string.evlc_tags_nothing, Toast.LENGTH_SHORT).show()
            dismiss()
            return
        }
        startWrite(changes, null)
    }

    /**
     * Writes in the application scope: the work goes on (and ends with a message) even when this sheet is closed on the way.
     * [grantedUri] is set once the user agreed in the system dialog.
     */
    private fun startWrite(changes: Map<TagField, String>, grantedUri: Uri?) {
        val appContext = requireContext().applicationContext
        val file = File(path)
        pendingChanges = changes
        problemRes = 0
        busy = true
        saving = true
        render()
        AppScope.launch(Dispatchers.IO) {
            val result = TagFileEditor.write(appContext, file, changes, grantedUri)
            if (result is TagWriteResult.Done) TagFileEditor.refreshLibraries(appContext, file)
            withContext(Dispatchers.Main) { onWriteResult(appContext, result) }
        }
    }

    private fun onWriteResult(appContext: Context, result: TagWriteResult) {
        when (result) {
            is TagWriteResult.Done -> {
                pendingChanges = null
                pendingUri = null
                Toast.makeText(appContext, R.string.evlc_tags_saved, Toast.LENGTH_SHORT).show()
                if (isAdded) dismissAllowingStateLoss()
            }
            is TagWriteResult.NeedsConsent -> askForConsent(appContext, result)
            is TagWriteResult.Failed -> fail(appContext, result.failure)
        }
    }

    private fun askForConsent(appContext: Context, request: TagWriteResult.NeedsConsent) {
        if (!isAdded) {
            // the sheet is gone: nobody is there to answer the system dialog
            fail(appContext, TagFailure.NO_ACCESS)
            return
        }
        pendingUri = request.uri
        try {
            consent.launch(IntentSenderRequest.Builder(request.sender).build())
        } catch (e: Exception) {
            fail(appContext, TagFailure.NO_ACCESS)
        }
    }

    private fun onConsentResult(granted: Boolean) {
        val changes = pendingChanges
        val uri = pendingUri
        if (!granted || changes == null || uri == null) {
            fail(requireContext().applicationContext, TagFailure.NO_ACCESS)
            return
        }
        startWrite(changes, uri)
    }

    private fun fail(appContext: Context, failure: TagFailure) {
        pendingChanges = null
        pendingUri = null
        busy = false
        saving = false
        if (isAdded && view != null) {
            problemRes = messageFor(failure)
            render()
        } else {
            Toast.makeText(appContext, messageFor(failure), Toast.LENGTH_LONG).show()
        }
    }

    private fun messageFor(failure: TagFailure): Int = when (failure) {
        TagFailure.UNSUPPORTED_TYPE -> R.string.evlc_tags_unsupported_type
        TagFailure.UNSUPPORTED_TAG -> R.string.evlc_tags_unsupported_tag
        TagFailure.BAD_TAG -> R.string.evlc_tags_bad_tag
        TagFailure.BAD_YEAR -> R.string.evlc_tags_bad_year
        TagFailure.TOO_BIG -> R.string.evlc_tags_too_big
        TagFailure.READ_FAILED -> R.string.evlc_tags_read_failed
        TagFailure.NO_SPACE -> R.string.evlc_tags_no_space
        TagFailure.WRITE_FAILED -> R.string.evlc_tags_write_failed
        TagFailure.VERIFY_FAILED -> R.string.evlc_tags_verify_failed
        TagFailure.NO_ACCESS -> R.string.evlc_tags_no_access
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        baseline?.let { outState.putBundle(STATE_BASELINE, toBundle(it)) }
        pendingChanges?.let { outState.putBundle(STATE_CHANGES, toBundle(it)) }
        pendingUri?.let { outState.putString(STATE_URI, it.toString()) }
    }

    private fun restore(state: Bundle) {
        state.getBundle(STATE_BASELINE)?.let { baseline = fromBundle(it) }
        state.getBundle(STATE_CHANGES)?.let { pendingChanges = fromBundle(it) }
        state.getString(STATE_URI)?.let { pendingUri = Uri.parse(it) }
    }

    private fun toBundle(values: Map<TagField, String>): Bundle {
        val bundle = Bundle()
        for ((field, value) in values) bundle.putString(field.name, value)
        return bundle
    }

    private fun fromBundle(bundle: Bundle): Map<TagField, String> {
        val values = LinkedHashMap<TagField, String>()
        for (field in TagField.values()) bundle.getString(field.name)?.let { values[field] = it }
        return values
    }

    override fun getDefaultState(): Int = STATE_EXPANDED

    override fun needToManageOrientation(): Boolean = false

    override fun initialFocusedView(): View = inputs.getValue(TagField.TITLE)

    companion object {
        const val TAG = "TrackInfoBottomSheetDialog"
        private const val ARG_PATH = "evlc_tags_path"
        private const val STATE_BASELINE = "evlc_tags_baseline"
        private const val STATE_CHANGES = "evlc_tags_changes"
        private const val STATE_URI = "evlc_tags_uri"

        fun newInstance(path: String): TrackInfoBottomSheetDialog = TrackInfoBottomSheetDialog().apply {
            arguments = bundleOf(ARG_PATH to path)
        }
    }
}

/** A music file that lives on this phone can have its tags edited; a stream or a file behind a content link cannot */
fun MediaWrapper.canEditTags(): Boolean = type == MediaWrapper.TYPE_AUDIO && uri.scheme == "file" && !uri.path.isNullOrEmpty()

/** Opens the Edit tags sheet of [media], unless the restricted access mode of the app is locked */
fun FragmentActivity.editTags(media: MediaWrapper) {
    if (isFinishing || isDestroyed) return
    if (!media.canEditTags()) {
        Toast.makeText(this, R.string.evlc_tags_remote, Toast.LENGTH_LONG).show()
        return
    }
    if (showPinIfNeeded()) return
    val path = media.uri.path ?: return
    TrackInfoBottomSheetDialog.newInstance(path).show(supportFragmentManager, TrackInfoBottomSheetDialog.TAG)
}
