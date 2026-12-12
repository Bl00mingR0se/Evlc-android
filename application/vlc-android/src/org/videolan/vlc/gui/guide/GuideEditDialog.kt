package org.videolan.vlc.gui.guide

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.videolan.tools.AppScope
import org.videolan.vlc.R
import org.videolan.vlc.database.MediaDatabase
import org.videolan.vlc.guide.GuideLogos
import org.videolan.vlc.guide.GuideRepository
import org.videolan.vlc.mediadb.models.CustomGuide
import org.videolan.vlc.util.StreamSafety

/**
 * Adds a custom guide (a name, the address of an M3U channel list, optionally the address of an XMLTV listing
 * and a logo picked on the device) or edits an existing one.
 * It stores the guide itself: the screens that show the guides follow the database.
 */
class GuideEditDialog : DialogFragment() {

    private var logoUri: String? = null
    private lateinit var preview: ImageView
    private lateinit var nameLayout: TextInputLayout
    private lateinit var nameField: TextInputEditText
    private lateinit var m3uLayout: TextInputLayout
    private lateinit var m3uField: TextInputEditText
    private lateinit var xmltvLayout: TextInputLayout
    private lateinit var xmltvField: TextInputEditText

    private val logoPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            requireContext().contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            // The logo is shown now, but some providers don't allow reading it again after a restart of the app
        }
        logoUri = uri.toString()
        if (::preview.isInitialized) showLogo()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logoUri = if (savedInstanceState == null) arguments?.getString(ARG_LOGO) else savedInstanceState.getString(STATE_LOGO)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_LOGO, logoUri)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val view = LayoutInflater.from(requireContext()).inflate(R.layout.guide_edit_dialog, null)
        preview = view.findViewById(R.id.guide_logo_preview)
        nameLayout = view.findViewById(R.id.guide_name_layout)
        nameField = view.findViewById(R.id.guide_name)
        m3uLayout = view.findViewById(R.id.guide_m3u_layout)
        m3uField = view.findViewById(R.id.guide_m3u)
        xmltvLayout = view.findViewById(R.id.guide_xmltv_layout)
        xmltvField = view.findViewById(R.id.guide_xmltv)
        // Set before the texts are, so that the note is there from the start
        m3uField.doAfterTextChanged { showAddressNote(m3uLayout, it?.toString()) }
        xmltvField.doAfterTextChanged { showAddressNote(xmltvLayout, it?.toString()) }
        if (savedInstanceState == null) {
            nameField.setText(arguments?.getString(ARG_NAME))
            m3uField.setText(arguments?.getString(ARG_M3U))
            xmltvField.setText(arguments?.getString(ARG_XMLTV))
        }
        view.findViewById<View>(R.id.guide_logo_pick).setOnClickListener { pickLogo() }
        view.findViewById<View>(R.id.guide_logo_clear).setOnClickListener {
            logoUri = null
            showLogo()
        }
        showLogo()
        val creating = (arguments?.getLong(ARG_ID) ?: 0L) == 0L
        return AlertDialog.Builder(requireContext())
                .setTitle(if (creating) R.string.guide_add else R.string.guide_edit)
                .setView(view)
                .setPositiveButton(R.string.save, null)
                .setNegativeButton(R.string.cancel, null)
                .create()
    }

    override fun onStart() {
        super.onStart()
        // Set here so that a mistake in the form keeps the dialog open
        (dialog as? AlertDialog)?.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener { save() }
    }

    private fun pickLogo() {
        try {
            logoPicker.launch(arrayOf("image/*"))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(requireContext(), R.string.guide_logo_no_picker, Toast.LENGTH_LONG).show()
        }
    }

    private fun showLogo() {
        preview.setImageResource(R.drawable.ic_guide_logo_placeholder)
        val location = logoUri ?: return
        lifecycleScope.launch {
            val bitmap = GuideLogos.load(requireContext(), location, 256)
            if (bitmap != null && location == logoUri) preview.setImageBitmap(bitmap)
        }
    }

    private fun save() {
        val name = nameField.text?.toString()?.trim().orEmpty()
        val typedXmltv = xmltvField.text?.toString()?.trim().orEmpty()
        // Only web addresses are accepted, cleaned of what cannot be seen: `file:`, `content:`, `javascript:` and the like are not
        val m3u = StreamSafety.cleanWebAddress(m3uField.text?.toString())
        val xmltvUrl = StreamSafety.cleanWebAddress(typedXmltv)
        var valid = true
        if (name.isEmpty()) {
            nameLayout.error = getString(R.string.guide_name_required)
            valid = false
        } else nameLayout.error = null
        if (m3u == null) {
            m3uLayout.error = getString(R.string.guide_url_invalid)
            valid = false
        } else m3uLayout.error = null
        if (typedXmltv.isNotEmpty() && xmltvUrl == null) {
            xmltvLayout.error = getString(R.string.guide_url_invalid)
            valid = false
        } else xmltvLayout.error = null
        if (!valid || m3u == null) return

        val id = arguments?.getLong(ARG_ID) ?: 0L
        val logo = logoUri
        val app = requireContext().applicationContext
        AppScope.launch(Dispatchers.IO) {
            val dao = MediaDatabase.getInstance(app).customGuideDao()
            val old = if (id != 0L) dao.get(id) else null
            if (old == null) {
                dao.insert(CustomGuide(name = name, logoUri = logo, m3uUrl = m3u, xmltvUrl = xmltvUrl))
            } else {
                dao.update(old.copy(name = name, logoUri = logo, m3uUrl = m3u, xmltvUrl = xmltvUrl))
                // The files that were downloaded for the old addresses are of no use anymore
                if (old.m3uUrl != m3u || old.xmltvUrl != xmltvUrl) GuideRepository.forget(app, id)
            }
        }
        dismiss()
    }

    /**
     * Under an address field: what the user is told about the address they typed. It is not an error, nothing is
     * blocked: the address works, it is only said what it means when it is not encrypted or is on a private network.
     */
    private fun showAddressNote(layout: TextInputLayout, text: String?) {
        val risks = StreamSafety.risks(text?.trim())
        val notEncrypted = StreamSafety.Risk.UNENCRYPTED in risks
        val onPrivateNetwork = StreamSafety.Risk.PRIVATE_NETWORK in risks
        layout.helperText = when {
            notEncrypted && onPrivateNetwork -> getString(R.string.guide_url_note_both)
            notEncrypted -> getString(R.string.guide_url_note_unencrypted)
            onPrivateNetwork -> getString(R.string.guide_url_note_private)
            else -> null
        }
    }

    companion object {
        const val TAG = "VLC/GuideEditDialog"
        private const val ARG_ID = "id"
        private const val ARG_NAME = "name"
        private const val ARG_M3U = "m3u"
        private const val ARG_XMLTV = "xmltv"
        private const val ARG_LOGO = "logo"
        private const val STATE_LOGO = "state_logo"

        /** @param guide the guide to edit, null to add a new one */
        fun newInstance(guide: CustomGuide? = null) = GuideEditDialog().apply {
            arguments = bundleOf(
                    ARG_ID to (guide?.id ?: 0L),
                    ARG_NAME to guide?.name,
                    ARG_M3U to guide?.m3uUrl,
                    ARG_XMLTV to guide?.xmltvUrl,
                    ARG_LOGO to guide?.logoUri
            )
        }
    }
}
