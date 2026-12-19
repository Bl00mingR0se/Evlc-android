package org.videolan.vlc.gui.addons

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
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
import org.videolan.vlc.addons.kodi.KodiAddons
import org.videolan.vlc.addons.kodi.KodiCandidate
import org.videolan.vlc.addons.kodi.KodiControl
import org.videolan.vlc.addons.kodi.KodiDependentChange
import org.videolan.vlc.addons.kodi.KodiGraph
import org.videolan.vlc.addons.kodi.KodiImportResult
import org.videolan.vlc.addons.kodi.KodiImporter
import org.videolan.vlc.addons.kodi.KodiInstallOrder
import org.videolan.vlc.addons.kodi.KodiInstallResult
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
 * bar of progress and a way to stop, the question "import it?" that says what is in the file and in which order it comes with what
 * it needs (dependencies first, together, or the add-on first), and the cards of the installed Kodi add-ons with what each one
 * still waits for. Everything that the Kodi area does is in [org.videolan.vlc.addons.kodi]; this only shows it.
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

    private class Progress(val dialog: AlertDialog, val text: TextView, val bar: ProgressBar)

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
        val remove = button(context.getString(R.string.evlc_addon_remove)) { askRemove(record) }
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        params.topMargin = dp(8)
        card.addView(remove, params)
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

    // ---- importing a file ------------------------------------------------------------------------------------------------

    /** A file that the user picked, and that the router sent here because its name ends in .kodi */
    fun importPicked(uri: Uri, name: String?, size: Long) {
        if (released) return
        if (!KodiAddons.isOn(app)) {
            problem(context.getString(R.string.evlc_kodi_turn_on_first))
            return
        }
        // one import at a time: the next one waits for the answer to this one
        if (working?.isActive == true || waiting != null) return
        val flag = AtomicBoolean(false)
        stop = flag
        val shown = showProgress(flag)
        progress = shown
        working = host.viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { read(uri, name, size, flag, shown) }
            shown.dialog.dismiss()
            progress = null
            when (result) {
                is KodiImportResult.Ready -> confirm(result.pending)
                is KodiImportResult.Invalid -> problem(result.reason)
                is KodiImportResult.TooBig -> problem(context.getString(R.string.evlc_kodi_too_big, sizeText(result.limitBytes)))
                is KodiImportResult.NoSpace ->
                    problem(context.getString(R.string.evlc_kodi_no_space, sizeText(result.neededBytes), sizeText(result.availableBytes)))
                KodiImportResult.Cancelled -> toast(context.getString(R.string.evlc_kodi_stopped))
                is KodiImportResult.Failed -> problem(context.getString(R.string.evlc_kodi_failed, result.reason))
            }
        }
    }

    /** The user picked a file for Kodi, but its name does not end in .kodi */
    fun notAKodiFile() {
        if (!released) problem(context.getString(R.string.evlc_kodi_not_kodi_file))
    }

    /** Copies, checks and unpacks the file: the long part, on a background thread */
    private fun read(uri: Uri, name: String?, size: Long, flag: AtomicBoolean, shown: Progress): KodiImportResult {
        val control = object : KodiControl {
            override fun isCancelled(): Boolean = flag.get()

            override fun onProgress(phase: KodiPhase, done: Long, total: Long) {
                ui.post { update(shown, phase, done, total) }
            }
        }
        return try {
            val input = app.contentResolver.openInputStream(uri)
            if (input == null) {
                KodiImportResult.Failed("the file could not be opened")
            } else {
                val handler = KodiAddons.handler(app)
                val result = input.use { KodiImporter.fromStream(handler, it, size, KodiOrigin.Local(name), control) }
                if (result is KodiImportResult.Ready && flag.get()) {
                    // the screen went away while the last step ran
                    handler.discard(result.pending)
                    KodiImportResult.Cancelled
                } else {
                    result
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Could not read the file", e)
            KodiImportResult.Failed(e.javaClass.simpleName)
        } catch (e: SecurityException) {
            Log.w(TAG, "No access to the file", e)
            KodiImportResult.Failed("no access to the file")
        }
    }

    private fun showProgress(flag: AtomicBoolean): Progress {
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(24), dp(16), dp(24), dp(8))
        val text = TextView(context)
        text.text = context.getString(R.string.evlc_kodi_phase_copy)
        box.addView(text, wide())
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
        bar.isIndeterminate = true
        bar.max = 1000
        box.addView(bar, wide(dp(8)))
        val note = TextView(context)
        note.text = context.getString(R.string.evlc_kodi_keep_open)
        note.textSize = 12f
        box.addView(note, wide(dp(12)))
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.evlc_kodi_working_title)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> flag.set(true) }
            .create()
        dialog.show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        return Progress(dialog, text, bar)
    }

    private fun update(shown: Progress, phase: KodiPhase, done: Long, total: Long) {
        val step = context.getString(
            when (phase) {
                KodiPhase.COPYING -> R.string.evlc_kodi_phase_copy
                KodiPhase.CHECKING -> R.string.evlc_kodi_phase_check
                KodiPhase.UNPACKING -> R.string.evlc_kodi_phase_unpack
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
        text.append("\n\n").append(context.getString(R.string.evlc_kodi_trust))
        val title = if (candidates.size == 1) context.getString(R.string.evlc_kodi_confirm_one, candidates[0].manifest.name)
        else context.getString(R.string.evlc_kodi_confirm_many, candidates.size)
        var decided = false
        confirmDialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(text.toString())
            .setPositiveButton(R.string.evlc_addon_install_button) { _, _ ->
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
        working?.cancel()
        progress?.dialog?.dismiss()
        progress = null
        // dismissing the question discards what it asks about
        confirmDialog?.dismiss()
        confirmDialog = null
        waiting?.let { discard(it) }
        waiting = null
    }
}
