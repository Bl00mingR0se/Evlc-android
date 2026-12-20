package org.videolan.vlc.gui.addons

import android.content.Context
import android.net.Uri
import android.graphics.Paint
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.format.Formatter
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.vlc.R
import org.videolan.vlc.addons.AddonColors
import org.videolan.vlc.addons.kodi.KodiAddonHandler
import org.videolan.vlc.addons.kodi.KodiAddons
import org.videolan.vlc.addons.kodi.KodiCandidate
import org.videolan.vlc.addons.kodi.KodiControl
import org.videolan.vlc.addons.kodi.KodiDependentChange
import org.videolan.vlc.addons.kodi.KodiGithubError
import org.videolan.vlc.addons.kodi.KodiGithubFetcher
import org.videolan.vlc.addons.kodi.KodiGithubImport
import org.videolan.vlc.addons.kodi.KodiGithubMissing
import org.videolan.vlc.addons.kodi.KodiGithubPlan
import org.videolan.vlc.addons.kodi.KodiGithubProblem
import org.videolan.vlc.addons.kodi.KodiGithubRef
import org.videolan.vlc.addons.kodi.KodiGithubRefParser
import org.videolan.vlc.addons.kodi.KodiGithubRefResult
import org.videolan.vlc.addons.kodi.KodiGithubRelease
import org.videolan.vlc.addons.kodi.KodiGithubSource
import org.videolan.vlc.addons.kodi.KodiGraph
import org.videolan.vlc.addons.kodi.KodiImportResult
import org.videolan.vlc.addons.kodi.KodiScanReport
import org.videolan.vlc.addons.kodi.KodiSeverity
import org.videolan.vlc.addons.kodi.KodiImporter
import org.videolan.vlc.addons.kodi.KodiInstallOrder
import org.videolan.vlc.addons.kodi.KodiInstallResult
import org.videolan.vlc.addons.kodi.KodiLimits
import org.videolan.vlc.addons.kodi.KodiNeed
import org.videolan.vlc.addons.kodi.KodiNeedAction
import org.videolan.vlc.addons.kodi.KodiOrigin
import org.videolan.vlc.addons.kodi.KodiOutlook
import org.videolan.vlc.addons.kodi.KodiPending
import org.videolan.vlc.addons.kodi.KodiPhase
import org.videolan.vlc.addons.kodi.KodiRecord
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "VLC/KodiSection"

/**
 * The Kodi part of More > Add-ons: the master switch (off until the user turns it on), the button that imports a .kodi file with a
 * bar of progress and a way to stop, the button that imports from GitHub (the address, what GitHub has, the question before the
 * download, the same bar and the same way to stop), the optional GitHub token, the question "import it?" that says what is in the
 * file and in which order it comes with what it needs (dependencies first, together, or the add-on first), and the cards of the
 * installed Kodi add-ons with what each one still waits for. Everything that the Kodi area does is in
 * [org.videolan.vlc.addons.kodi]; this only shows it. Nothing goes to the network except by a tap of the user on the GitHub button.
 *
 * Nothing here starts an add-on: this version imports, lists and manages Kodi add-ons, it does not run them. It keeps the colours of
 * the app ([palette]), so an add-on can never make this screen unreadable.
 *
 * [host] is the fragment that shows the section; its view must exist before [refresh] or any import is called, and [release] is to
 * be called when its view goes away.
 */
class KodiSection(
    private val host: Fragment,
    private val palette: AddonColors,
    private val chooseFile: () -> Unit
) {
    private val context: Context = host.requireContext()
    private val app: Context = context.applicationContext
    private val ui = Handler(Looper.getMainLooper())

    /** The whole section, to be put into the page */
    val view = LinearLayout(context)
    private val body = LinearLayout(context)
    private val cards = LinearLayout(context)
    private val emptyLine: TextView

    private var released = false
    private var working: Job? = null
    private var stop: AtomicBoolean? = null
    private var progress: Progress? = null
    private var waiting: KodiPending? = null
    private var confirmDialog: AlertDialog? = null

    /** The window "Details" of an add-on, when it is open */
    private var detailsDialog: KodiDetailsDialog? = null

    /** The window "Settings" of an add-on, when it is open */
    private var settingsDialog: KodiSettingsDialog? = null

    /** The question that is open (the address, the choice of a file, the download, the token): at most one */
    private var askDialog: AlertDialog? = null

    /** The fetcher of the import from GitHub that runs (the other thread of Cancel and of [release] stops it) */
    @Volatile
    private var fetcher: KodiGithubFetcher? = null

    /** [copyLabel] is the text of the first phase: "Copying the file" or "Downloading from GitHub" */
    private class Progress(val dialog: AlertDialog, val text: TextView, val bar: ProgressBar, val copyLabel: Int)

    private class Row(val record: KodiRecord, val outlook: KodiOutlook?)

    init {
        view.orientation = LinearLayout.VERTICAL
        view.addView(label(context.getString(R.string.evlc_kodi_title), 16f, palette.text, true), wide())
        view.addView(label(context.getString(R.string.evlc_kodi_intro), 14f, palette.textSecondary, false), wide(dp(8)))

        val master = SwitchCompat(context)
        master.text = context.getString(R.string.evlc_kodi_switch)
        master.setTextColor(palette.text)
        master.isChecked = KodiAddons.isOn(app)
        master.setOnCheckedChangeListener { _, on ->
            KodiAddons.setOn(app, on)
            refresh()
        }
        view.addView(master, wide(dp(12)))

        body.orientation = LinearLayout.VERTICAL
        body.addView(button(context.getString(R.string.evlc_kodi_import)) { chooseFile() }, wide(dp(12)))
        body.addView(button(context.getString(R.string.evlc_kodi_github_button)) { importFromGithub() }, wide(dp(8)))
        body.addView(linkLine(context.getString(R.string.evlc_kodi_token_button)) { askToken() }, wide(dp(4)))
        body.addView(label(context.getString(R.string.evlc_kodi_installed), 16f, palette.text, true), wide(dp(20)))
        emptyLine = label(context.getString(R.string.evlc_kodi_empty), 14f, palette.textSecondary, false)
        body.addView(emptyLine, wide(dp(8)))
        cards.orientation = LinearLayout.VERTICAL
        body.addView(cards, wide())
        body.visibility = if (master.isChecked) View.VISIBLE else View.GONE
        view.addView(body, wide())
    }

    // ---- small helpers ---------------------------------------------------------------------------------------------------

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun label(text: String, size: Float, color: Int, bold: Boolean): TextView {
        val line = TextView(context)
        line.text = text
        line.textSize = size
        line.setTextColor(color)
        if (bold) line.setTypeface(line.typeface, android.graphics.Typeface.BOLD)
        return line
    }

    private fun button(text: String, onClick: () -> Unit): MaterialButton {
        val button = MaterialButton(context)
        button.text = text
        button.isAllCaps = false
        button.setOnClickListener { onClick() }
        return button
    }

    /** A line of text that is tapped like a link (at least 48 dp high, as a touch target should be) */
    private fun linkLine(text: String, onClick: () -> Unit): TextView {
        val line = label(text, 14f, palette.text, false)
        line.paintFlags = line.paintFlags or Paint.UNDERLINE_TEXT_FLAG
        line.gravity = Gravity.CENTER_VERTICAL
        line.minHeight = dp(48)
        line.setOnClickListener { onClick() }
        return line
    }

    private fun wide(topMargin: Int = 0): LinearLayout.LayoutParams {
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        params.topMargin = topMargin
        return params
    }

    private fun sizeText(bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

    private fun toast(text: String) = Toast.makeText(app, text, Toast.LENGTH_LONG).show()

    private fun problem(text: String) {
        AlertDialog.Builder(context)
            .setTitle(R.string.evlc_addon_cannot_install)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** One line for each thing that the user has to do, deepest first */
    private fun needLines(needs: List<KodiNeed>): String = needs.joinToString("\n") { need ->
        val version = need.version
        when (need.action) {
            KodiNeedAction.INSTALL ->
                if (version != null) context.getString(R.string.evlc_kodi_need_install_version, need.id, version)
                else context.getString(R.string.evlc_kodi_need_install, need.id)
            KodiNeedAction.UPDATE -> context.getString(R.string.evlc_kodi_need_update, need.id, version ?: "")
            KodiNeedAction.TURN_ON -> context.getString(R.string.evlc_kodi_need_turn_on, need.id)
        }
    }

    private fun names(changes: List<KodiDependentChange>): String = changes.joinToString("\n") { it.record.name }

    // ---- the list --------------------------------------------------------------------------------------------------------

    /** Shows or hides the section by the switch, and (when it is on) lists the installed Kodi add-ons */
    fun refresh() {
        if (released) return
        val on = KodiAddons.isOn(app)
        body.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) return
        host.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val rows = withContext(Dispatchers.IO) {
                    val handler = KodiAddons.handler(app)
                    // what an interrupted job left (nothing runs in the background to do it)
                    handler.sweep()
                    val records = handler.list()
                    val graph = KodiGraph(records)
                    records.map { Row(it, graph.outlookOf(it.id)) }
                }
                show(rows)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not list the Kodi add-ons", e)
            }
        }
    }

    private fun show(rows: List<Row>) {
        if (released) return
        cards.removeAllViews()
        emptyLine.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        for (row in rows) cards.addView(card(row), wide(dp(12)))
    }

    private fun sourceLine(record: KodiRecord): String =
        if (record.isGitHub) {
            val ref = record.ref
            context.getString(R.string.evlc_kodi_source_github, record.origin.removePrefix("github:") + (if (ref != null) "@$ref" else ""))
        } else {
            context.getString(R.string.evlc_kodi_source_local)
        }

    private fun card(row: Row): View {
        val record = row.record
        val card = LinearLayout(context)
        card.orientation = LinearLayout.VERTICAL
        card.setBackgroundColor(palette.surface)
        card.setPadding(dp(12), dp(12), dp(12), dp(12))
        card.addView(label(record.name + "  " + record.version, 16f, palette.text, true), wide())
        card.addView(label(sourceLine(record), 12f, palette.textSecondary, false), wide())
        if (record.provider.isNotEmpty()) {
            card.addView(label(context.getString(R.string.evlc_addon_by, record.provider), 12f, palette.textSecondary, false), wide())
        }
        if (record.summary.isNotEmpty()) card.addView(label(record.summary, 14f, palette.text, false), wide(dp(6)))
        if (record.sizeBytes > 0) {
            card.addView(label(context.getString(R.string.evlc_kodi_card_size, sizeText(record.sizeBytes), record.files), 12f, palette.textSecondary, false), wide(dp(6)))
        }
        val outlook = row.outlook
        if (outlook != null) {
            if (outlook.isReady) {
                card.addView(label(context.getString(R.string.evlc_kodi_card_ok), 12f, palette.textSecondary, false), wide(dp(6)))
            } else {
                card.addView(label(context.getString(R.string.evlc_kodi_card_waiting, needLines(outlook.needs)), 14f, palette.text, false), wide(dp(6)))
            }
            val optional = outlook.optionalNotSatisfied
            if (optional.isNotEmpty()) {
                val ids = optional.joinToString(", ") { it.dependency.id }
                card.addView(label(context.getString(R.string.evlc_kodi_card_optional, ids), 12f, palette.textSecondary, false), wide(dp(4)))
            }
        }
        val toggle = SwitchCompat(context)
        toggle.text = context.getString(R.string.evlc_addon_turned_on)
        toggle.setTextColor(palette.text)
        toggle.isChecked = record.enabled
        toggle.setOnCheckedChangeListener { _, on -> askSwitch(record, on) }
        card.addView(toggle, wide(dp(8)))
        val actions = LinearLayout(context)
        actions.orientation = LinearLayout.HORIZONTAL
        actions.addView(button(context.getString(R.string.evlc_kodi_details_button)) { showDetails(record) })
        val gap = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        gap.leftMargin = dp(8)
        actions.addView(button(context.getString(R.string.evlc_kodi_settings_button)) { showSettings(record) }, gap)
        val remove = button(context.getString(R.string.evlc_addon_remove)) { askRemove(record) }
        val gapRemove = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        gapRemove.leftMargin = dp(8)
        actions.addView(remove, gapRemove)
        val row = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        row.topMargin = dp(8)
        card.addView(actions, row)
        return card
    }

    // ---- turn on or off, remove ------------------------------------------------------------------------------------------

    private fun askSwitch(record: KodiRecord, on: Boolean) {
        host.viewLifecycleOwner.lifecycleScope.launch {
            val affected = withContext(Dispatchers.IO) { KodiAddons.handler(app).previewEnabled(record.id, on) }
            val stopped = affected.filter { it.stopped }
            if (!on && stopped.isNotEmpty()) {
                AlertDialog.Builder(context)
                    .setTitle(context.getString(R.string.evlc_kodi_turn_off_title, record.name))
                    .setMessage(context.getString(R.string.evlc_kodi_turn_off_message, names(stopped)))
                    .setPositiveButton(R.string.evlc_kodi_turn_off_button) { _, _ -> applySwitch(record, false) }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> refresh() }
                    .setOnCancelListener { refresh() }
                    .show()
            } else {
                applySwitch(record, on)
            }
        }
    }

    private fun applySwitch(record: KodiRecord, on: Boolean) {
        host.viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { KodiAddons.handler(app).setEnabled(record.id, on) }
            val unlocked = result.affected.filter { it.unlocked }
            if (on && unlocked.isNotEmpty()) {
                toast(context.getString(R.string.evlc_kodi_done_unlocked, unlocked.joinToString(", ") { it.record.name }))
            }
            refresh()
        }
    }

    private fun askRemove(record: KodiRecord) {
        host.viewLifecycleOwner.lifecycleScope.launch {
            val affected = withContext(Dispatchers.IO) { KodiAddons.handler(app).previewRemove(record.id) }
            val stopped = affected.filter { it.stopped }
            var message = context.getString(R.string.evlc_kodi_remove_message, record.name)
            if (stopped.isNotEmpty()) message += "\n\n" + context.getString(R.string.evlc_kodi_remove_needed, names(stopped))
            AlertDialog.Builder(context)
                .setTitle(R.string.evlc_addon_remove)
                .setMessage(message)
                .setPositiveButton(R.string.evlc_addon_remove) { _, _ -> remove(record) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun remove(record: KodiRecord) {
        host.viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) { KodiAddons.handler(app).remove(record.id) }
            refresh()
        }
    }

    // ---- details ---------------------------------------------------------------------------------------------------------

    /** Opens the window with the languages, settings, skin colours and storage of one add-on (one window at a time) */
    private fun showDetails(record: KodiRecord) {
        if (released) return
        detailsDialog?.dismiss()
        lateinit var shown: KodiDetailsDialog
        shown = KodiDetailsDialog(host, record) { if (detailsDialog === shown) detailsDialog = null }
        detailsDialog = shown
        shown.show()
    }

    // ---- settings --------------------------------------------------------------------------------------------------------

    /** Opens the window with the options of one add-on (one window at a time), painted with the skin of the add-on if it has one */
    private fun showSettings(record: KodiRecord) {
        if (released) return
        settingsDialog?.dismiss()
        lateinit var shown: KodiSettingsDialog
        shown = KodiSettingsDialog(host, record) { if (settingsDialog === shown) settingsDialog = null }
        settingsDialog = shown
        shown.show()
    }

    // ---- importing a file ------------------------------------------------------------------------------------------------

    /** True while a job runs that the user did not stop, or an import waits for the answer "install it?" */
    private fun busy(): Boolean = (working?.isActive == true && stop?.get() != true) || waiting != null

    /** A file that the user picked, and that the router sent here because its name ends in .kodi */
    fun importPicked(uri: Uri, name: String?, size: Long) {
        if (released) return
        if (!KodiAddons.isOn(app)) {
            problem(context.getString(R.string.evlc_kodi_turn_on_first))
            return
        }
        // one import at a time: the next one waits for the answer to this one
        if (busy()) return
        val flag = AtomicBoolean(false)
        stop = flag
        val shown = showProgress(
            R.string.evlc_kodi_working_title, context.getString(R.string.evlc_kodi_phase_copy), R.string.evlc_kodi_phase_copy, true
        ) { flag.set(true) }
        progress = shown
        working = host.viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { read(uri, name, size, flag, shown) }
            shown.dialog.dismiss()
            if (progress === shown) progress = null
            finish(result)
        }
    }

    /** The user picked a file for Kodi, but its name does not end in .kodi */
    fun notAKodiFile() {
        if (!released) problem(context.getString(R.string.evlc_kodi_not_kodi_file))
    }

    /** What the import made of a file or of a download: the question "import it?", or the reason why not */
    private fun finish(result: KodiImportResult) {
        if (released) {
            // nobody is there to answer: what was unpacked is thrown away
            if (result is KodiImportResult.Ready) discard(result.pending)
            return
        }
        when (result) {
            is KodiImportResult.Ready -> confirm(result.pending)
            is KodiImportResult.Invalid -> problem(result.reason)
            is KodiImportResult.TooBig -> problem(context.getString(R.string.evlc_kodi_too_big, sizeText(result.limitBytes)))
            is KodiImportResult.NoSpace ->
                problem(context.getString(R.string.evlc_kodi_no_space, sizeText(result.neededBytes), sizeText(result.availableBytes)))
            is KodiImportResult.Blocked -> showBlocked(result.reports)
            KodiImportResult.Cancelled -> toast(context.getString(R.string.evlc_kodi_stopped))
            is KodiImportResult.Failed -> problem(context.getString(R.string.evlc_kodi_failed, result.reason))
        }
    }

    /** The stop flag as the job reads it, and the bar (if there is one) as the job feeds it */
    private fun controlOf(flag: AtomicBoolean, shown: Progress?): KodiControl = object : KodiControl {
        override fun isCancelled(): Boolean = flag.get()

        override fun onProgress(phase: KodiPhase, done: Long, total: Long) {
            if (shown != null) ui.post { update(shown, phase, done, total) }
        }
    }

    /** Copies, checks and unpacks the file: the long part, on a background thread */
    private fun read(uri: Uri, name: String?, size: Long, flag: AtomicBoolean, shown: Progress): KodiImportResult {
        val control = controlOf(flag, shown)
        return try {
            val input = app.contentResolver.openInputStream(uri)
            if (input == null) {
                KodiImportResult.Failed("the file could not be opened")
            } else {
                val handler = KodiAddons.handler(app)
                val result = input.use { KodiImporter.fromStream(handler, it, size, KodiOrigin.Local(name), control) }
                settle(handler, result, flag)
            }
        } catch (e: IOException) {
            Log.w(TAG, "Could not read the file", e)
            KodiImportResult.Failed(e.javaClass.simpleName)
        } catch (e: SecurityException) {
            Log.w(TAG, "No access to the file", e)
            KodiImportResult.Failed("no access to the file")
        }
    }

    /** An import that is ready when the screen has gone away (or the user stopped it) is thrown away: nobody is there to answer */
    private fun settle(handler: KodiAddonHandler, result: KodiImportResult, flag: AtomicBoolean): KodiImportResult {
        if (result is KodiImportResult.Ready && flag.get()) {
            handler.discard(result.pending)
            return KodiImportResult.Cancelled
        }
        return result
    }

    /**
     * The bar of a job, with a way to stop it. [first] is the line before the first report; [copyLabel] names the first phase
     * (copying a file, or downloading); [note] is the line that says that a big add-on takes time (not for a short question).
     */
    private fun showProgress(title: Int, first: String, copyLabel: Int, note: Boolean, onCancel: () -> Unit): Progress {
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(24), dp(16), dp(24), dp(8))
        val text = TextView(context)
        text.text = first
        box.addView(text, wide())
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
        bar.isIndeterminate = true
        bar.max = 1000
        box.addView(bar, wide(dp(8)))
        if (note) {
            val line = TextView(context)
            line.text = context.getString(R.string.evlc_kodi_keep_open)
            line.textSize = 12f
            box.addView(line, wide(dp(12)))
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> onCancel() }
            .create()
        dialog.show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        return Progress(dialog, text, bar, copyLabel)
    }

    private fun update(shown: Progress, phase: KodiPhase, done: Long, total: Long) {
        val step = context.getString(
            when (phase) {
                KodiPhase.COPYING -> shown.copyLabel
                KodiPhase.CHECKING -> R.string.evlc_kodi_phase_check
                KodiPhase.UNPACKING -> R.string.evlc_kodi_phase_unpack
                KodiPhase.SCANNING -> R.string.evlc_kodi_phase_scan
                KodiPhase.INSTALLING -> R.string.evlc_kodi_phase_install
            }
        )
        if (total > 0) {
            shown.bar.isIndeterminate = false
            shown.bar.progress = ((done * 1000L) / total).coerceIn(0L, 1000L).toInt()
            shown.text.text = context.getString(R.string.evlc_kodi_progress, step, sizeText(done), sizeText(total))
        } else {
            shown.bar.isIndeterminate = true
            shown.text.text = context.getString(R.string.evlc_kodi_progress_unknown, step, sizeText(done))
        }
    }

    // ---- importing from GitHub -------------------------------------------------------------------------------------------

    /**
     * The button "Import from GitHub". Four steps, each one a tap of the user: the address, what GitHub has (a short wait that can
     * be stopped), the question "download it?" that says what comes from where and how big it is, and the download (the bar of a
     * file, and the question "import it?" after it). Nothing goes to the network before the second step, and nothing is downloaded
     * before the fourth.
     */
    private fun importFromGithub() {
        if (released) return
        if (!KodiAddons.isOn(app)) {
            problem(context.getString(R.string.evlc_kodi_turn_on_first))
            return
        }
        if (busy()) return
        askAddress("")
    }

    private fun badAddress(problem: KodiGithubProblem): String = context.getString(
        when (problem) {
            KodiGithubProblem.EMPTY -> R.string.evlc_kodi_gh_bad_empty
            KodiGithubProblem.NOT_GITHUB -> R.string.evlc_kodi_gh_bad_not_github
            KodiGithubProblem.OTHER_PAGE -> R.string.evlc_kodi_gh_bad_other_page
            KodiGithubProblem.BAD_NAME -> R.string.evlc_kodi_gh_bad_name
        }
    )

    /** Step 1: the address. A wrong one is told in the box and the box stays open. */
    private fun askAddress(previous: String) {
        val field = EditText(context)
        field.hint = context.getString(R.string.evlc_kodi_gh_ask_hint)
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        field.setSingleLine()
        field.imeOptions = EditorInfo.IME_ACTION_GO
        field.setText(previous)
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(24), dp(8), dp(24), 0)
        box.addView(field, wide())
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.evlc_kodi_gh_ask_title)
            .setMessage(R.string.evlc_kodi_gh_ask_message)
            .setView(box)
            .setPositiveButton(R.string.evlc_kodi_gh_ask_go, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        fun go() {
            when (val parsed = KodiGithubRefParser.parse(field.text.toString())) {
                is KodiGithubRefResult.Bad -> field.error = badAddress(parsed.problem)
                is KodiGithubRefResult.Ok -> {
                    dialog.dismiss()
                    lookUp(parsed.ref)
                }
            }
        }
        // the button is taken over so that a wrong address does not close the box
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { go() } }
        field.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO) {
                go()
                true
            } else {
                false
            }
        }
        dialog.setOnDismissListener { if (askDialog === dialog) askDialog = null }
        askDialog = dialog
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
    }

    /** Stops what runs for GitHub: the job reads the flag, and the request that waits for GitHub fails at once */
    private fun stopGithub(flag: AtomicBoolean) {
        flag.set(true)
        fetcher?.abort()
    }

    /** Step 2: asks GitHub what [ref] stands for */
    private fun lookUp(ref: KodiGithubRef) {
        val flag = AtomicBoolean(false)
        stop = flag
        val shown = showProgress(
            R.string.evlc_kodi_gh_working_title, context.getString(R.string.evlc_kodi_gh_asking, ref.slug),
            R.string.evlc_kodi_phase_download, false
        ) { stopGithub(flag) }
        progress = shown
        working = host.viewLifecycleOwner.lifecycleScope.launch {
            val plan = withContext(Dispatchers.IO) { ask(ref, flag) }
            shown.dialog.dismiss()
            if (progress === shown) progress = null
            if (released) return@launch
            if (flag.get()) {
                toast(context.getString(R.string.evlc_kodi_stopped))
                return@launch
            }
            when (plan) {
                is KodiGithubPlan.One -> askDownload(plan.source, plan.release)
                is KodiGithubPlan.Choose -> choose(plan)
                is KodiGithubPlan.TooBig -> problem(context.getString(R.string.evlc_kodi_too_big, sizeText(plan.limitBytes)))
                is KodiGithubPlan.Problem -> githubProblem(plan.error, ref.slug)
            }
        }
    }

    /** The requests to GitHub: on a background thread (the key store, the network) */
    private fun ask(ref: KodiGithubRef, flag: AtomicBoolean): KodiGithubPlan {
        return try {
            val mine = KodiAddons.githubFetcher(app)
            fetcher = mine
            // a stop that came before the fetcher was there: the first request is not made
            if (flag.get()) mine.abort()
            mine.plan(ref, controlOf(flag, null))
        } catch (e: Exception) {
            Log.w(TAG, "The GitHub lookup failed (" + e.javaClass.simpleName + ")")
            KodiGithubPlan.Problem(KodiGithubError.Failed(e.javaClass.simpleName))
        }
    }

    private fun choiceText(source: KodiGithubSource): String {
        val asset = source.asset ?: return context.getString(R.string.evlc_kodi_gh_choice_source)
        return if (source.sizeBytes >= 0) context.getString(R.string.evlc_kodi_gh_choice_file, asset, sizeText(source.sizeBytes)) else asset
    }

    /** Step 2b: several files could be it, the user picks one */
    private fun choose(plan: KodiGithubPlan.Choose) {
        val items = ArrayList<CharSequence>()
        for (source in plan.sources) items.add(choiceText(source))
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.evlc_kodi_gh_choose_title)
            .setItems(items.toTypedArray()) { _, which -> askDownload(plan.sources[which], plan.release) }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnDismissListener { if (askDialog === dialog) askDialog = null }
        askDialog = dialog
        dialog.show()
    }

    /** Step 3: what would come from where, and how big it is, before one byte of it is downloaded */
    private fun askDownload(source: KodiGithubSource, release: KodiGithubRelease?) {
        if (released) return
        val text = StringBuilder()
        text.append(context.getString(R.string.evlc_kodi_gh_line_repo, source.slug))
        if (release != null) {
            var shown = release.tag
            val name = release.name
            if (name != null && name != release.tag) shown += " ($name)"
            if (release.prerelease) shown += ", " + context.getString(R.string.evlc_kodi_gh_prerelease)
            text.append('\n').append(context.getString(R.string.evlc_kodi_gh_line_release, shown))
        }
        val asset = source.asset
        text.append('\n')
        when {
            asset != null -> text.append(context.getString(R.string.evlc_kodi_gh_line_file, asset))
            source.ref != null -> text.append(context.getString(R.string.evlc_kodi_gh_line_source_ref, source.ref))
            else -> text.append(context.getString(R.string.evlc_kodi_gh_line_source_default))
        }
        text.append('\n')
        if (source.sizeBytes >= 0) {
            text.append(context.getString(R.string.evlc_kodi_gh_line_size, sizeText(source.sizeBytes)))
        } else {
            text.append(context.getString(R.string.evlc_kodi_gh_line_size_unknown, sizeText(KodiLimits.DEFAULT.maxArchiveBytes)))
        }
        if (KodiAddons.isMetered(app)) text.append("\n\n").append(context.getString(R.string.evlc_kodi_gh_metered))
        text.append("\n\n").append(context.getString(R.string.evlc_kodi_gh_after))
        text.append("\n\n").append(context.getString(R.string.evlc_kodi_trust))
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.evlc_kodi_gh_confirm_title)
            .setMessage(text.toString())
            .setPositiveButton(R.string.evlc_kodi_gh_go) { _, _ -> download(source) }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnDismissListener { if (askDialog === dialog) askDialog = null }
        askDialog = dialog
        dialog.show()
    }

    /** Step 4: the download. It ends in the same question "import it?" as a file from the phone. */
    private fun download(source: KodiGithubSource) {
        if (released || busy()) return
        val flag = AtomicBoolean(false)
        stop = flag
        val shown = showProgress(
            R.string.evlc_kodi_gh_working_title, context.getString(R.string.evlc_kodi_phase_download),
            R.string.evlc_kodi_phase_download, true
        ) { stopGithub(flag) }
        progress = shown
        working = host.viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { fetch(source, flag, shown) }
            shown.dialog.dismiss()
            if (progress === shown) progress = null
            when (result) {
                is KodiGithubImport.Imported -> finish(result.result)
                is KodiGithubImport.Problem -> if (!released) githubProblem(result.error, source.slug)
            }
        }
    }

    /** Downloads, checks and unpacks: the long part, on a background thread */
    private fun fetch(source: KodiGithubSource, flag: AtomicBoolean, shown: Progress): KodiGithubImport {
        return try {
            val mine = KodiAddons.githubFetcher(app)
            fetcher = mine
            if (flag.get()) mine.abort()
            val handler = KodiAddons.handler(app)
            when (val result = mine.download(source, handler, controlOf(flag, shown))) {
                is KodiGithubImport.Imported -> KodiGithubImport.Imported(settle(handler, result.result, flag))
                is KodiGithubImport.Problem -> result
            }
        } catch (e: Exception) {
            Log.w(TAG, "The GitHub download failed (" + e.javaClass.simpleName + ")")
            KodiGithubImport.Problem(KodiGithubError.Failed(e.javaClass.simpleName))
        }
    }

    /** What went wrong with GitHub, in words. None of the texts has anything of the token. */
    private fun githubProblem(error: KodiGithubError, slug: String) {
        when (error) {
            KodiGithubError.Cancelled -> toast(context.getString(R.string.evlc_kodi_stopped))
            is KodiGithubError.NotFound -> problem(
                when (error.what) {
                    KodiGithubMissing.REPOSITORY -> context.getString(R.string.evlc_kodi_gh_nf_repository, slug)
                    KodiGithubMissing.REF -> context.getString(R.string.evlc_kodi_gh_nf_ref, slug)
                    KodiGithubMissing.RELEASE -> context.getString(R.string.evlc_kodi_gh_nf_release, slug)
                    KodiGithubMissing.FILE -> context.getString(R.string.evlc_kodi_gh_nf_file)
                }
            )
            is KodiGithubError.RateLimited -> {
                val minutes = error.minutesLeft(System.currentTimeMillis())
                var text = if (minutes > 0) context.getString(R.string.evlc_kodi_gh_limit_minutes, minutes)
                else context.getString(R.string.evlc_kodi_gh_limit_unknown)
                if (!error.withToken) text += "\n\n" + context.getString(R.string.evlc_kodi_gh_limit_token_hint)
                problem(text)
            }
            is KodiGithubError.Refused -> {
                val host = error.host
                problem(
                    if (host != null) context.getString(R.string.evlc_kodi_gh_refused_host, host)
                    else context.getString(R.string.evlc_kodi_gh_refused, error.reason)
                )
            }
            is KodiGithubError.Failed -> problem(context.getString(R.string.evlc_kodi_gh_failed, error.reason))
        }
    }

    // ---- the GitHub token (optional) -------------------------------------------------------------------------------------

    /** Says how the token is kept, and takes a new one or removes the one that is kept. The text of the token is never shown again. */
    private fun askToken() {
        if (released) return
        host.viewLifecycleOwner.lifecycleScope.launch {
            // the key store can take a moment
            val has = withContext(Dispatchers.IO) { KodiAddons.githubToken(app) != null }
            if (released) return@launch
            showTokenDialog(has)
        }
    }

    private fun showTokenDialog(has: Boolean) {
        val field = EditText(context)
        field.hint = context.getString(R.string.evlc_kodi_token_hint)
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        field.setSingleLine()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) field.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(24), dp(8), dp(24), 0)
        box.addView(field, wide())
        val state = context.getString(if (has) R.string.evlc_kodi_token_state_set else R.string.evlc_kodi_token_state_none)
        val builder = AlertDialog.Builder(context)
            .setTitle(R.string.evlc_kodi_token_title)
            .setMessage(context.getString(R.string.evlc_kodi_token_message) + "\n\n" + state)
            .setView(box)
            .setPositiveButton(R.string.evlc_kodi_token_save, null)
            .setNegativeButton(android.R.string.cancel, null)
        if (has) builder.setNeutralButton(R.string.evlc_kodi_token_remove) { _, _ -> saveToken(null, null) }
        val dialog = builder.create()
        // the button is taken over so that a text that is not a token does not close the box
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { saveToken(field.text.toString(), dialog, field) } }
        dialog.setOnDismissListener { if (askDialog === dialog) askDialog = null }
        askDialog = dialog
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
    }

    private fun saveToken(text: String?, dialog: AlertDialog?, field: EditText? = null) {
        host.viewLifecycleOwner.lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) { KodiAddons.setGithubToken(app, text) }
            when (outcome) {
                KodiAddons.TokenResult.SAVED -> {
                    dialog?.dismiss()
                    toast(context.getString(R.string.evlc_kodi_token_saved))
                }
                KodiAddons.TokenResult.REMOVED -> {
                    dialog?.dismiss()
                    toast(context.getString(R.string.evlc_kodi_token_removed))
                }
                KodiAddons.TokenResult.NOT_A_TOKEN -> field?.error = context.getString(R.string.evlc_kodi_token_bad)
                KodiAddons.TokenResult.NOT_KEPT -> {
                    dialog?.dismiss()
                    problem(context.getString(R.string.evlc_kodi_token_not_kept))
                }
            }
        }
    }

    // ---- the question and the answer -------------------------------------------------------------------------------------

    private fun stateLine(candidate: KodiCandidate): String {
        val installed = candidate.installed
        return when {
            installed == null -> context.getString(R.string.evlc_kodi_state_new)
            candidate.change == 1 -> context.getString(R.string.evlc_kodi_state_update, installed.version)
            candidate.change == 0 -> context.getString(R.string.evlc_kodi_state_same)
            else -> context.getString(R.string.evlc_kodi_state_older, installed.version)
        }
    }

    /** In which order the add-on comes with what it needs (null when it needs nothing that could be installed) */
    private fun orderLine(candidate: KodiCandidate): String? {
        val planned = candidate.planned
        return when (planned.order) {
            KodiInstallOrder.STANDALONE -> null
            KodiInstallOrder.TOGETHER -> context.getString(R.string.evlc_kodi_order_together, planned.inSameArchive.joinToString(", "))
            KodiInstallOrder.DEPENDENCIES_FIRST -> context.getString(R.string.evlc_kodi_order_deps_first)
            KodiInstallOrder.ADDON_FIRST -> context.getString(R.string.evlc_kodi_order_addon_first, needLines(planned.outlook.needs))
        }
    }

    private fun confirm(pending: KodiPending) {
        waiting = pending
        val candidates = pending.candidates
        val text = StringBuilder()
        for ((index, candidate) in candidates.withIndex()) {
            if (index > 0) text.append("\n\n")
            text.append(candidate.manifest.name).append("  ").append(candidate.manifest.version)
                .append("  (").append(sizeText(candidate.bytes)).append(")\n")
            text.append(stateLine(candidate))
            val order = orderLine(candidate)
            if (order != null) text.append('\n').append(order)
        }
        val warnings = candidates.flatMap { c -> c.scan.of(KodiSeverity.WARN).map { c.manifest.name + ": " + it.text() } }
        if (warnings.isNotEmpty()) {
            text.append("\n\n").append(context.getString(R.string.evlc_kodi_warn_heading))
            for (line in warnings.take(MAX_SHOWN_FINDINGS)) text.append("\n\u2022 ").append(line)
            if (warnings.size > MAX_SHOWN_FINDINGS) text.append('\n').append(context.getString(R.string.evlc_kodi_scan_more, warnings.size - MAX_SHOWN_FINDINGS))
        }
        text.append("\n\n").append(context.getString(R.string.evlc_kodi_trust))
        val title = if (candidates.size == 1) context.getString(R.string.evlc_kodi_confirm_one, candidates[0].manifest.name)
        else context.getString(R.string.evlc_kodi_confirm_many, candidates.size)
        var decided = false
        confirmDialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(text.toString())
            .setPositiveButton(if (warnings.isEmpty()) R.string.evlc_addon_install_button else R.string.evlc_kodi_install_anyway) { _, _ ->
                decided = true
                install(pending)
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                decided = true
                discard(pending)
            }
            .setOnDismissListener {
                confirmDialog = null
                if (!decided) discard(pending)
            }
            .show()
    }

    /** What the safety check refused: which add-on, and what was found in it (the first few findings of each) */
    private fun showBlocked(reports: List<KodiScanReport>) {
        val text = StringBuilder()
        for ((index, report) in reports.withIndex()) {
            if (index > 0) text.append("\n\n")
            val found = report.of(KodiSeverity.BLOCK)
            text.append(report.addonId)
            for (item in found.take(MAX_SHOWN_FINDINGS)) text.append("\n\u2022 ").append(item.text())
            if (found.size > MAX_SHOWN_FINDINGS) text.append('\n').append(context.getString(R.string.evlc_kodi_scan_more, found.size - MAX_SHOWN_FINDINGS))
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.evlc_kodi_blocked_title)
            .setMessage(context.getString(R.string.evlc_kodi_blocked_message, text.toString()))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun install(pending: KodiPending) {
        host.viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { KodiAddons.handler(app).commit(pending) }
            waiting = null
            when (result) {
                is KodiInstallResult.Failed -> problem(result.reason)
                is KodiInstallResult.Ok -> done(result)
            }
            refresh()
        }
    }

    /** Says what was installed, and (the point of the order) what is still missing and what this unlocked */
    private fun done(result: KodiInstallResult.Ok) {
        val lines = ArrayList<String>()
        var important = result.installed.size > 1
        for (installed in result.installed) {
            val planned = installed.planned
            if (planned.order == KodiInstallOrder.ADDON_FIRST) {
                important = true
                lines.add(context.getString(R.string.evlc_kodi_done_waiting, installed.record.name, needLines(planned.outlook.needs)))
            } else {
                lines.add(context.getString(R.string.evlc_addon_installed, installed.record.name))
            }
        }
        val unlocked = result.dependents.filter { it.unlocked }
        if (unlocked.isNotEmpty()) {
            important = true
            lines.add(context.getString(R.string.evlc_kodi_done_unlocked, unlocked.joinToString(", ") { it.record.name }))
        }
        for (change in result.dependents.filter { it.stillWaiting }) {
            important = true
            lines.add(context.getString(R.string.evlc_kodi_done_still, change.record.name, needLines(change.after.needs)))
        }
        val text = lines.joinToString("\n\n")
        if (important) {
            AlertDialog.Builder(context).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
        } else {
            toast(text)
        }
    }

    /** Deletes the unpacked files of an import that was not wanted: off the main thread, a big add-on has many files */
    private fun discard(pending: KodiPending) {
        if (waiting === pending) waiting = null
        val handler = KodiAddons.handler(app)
        Thread({ handler.discard(pending) }, "kodi-discard").start()
    }

    /** The view of the screen is going away: stop what runs, and throw away what waits for an answer */
    fun release() {
        released = true
        stop?.set(true)
        fetcher?.abort()
        fetcher = null
        working?.cancel()
        progress?.dialog?.dismiss()
        progress = null
        askDialog?.dismiss()
        askDialog = null
        detailsDialog?.dismiss()
        detailsDialog = null
        settingsDialog?.dismiss()
        settingsDialog = null
        // dismissing the question discards what it asks about
        confirmDialog?.dismiss()
        confirmDialog = null
        waiting?.let { discard(it) }
        waiting = null
    }
}

/** How many findings of the safety check a dialog lists (the rest is counted) */
private const val MAX_SHOWN_FINDINGS = 5
