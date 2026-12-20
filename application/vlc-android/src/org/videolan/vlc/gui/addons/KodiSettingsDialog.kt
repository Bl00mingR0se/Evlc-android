package org.videolan.vlc.gui.addons

import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.tools.AppScope
import org.videolan.vlc.R
import org.videolan.vlc.addons.AddonColors
import org.videolan.vlc.addons.AddonManager
import org.videolan.vlc.addons.AddonTheme
import org.videolan.vlc.addons.AddonThemeResolver
import org.videolan.vlc.addons.kodi.KodiAddons
import org.videolan.vlc.addons.kodi.KodiRecord
import org.videolan.vlc.addons.kodi.KodiRow
import org.videolan.vlc.addons.kodi.KodiRowKind
import org.videolan.vlc.addons.kodi.KodiScreenItem
import org.videolan.vlc.addons.kodi.KodiSetProblem
import org.videolan.vlc.addons.kodi.KodiSetResult
import org.videolan.vlc.addons.kodi.KodiSettingValues
import org.videolan.vlc.addons.kodi.KodiSettingsParser
import org.videolan.vlc.addons.kodi.KodiSettingsResult
import org.videolan.vlc.addons.kodi.KodiSettingsScreen
import org.videolan.vlc.addons.kodi.KodiSettingsStore
import org.videolan.vlc.addons.kodi.KodiStrings
import org.videolan.vlc.addons.kodi.KodiThemeParser
import java.io.File
import java.util.Locale

private const val TAG = "VLC/KodiSettings"

/**
 * The window "Settings" of a Kodi add-on in More > Add-ons: the options that the add-on declares in its settings.xml, shown as
 * switches, choices, texts, numbers and sliders, grouped in the categories of the add-on, with the values that the user saved. A
 * change is checked by [KodiSettingValues] (a number must be a number in the range of the setting, a choice one of the choices) and
 * is saved at once in the data folder of the add-on (data/<id>/settings.xml, the file that Kodi's own add-ons use). Nothing of the
 * add-on is run: a button of the add-on is shown but cannot be used yet, and choices that the add-on works out with its own code are
 * typed as text.
 *
 * This is a screen of the add-on, so it is painted with the skin of the add-on when it has one (the colours that
 * [KodiThemeParser] finds in its skin files, checked by [AddonThemeResolver] so that text stays readable). What the skin does not
 * say comes from the skin of the app, and an add-on without a skin has the skin of the app.
 *
 * [host] is the fragment that shows the section, [onClosed] is called once when the window has gone away.
 */
internal class KodiSettingsDialog(
    private val host: Fragment,
    private val record: KodiRecord,
    private val onClosed: () -> Unit
) {
    private val context: Context = host.requireContext()
    private val app: Context = context.applicationContext

    /** The colours of the window: the ones of the app until the skin of the add-on is read */
    private var colors: AddonColors = AddonThemeResolver.resolve(context, null)

    private val root = LinearLayout(context)
    private val barScroll = HorizontalScrollView(context)
    private val bar = LinearLayout(context)
    private val scroll = ScrollView(context)
    private val list = LinearLayout(context)
    private val titleView = TextView(context)

    private var dialog: AlertDialog? = null

    /** The editor of one setting or the question that is open: at most one */
    private var question: AlertDialog? = null
    private var screen: KodiSettingsScreen? = null
    private var store: KodiSettingsStore? = null
    private var damaged = false

    /** Which category is shown: its place among all the categories of the add-on */
    private var selected = 0
    private var job: Job? = null

    /** The last save that was started: the next one waits for it, so an old value can never be written over a newer one */
    private var saving: Job? = null
    private var closed = false

    fun show() {
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(4), dp(16), dp(4))
        barScroll.isHorizontalScrollBarEnabled = false
        bar.orientation = LinearLayout.HORIZONTAL
        barScroll.addView(bar, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        list.orientation = LinearLayout.VERTICAL
        scroll.addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(barScroll, wide())
        // a long list scrolls inside the window, so the buttons stay in view
        root.addView(scroll, wide(dp(8)))

        titleView.text = string(R.string.evlc_kodi_settings_title, record.name)
        titleView.textSize = 18f
        titleView.setTypeface(titleView.typeface, Typeface.BOLD)
        titleView.setPadding(dp(24), dp(20), dp(24), dp(8))
        val shown = AlertDialog.Builder(context)
            .setCustomTitle(titleView)
            .setView(root)
            .setPositiveButton(R.string.evlc_kodi_details_close, null)
            .setNeutralButton(R.string.evlc_kodi_settings_reset_all, null)
            .create()
        shown.setOnDismissListener { close() }
        dialog = shown
        shown.show()
        // "Reset all" asks first, so it must not close the window by itself: its click is taken over after the window is shown
        shown.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener { askResetAll() }
        shown.getButton(DialogInterface.BUTTON_NEUTRAL)?.visibility = View.GONE
        paint()
        showMessage(string(R.string.evlc_kodi_settings_reading))
        load()
    }

    /** Closes the window, and what it asks or reads (the screen is going away, or the user closed it) */
    fun dismiss() {
        dialog?.dismiss()
        close()
    }

    private fun close() {
        if (closed) return
        closed = true
        job?.cancel()
        question?.dismiss()
        question = null
        onClosed()
    }

    // ---- reading -----------------------------------------------------------------------------------------------------------

    /** What was read from the files of the add-on */
    private class Loaded(
        val result: KodiSettingsResult,
        val screen: KodiSettingsScreen?,
        val store: KodiSettingsStore?,
        val damaged: Boolean,
        /** The colours of the window: the skin of the add-on over the skin of the app, or null when there is no skin of either */
        val skin: AddonTheme?
    )

    private fun load() {
        if (closed) return
        job = host.viewLifecycleOwner.lifecycleScope.launch {
            val loaded = try {
                withContext(Dispatchers.IO) { read { !isActive } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not read the settings of ${record.id}", e)
                null
            }
            if (closed) return@launch
            if (loaded == null) showMessage(string(R.string.evlc_kodi_settings_failed)) else fill(loaded)
        }
    }

    /** Reads the files of the add-on; not for the main thread. Null when they cannot be reached or [cancelled] says the window is gone. */
    private fun read(cancelled: () -> Boolean): Loaded? {
        val handler = KodiAddons.handler(app)
        val addon = handler.addonDir(record.id) ?: return null
        val data = handler.dataDirOf(record.id) ?: return null
        val own = KodiThemeParser.read(addon, cancelled)
        val pack = AddonManager.activeTheme(app)
        if (cancelled()) return null
        val skin = if (own.isEmpty && pack == null) null else AddonTheme((pack?.colors ?: emptyMap()) + own.colors)
        val result = KodiSettingsParser.load(addon)
        if (result !is KodiSettingsResult.Ok) return Loaded(result, null, null, false, skin)
        val strings = KodiStrings.load(addon, KodiStrings.codeOf(Locale.getDefault()))
        val file = KodiSettingsStore(File(data, KodiSettingsStore.FILE_NAME))
        val saved = file.load()
        if (cancelled()) return null
        return Loaded(result, KodiSettingsScreen(KodiSettingValues(result.schema, saved.values), strings), file, saved.damaged, skin)
    }

    private fun fill(loaded: Loaded) {
        // an add-on that has a skin shows its own screens in it: its colours replace the ones of the app, where they are readable
        colors = AddonThemeResolver.resolve(context, loaded.skin)
        paint()
        when (val result = loaded.result) {
            is KodiSettingsResult.Ok -> {
                screen = loaded.screen
                store = loaded.store
                damaged = loaded.damaged
                dialog?.getButton(DialogInterface.BUTTON_NEUTRAL)?.visibility = View.VISIBLE
                render()
            }
            KodiSettingsResult.None -> showMessage(string(R.string.evlc_kodi_settings_none))
            KodiSettingsResult.Legacy -> showMessage(string(R.string.evlc_kodi_settings_legacy))
            is KodiSettingsResult.Invalid -> showMessage(string(R.string.evlc_kodi_settings_invalid, result.reason))
        }
    }

    // ---- showing -----------------------------------------------------------------------------------------------------------

    /** Paints the window and its buttons with [colors] */
    private fun paint() {
        titleView.setTextColor(colors.text)
        val shown = dialog ?: return
        shown.window?.setBackgroundDrawable(windowBackground())
        paintButtons(shown)
    }

    private fun paintButtons(shown: AlertDialog) {
        for (which in intArrayOf(DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_NEUTRAL)) {
            shown.getButton(which)?.setTextColor(colors.primary)
        }
    }

    private fun showMessage(text: String) {
        bar.removeAllViews()
        barScroll.visibility = View.GONE
        list.removeAllViews()
        list.addView(label(text, 14f, colors.text, false), wide(dp(8)))
    }

    /** Draws the categories and the rows again, from what [screen] says now (the rules of the add-on may show or hide rows) */
    private fun render() {
        val current = screen ?: return
        val categories = current.categories()
        bar.removeAllViews()
        list.removeAllViews()
        if (categories.isEmpty()) {
            barScroll.visibility = View.GONE
            list.addView(label(string(R.string.evlc_kodi_settings_nothing), 14f, colors.text, false), wide(dp(8)))
            return
        }
        if (categories.none { it.index == selected }) selected = categories.first().index
        barScroll.visibility = if (categories.size > 1) View.VISIBLE else View.GONE
        for (category in categories) {
            val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            params.rightMargin = dp(8)
            bar.addView(categoryChip(category.title, category.index == selected) {
                selected = category.index
                render()
                scroll.scrollTo(0, 0)
            }, params)
        }
        if (damaged) list.addView(label(string(R.string.evlc_kodi_settings_damaged), 12f, colors.textSecondary, false), wide(dp(8)))
        for (item in current.items(selected)) {
            when (item) {
                is KodiScreenItem.Header -> list.addView(label(item.text.uppercase(Locale.getDefault()), 12f, colors.textSecondary, true), wide(dp(16)))
                is KodiScreenItem.Entry -> list.addView(rowView(item.row), wide(dp(8)))
            }
        }
    }

    /** Draws the list again and keeps the place in it */
    private fun refresh() {
        val place = scroll.scrollY
        render()
        scroll.post { scroll.scrollTo(0, place) }
    }

    /** Draws the list again once the touch that changed it is over: the view that was touched is not taken away while it is still being used */
    private fun refreshLater() {
        scroll.post { if (!closed) refresh() }
    }

    /** One category in the bar: a flat tab that is filled with the main colour while its category is shown */
    private fun categoryChip(title: String, isSelected: Boolean, onClick: () -> Unit): TextView {
        val chip = label(title, 14f, if (isSelected) colors.onPrimary else colors.text, isSelected)
        chip.gravity = Gravity.CENTER
        chip.minHeight = dp(40)
        chip.setPadding(dp(14), dp(8), dp(14), dp(8))
        chip.isSelected = isSelected
        chip.background = pressable(if (isSelected) colors.primary else colors.surface, dp(10), if (isSelected) colors.primary else colors.divider)
        chip.setOnClickListener { onClick() }
        return chip
    }

    private fun rowView(row: KodiRow): View {
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(14), dp(12), dp(14), dp(12))
        // a row that opens an editor, or flips a switch, answers a touch with a ripple; the others do not
        val touchable = row.enabled && row.kind != KodiRowKind.SLIDER && row.kind != KodiRowKind.ACTION
        box.background = if (touchable) pressable(colors.surface, dp(12), colors.divider) else rounded(colors.surface, dp(12), colors.divider)
        val head = LinearLayout(context)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        val texts = LinearLayout(context)
        texts.orientation = LinearLayout.VERTICAL
        texts.addView(label(row.title, 15f, colors.text, true), wide())
        if (row.help.isNotEmpty()) texts.addView(label(row.help, 12f, colors.textSecondary, false), wide(dp(2)))
        head.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        var toggle: SwitchCompat? = null
        if (row.kind == KodiRowKind.SWITCH) {
            val switch = switchFor(row)
            toggle = switch
            val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            params.leftMargin = dp(12)
            head.addView(switch, params)
        }
        box.addView(head, wide())
        when (row.kind) {
            KodiRowKind.SWITCH -> Unit
            KodiRowKind.ACTION -> box.addView(label(string(R.string.evlc_kodi_settings_action), 12f, colors.textSecondary, false), wide(dp(6)))
            KodiRowKind.SLIDER -> box.addView(sliderFor(row), wide(dp(6)))
            else -> box.addView(valueLine(row), wide(dp(6)))
        }
        if (!row.isDefault && row.kind != KodiRowKind.ACTION) {
            box.addView(resetLink(row), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        if (!row.enabled) box.alpha = 0.5f
        if (touchable) {
            if (toggle != null) {
                val target = toggle
                box.setOnClickListener { target.isChecked = !target.isChecked }
            } else {
                box.setOnClickListener { edit(row) }
            }
        }
        return box
    }

    private fun valueLine(row: KodiRow): TextView {
        val empty = row.shownValue.isEmpty()
        val text = if (empty) string(R.string.evlc_kodi_settings_not_set) else row.shownValue
        return label(text, 14f, if (empty) colors.textSecondary else colors.primary, false)
    }

    private fun switchFor(row: KodiRow): SwitchCompat {
        val switch = SwitchCompat(context)
        // the value is set before the listener is, so drawing the row does not count as a change
        switch.isChecked = row.value.trim().equals("true", ignoreCase = true)
        switch.isEnabled = row.enabled
        val on = intArrayOf(android.R.attr.state_checked)
        val off = intArrayOf()
        switch.thumbTintList = ColorStateList(arrayOf(on, off), intArrayOf(colors.primary, colors.textSecondary))
        switch.trackTintList = ColorStateList(arrayOf(on, off), intArrayOf(colors.primary, colors.textSecondary))
        switch.setOnCheckedChangeListener { _, checked -> change(row, if (checked) "true" else "false") }
        return switch
    }

    private fun sliderFor(row: KodiRow): View {
        val range = row.range ?: return valueLine(row)
        val holder = LinearLayout(context)
        holder.orientation = LinearLayout.VERTICAL
        val value = label(row.value, 14f, colors.primary, false)
        holder.addView(value, wide())
        val seek = SeekBar(context)
        seek.max = range.steps
        seek.progress = range.positionOf(row.value)
        seek.isEnabled = row.enabled
        seek.progressTintList = ColorStateList.valueOf(colors.primary)
        seek.thumbTintList = ColorStateList.valueOf(colors.primary)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                value.text = range.valueAt(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {}

            // the value is taken when the finger lets go, not at each step on the way
            override fun onStopTrackingTouch(seekBar: SeekBar) {
                change(row, range.valueAt(seekBar.progress))
            }
        })
        holder.addView(seek, wide(dp(4)))
        return holder
    }

    /** "Reset to default" under a setting that has a value of its own */
    private fun resetLink(row: KodiRow): TextView {
        val link = label(string(R.string.evlc_kodi_settings_reset), 13f, colors.primary, true)
        link.setPadding(0, dp(10), dp(16), dp(6))
        link.setOnClickListener { reset(row) }
        return link
    }

    // ---- changing ----------------------------------------------------------------------------------------------------------

    /** Takes a value from a switch, a slider or a list of choices; a refusal is told, and the row is drawn again as it is */
    private fun change(row: KodiRow, value: String) {
        if (closed) return
        when (val result = screen?.change(row.id, value)) {
            is KodiSetResult.Refused -> Toast.makeText(app, problemText(result.problem, row), Toast.LENGTH_LONG).show()
            else -> persist()
        }
        refreshLater()
    }

    private fun reset(row: KodiRow) {
        if (closed) return
        screen?.reset(row.id)
        persist()
        refreshLater()
    }

    private fun askResetAll() {
        val current = screen ?: return
        if (closed) return
        if (!current.hasChanges()) {
            Toast.makeText(app, string(R.string.evlc_kodi_settings_nothing_to_reset), Toast.LENGTH_SHORT).show()
            return
        }
        var shown: AlertDialog? = null
        val message = label(string(R.string.evlc_kodi_settings_reset_all_message, record.name), 14f, colors.text, false)
        message.setPadding(dp(24), dp(4), dp(24), dp(4))
        shown = openEditor(string(R.string.evlc_kodi_settings_reset_all_title), message, R.string.evlc_kodi_settings_reset_all, false) {
            current.resetAll()
            shown?.dismiss()
            persist()
            refresh()
        }
    }

    /** Writes the values to the file of the add-on, off the main thread; the writes follow each other in the order they were asked */
    private fun persist() {
        val file = store ?: return
        val snapshot = screen?.values?.stored() ?: return
        val before = saving
        saving = AppScope.launch(Dispatchers.IO) {
            before?.join()
            val done = try {
                file.save(snapshot)
            } catch (e: Exception) {
                Log.w(TAG, "Could not save the settings of ${record.id}", e)
                false
            }
            if (!done) withContext(Dispatchers.Main) { Toast.makeText(app, string(R.string.evlc_kodi_settings_not_saved), Toast.LENGTH_LONG).show() }
        }
    }

    // ---- editing one setting -----------------------------------------------------------------------------------------------

    private fun edit(row: KodiRow) {
        if (closed || !row.enabled) return
        when (row.kind) {
            KodiRowKind.CHOICE -> chooseOne(row)
            KodiRowKind.MULTI -> chooseMany(row)
            KodiRowKind.TEXT, KodiRowKind.NUMBER -> typeIn(row)
            else -> Unit
        }
    }

    /**
     * Opens a window of the add-on with [body] under [title]. With an [okLabel] there is a first button that runs [ok]; the window stays
     * open until [ok] closes it, so a value that is refused can be told in the window. The second button is "Cancel".
     */
    private fun openEditor(title: String, body: View, okLabel: Int?, keyboard: Boolean, ok: () -> Unit = {}): AlertDialog {
        question?.dismiss()
        val heading = label(title, 16f, colors.text, true)
        heading.setPadding(dp(24), dp(20), dp(24), dp(8))
        val builder = AlertDialog.Builder(context).setCustomTitle(heading).setView(body)
        if (okLabel != null) builder.setPositiveButton(okLabel, null)
        builder.setNegativeButton(android.R.string.cancel, null)
        val shown = builder.create()
        shown.setOnDismissListener { if (question === shown) question = null }
        question = shown
        val keys = if (keyboard) WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE else 0
        shown.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or keys)
        shown.show()
        shown.window?.setBackgroundDrawable(windowBackground())
        paintButtons(shown)
        // the button is taken over after the window is shown, so that a refused value keeps the window open
        if (okLabel != null) shown.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener { ok() }
        return shown
    }

    private fun typeIn(row: KodiRow) {
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(20), dp(4), dp(20), dp(4))
        val field = EditText(context)
        field.setText(row.value)
        field.setSelection(field.text.length)
        field.setTextColor(colors.text)
        field.setHintTextColor(colors.textSecondary)
        field.backgroundTintList = ColorStateList.valueOf(colors.primary)
        field.inputType = inputTypeOf(row)
        box.addView(field, wide())
        rangeLine(row)?.let { box.addView(label(it, 12f, colors.textSecondary, false), wide(dp(4))) }
        val problem = label("", 12f, errorColor(), false)
        problem.visibility = View.GONE
        box.addView(problem, wide(dp(4)))
        var shown: AlertDialog? = null
        shown = openEditor(row.title, box, android.R.string.ok, true) {
            when (val result = screen?.change(row.id, field.text.toString())) {
                is KodiSetResult.Refused -> {
                    problem.text = problemText(result.problem, row)
                    problem.visibility = View.VISIBLE
                }
                else -> {
                    shown?.dismiss()
                    persist()
                    refresh()
                }
            }
        }
        field.requestFocus()
    }

    private fun inputTypeOf(row: KodiRow): Int {
        if (row.masked) return InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        if (row.kind != KodiRowKind.NUMBER) return InputType.TYPE_CLASS_TEXT
        var type = InputType.TYPE_CLASS_NUMBER
        val range = row.range
        // a minus sign is offered unless the setting cannot go below zero
        val lowest = range?.minimum
        if (lowest == null || lowest.signum() < 0) type = type or InputType.TYPE_NUMBER_FLAG_SIGNED
        if (range != null && !range.integer) type = type or InputType.TYPE_NUMBER_FLAG_DECIMAL
        return type
    }

    /** "From 1 to 50", "At least 1", "At most 50", or null when the setting has no range */
    private fun rangeLine(row: KodiRow): String? {
        val range = row.range ?: return null
        val low = range.minimum?.stripTrailingZeros()?.toPlainString()
        val high = range.maximum?.stripTrailingZeros()?.toPlainString()
        return when {
            low != null && high != null -> string(R.string.evlc_kodi_settings_range, low, high)
            low != null -> string(R.string.evlc_kodi_settings_at_least, low)
            high != null -> string(R.string.evlc_kodi_settings_at_most, high)
            else -> null
        }
    }

    private fun chooseOne(row: KodiRow) {
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(12), dp(4), dp(12), dp(4))
        var shown: AlertDialog? = null
        for (choice in row.choices) {
            val item = RadioButton(context)
            item.text = choice.text
            item.setTextColor(colors.text)
            item.buttonTintList = ColorStateList.valueOf(colors.primary)
            item.isChecked = sameChoice(choice.value, row.value)
            item.setPadding(dp(8), dp(8), dp(8), dp(8))
            item.setOnClickListener {
                shown?.dismiss()
                change(row, choice.value)
            }
            box.addView(item, wide())
        }
        val scrolling = ScrollView(context)
        scrolling.addView(box, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        shown = openEditor(row.title, scrolling, null, false)
    }

    /** Two values of a choice are the same when they are the same text, or the same whole number */
    private fun sameChoice(a: String, b: String): Boolean {
        if (a == b) return true
        val x = a.trim().toLongOrNull() ?: return false
        return x == b.trim().toLongOrNull()
    }

    private fun chooseMany(row: KodiRow) {
        val current = screen ?: return
        val ticked = current.selectedOf(row.id).toMutableSet()
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(12), dp(4), dp(12), dp(4))
        for (choice in row.choices) {
            val item = CheckBox(context)
            item.text = choice.text
            item.setTextColor(colors.text)
            item.buttonTintList = ColorStateList.valueOf(colors.primary)
            item.isChecked = choice.value in ticked
            item.setPadding(dp(8), dp(8), dp(8), dp(8))
            item.setOnCheckedChangeListener { _, on -> if (on) ticked.add(choice.value) else ticked.remove(choice.value) }
            box.addView(item, wide())
        }
        val problem = label("", 12f, errorColor(), false)
        problem.visibility = View.GONE
        box.addView(problem, wide(dp(4)))
        val scrolling = ScrollView(context)
        scrolling.addView(box, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        var shown: AlertDialog? = null
        shown = openEditor(row.title, scrolling, android.R.string.ok, false) {
            when (val result = current.change(row.id, current.joinSelected(row.id, ticked))) {
                is KodiSetResult.Refused -> {
                    problem.text = problemText(result.problem, row)
                    problem.visibility = View.VISIBLE
                }
                else -> {
                    shown?.dismiss()
                    persist()
                    refresh()
                }
            }
        }
    }

    private fun problemText(problem: KodiSetProblem, row: KodiRow?): String {
        val range = row?.range
        return when (problem) {
            KodiSetProblem.NOT_A_SETTING -> string(R.string.evlc_kodi_settings_problem_unknown)
            KodiSetProblem.ACTION -> string(R.string.evlc_kodi_settings_problem_action)
            KodiSetProblem.NOT_TRUE_OR_FALSE -> string(R.string.evlc_kodi_settings_problem_boolean)
            KodiSetProblem.NOT_A_NUMBER -> string(R.string.evlc_kodi_settings_problem_number)
            KodiSetProblem.TOO_SMALL -> string(R.string.evlc_kodi_settings_problem_small, range?.minimum?.stripTrailingZeros()?.toPlainString() ?: "")
            KodiSetProblem.TOO_BIG -> string(R.string.evlc_kodi_settings_problem_big, range?.maximum?.stripTrailingZeros()?.toPlainString() ?: "")
            KodiSetProblem.NOT_A_CHOICE -> string(R.string.evlc_kodi_settings_problem_choice)
            KodiSetProblem.EMPTY -> string(R.string.evlc_kodi_settings_problem_empty)
            KodiSetProblem.TOO_LONG -> string(R.string.evlc_kodi_settings_problem_long)
            KodiSetProblem.BAD_CHARACTERS -> string(R.string.evlc_kodi_settings_problem_characters)
        }
    }

    // ---- small helpers -----------------------------------------------------------------------------------------------------

    private fun string(id: Int) = context.getString(id)

    private fun string(id: Int, vararg args: Any) = context.getString(id, *args)

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun withAlpha(color: Int, alpha: Int) = (color and 0x00FFFFFF) or (alpha shl 24)

    /** A red that can be read on the background of the window */
    private fun errorColor(): Int = if (AddonThemeResolver.luminance(colors.background) > 0.4) 0xFFB3261E.toInt() else 0xFFF2B8B5.toInt()

    private fun label(text: String, size: Float, color: Int, bold: Boolean): TextView {
        val view = TextView(context)
        view.text = text
        view.textSize = size
        view.setTextColor(color)
        if (bold) view.setTypeface(view.typeface, Typeface.BOLD)
        return view
    }

    private fun wide(topMargin: Int = 0): LinearLayout.LayoutParams {
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        params.topMargin = topMargin
        return params
    }

    /** A rounded shape of one colour; [stroke] is the colour of a thin line around it, or [NO_STROKE] */
    private fun rounded(fill: Int, radius: Int, stroke: Int): GradientDrawable {
        val shape = GradientDrawable()
        shape.shape = GradientDrawable.RECTANGLE
        shape.cornerRadius = radius.toFloat()
        shape.setColor(fill)
        if (stroke != NO_STROKE) shape.setStroke(dp(1), stroke)
        return shape
    }

    /** The same shape, with a ripple of the main colour that follows its corners when it is touched */
    private fun pressable(fill: Int, radius: Int, stroke: Int): Drawable =
        RippleDrawable(ColorStateList.valueOf(withAlpha(colors.primary, 0x33)), rounded(fill, radius, stroke), null)

    /** The background of a window: a rounded shape with the space around it that the windows of the app have */
    private fun windowBackground(): Drawable = InsetDrawable(rounded(colors.background, dp(16), NO_STROKE), dp(16))

    private companion object {
        const val NO_STROKE = 0
    }
}
