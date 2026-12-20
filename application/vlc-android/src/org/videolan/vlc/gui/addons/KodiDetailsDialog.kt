package org.videolan.vlc.gui.addons

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.format.Formatter
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.vlc.R
import org.videolan.vlc.addons.kodi.KodiAddons
import org.videolan.vlc.addons.kodi.KodiColor
import org.videolan.vlc.addons.kodi.KodiDetails
import org.videolan.vlc.addons.kodi.KodiLanguageInfo
import org.videolan.vlc.addons.kodi.KodiRecord
import org.videolan.vlc.addons.kodi.KodiSettingsInfo
import org.videolan.vlc.addons.kodi.KodiStorage
import org.videolan.vlc.addons.kodi.KodiStrings
import org.videolan.vlc.addons.kodi.KodiTheme
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "VLC/KodiDetails"

/** The colours of a skin that the window shows, in this order, with the name of each */
private val COLOR_NAMES = listOf(
    KodiTheme.BACKGROUND to R.string.evlc_kodi_details_color_background,
    KodiTheme.SURFACE to R.string.evlc_kodi_details_color_surface,
    KodiTheme.PRIMARY to R.string.evlc_kodi_details_color_primary,
    KodiTheme.TEXT to R.string.evlc_kodi_details_color_text,
    KodiTheme.TEXT_SECONDARY to R.string.evlc_kodi_details_color_text_secondary,
    KodiTheme.DIVIDER to R.string.evlc_kodi_details_color_divider
)

/**
 * The window "Details" of a Kodi add-on in More > Add-ons: the languages it has, what its settings are, the colours of its skin, and
 * how much room it takes (the add-on itself, and what it saved), with two buttons that tidy up what the add-on saved: "Clear saved
 * data" and "Reset settings", each after a question. Everything shown is read from the files of the add-on ([KodiDetails]); nothing
 * of the add-on is run. The window is painted like the other windows of the app: only the little squares show the colours of the
 * add-on.
 *
 * [host] is the fragment that shows the section, [onClosed] is called once when the window has gone away.
 */
internal class KodiDetailsDialog(
    private val host: Fragment,
    private val record: KodiRecord,
    private val onClosed: () -> Unit
) {
    private val context: Context = host.requireContext()
    private val app: Context = context.applicationContext
    private val builder = AlertDialog.Builder(context)

    /** The context of the window: only its theme is used, to learn what colour text has on the background of a window */
    private val themed: Context = builder.context
    private val content = LinearLayout(context)
    private val primary = themeColor(android.R.attr.textColorPrimary)
    private val secondary = themeColor(android.R.attr.textColorSecondary)

    private var dialog: AlertDialog? = null
    private var question: AlertDialog? = null
    private var job: Job? = null

    /** Stops the read that runs (each read has its own, so that an old one cannot show what it found over a newer one) */
    private var flag = AtomicBoolean(false)
    private var closed = false

    /** True while the saved data is being deleted */
    private var busy = false

    fun show() {
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(24), dp(8), dp(24), dp(8))
        val scroll = ScrollView(context)
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val shown = builder
            .setTitle(string(R.string.evlc_kodi_details_title, record.name))
            .setView(scroll)
            .setPositiveButton(R.string.evlc_kodi_details_close, null)
            .create()
        shown.setOnDismissListener { close() }
        dialog = shown
        shown.show()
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
        flag.set(true)
        job?.cancel()
        question?.dismiss()
        question = null
        onClosed()
    }

    // ---- reading -----------------------------------------------------------------------------------------------------------

    private fun load() {
        if (closed) return
        flag.set(true)
        val mine = AtomicBoolean(false)
        flag = mine
        job?.cancel()
        content.removeAllViews()
        content.addView(note(string(R.string.evlc_kodi_details_reading)), wide())
        job = host.viewLifecycleOwner.lifecycleScope.launch {
            val details = try {
                withContext(Dispatchers.IO) { read(mine) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not read the details of ${record.id}", e)
                null
            }
            if (closed || mine.get()) return@launch
            if (details == null) showFailed() else fill(details)
        }
    }

    private fun read(stop: AtomicBoolean): KodiDetails? {
        val handler = KodiAddons.handler(app)
        val addon = handler.addonDir(record.id) ?: return null
        val data = handler.dataDirOf(record.id) ?: return null
        return KodiDetails.read(addon, data, KodiStrings.codeOf(Locale.getDefault())) { stop.get() }
    }

    private fun showFailed() {
        content.removeAllViews()
        content.addView(line(string(R.string.evlc_kodi_details_failed)), wide())
    }

    // ---- showing -----------------------------------------------------------------------------------------------------------

    private fun fill(details: KodiDetails) {
        content.removeAllViews()
        languages(details.languages)
        settings(details)
        look(details.theme)
        storage(details)
        buttons(details)
    }

    private fun section(title: Int, first: Boolean = false) {
        content.addView(label(string(title), 15f, primary, true), wide(if (first) 0 else dp(16)))
    }

    private fun languages(info: KodiLanguageInfo) {
        section(R.string.evlc_kodi_details_languages, true)
        if (info.available.isEmpty()) {
            content.addView(line(string(R.string.evlc_kodi_details_languages_none)), wide(dp(4)))
            return
        }
        content.addView(line(string(R.string.evlc_kodi_details_languages_list, info.available.joinToString(", "))), wide(dp(4)))
        val used = info.used ?: return
        content.addView(line(string(R.string.evlc_kodi_details_languages_shown, languageName(used))), wide(dp(4)))
        content.addView(line(string(R.string.evlc_kodi_details_languages_texts, info.texts)), wide(dp(4)))
    }

    private fun settings(details: KodiDetails) {
        section(R.string.evlc_kodi_details_settings)
        when (val info = details.settings) {
            KodiSettingsInfo.None -> content.addView(line(string(R.string.evlc_kodi_details_settings_none)), wide(dp(4)))
            KodiSettingsInfo.Legacy -> content.addView(line(string(R.string.evlc_kodi_details_settings_legacy)), wide(dp(4)))
            is KodiSettingsInfo.Invalid -> content.addView(line(string(R.string.evlc_kodi_details_settings_invalid, info.reason)), wide(dp(4)))
            is KodiSettingsInfo.Present -> {
                content.addView(line(string(R.string.evlc_kodi_details_settings_count, info.settings)), wide(dp(4)))
                content.addView(line(string(R.string.evlc_kodi_details_settings_categories, info.categories)), wide(dp(4)))
                if (info.skipped > 0) content.addView(note(string(R.string.evlc_kodi_details_settings_skipped, info.skipped)), wide(dp(4)))
            }
        }
        if (details.settings is KodiSettingsInfo.Present || details.saved > 0) {
            content.addView(line(string(R.string.evlc_kodi_details_settings_saved, details.saved)), wide(dp(4)))
        }
    }

    private fun look(theme: KodiTheme) {
        section(R.string.evlc_kodi_details_look)
        if (theme.isEmpty) {
            content.addView(line(string(R.string.evlc_kodi_details_look_none)), wide(dp(4)))
            return
        }
        when (theme.dark) {
            true -> content.addView(line(string(R.string.evlc_kodi_details_look_dark)), wide(dp(4)))
            false -> content.addView(line(string(R.string.evlc_kodi_details_look_light)), wide(dp(4)))
            null -> Unit
        }
        for ((key, name) in COLOR_NAMES) {
            val color = theme.colors[key] ?: continue
            content.addView(colorRow(color, string(name), KodiColor.format(color)), wide(dp(6)))
        }
        content.addView(note(string(R.string.evlc_kodi_details_look_files, theme.files)), wide(dp(6)))
        if (theme.skipped > 0) content.addView(note(string(R.string.evlc_kodi_details_look_skipped, theme.skipped)), wide(dp(2)))
        content.addView(note(string(R.string.evlc_kodi_details_look_note)), wide(dp(2)))
    }

    private fun storage(details: KodiDetails) {
        section(R.string.evlc_kodi_details_storage)
        content.addView(line(usageLine(R.string.evlc_kodi_details_storage_files, details.files)), wide(dp(4)))
        content.addView(line(usageLine(R.string.evlc_kodi_details_storage_data, details.data)), wide(dp(4)))
        val gigabytes = (KodiStorage.MAX_DATA_BYTES_PER_ADDON shr 30).toInt()
        content.addView(note(string(R.string.evlc_kodi_details_storage_room, gigabytes)), wide(dp(4)))
    }

    private fun usageLine(id: Int, usage: KodiStorage.Usage): String {
        val count = usage.files.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val files = context.resources.getQuantityString(R.plurals.evlc_kodi_details_file_count, count, count)
        val text = string(id, sizeText(usage.bytes), files)
        return if (usage.complete) text else string(R.string.evlc_kodi_details_storage_partly, text)
    }

    private fun buttons(details: KodiDetails) {
        val clear = button(string(R.string.evlc_kodi_details_clear)) { askClear(details) }
        clear.isEnabled = details.canClear && !busy
        content.addView(clear, wide(dp(16)))
        val reset = button(string(R.string.evlc_kodi_details_reset)) { askReset() }
        reset.isEnabled = details.canReset && !busy
        content.addView(reset, wide(dp(4)))
    }

    // ---- tidying up --------------------------------------------------------------------------------------------------------

    private fun askClear(details: KodiDetails) {
        ask(
            R.string.evlc_kodi_details_clear_title,
            string(R.string.evlc_kodi_details_clear_message, record.name, sizeText(details.data.bytes)),
            R.string.evlc_kodi_details_clear,
            clear = true
        )
    }

    private fun askReset() {
        ask(
            R.string.evlc_kodi_details_reset_title,
            string(R.string.evlc_kodi_details_reset_message, record.name),
            R.string.evlc_kodi_details_reset,
            clear = false
        )
    }

    private fun ask(title: Int, message: String, action: Int, clear: Boolean) {
        if (closed || busy) return
        question?.dismiss()
        val asked = AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(action) { _, _ -> tidy(clear) }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        asked.setOnDismissListener { if (question === asked) question = null }
        question = asked
        asked.show()
    }

    /** Deletes the saved data ([clear]) or only the saved settings, off the main thread (a big add-on has many files) */
    private fun tidy(clear: Boolean) {
        if (closed || busy) return
        busy = true
        job = host.viewLifecycleOwner.lifecycleScope.launch {
            val all = try {
                withContext(Dispatchers.IO) {
                    val data = KodiAddons.handler(app).dataDirOf(record.id)
                    when {
                        data == null -> true
                        clear -> KodiDetails.clearSaved(data)
                        else -> KodiDetails.resetSettings(data)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not tidy up the saved data of ${record.id}", e)
                false
            }
            busy = false
            val done = if (clear) R.string.evlc_kodi_details_cleared else R.string.evlc_kodi_details_was_reset
            Toast.makeText(app, string(if (all) done else R.string.evlc_kodi_details_not_all), Toast.LENGTH_LONG).show()
            load()
        }
    }

    // ---- small helpers -----------------------------------------------------------------------------------------------------

    private fun string(id: Int) = context.getString(id)

    private fun string(id: Int, vararg args: Any) = context.getString(id, *args)

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun sizeText(bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

    /** The colour that a window gives to text of the kind [attr] (the main text, or the dimmer one) */
    private fun themeColor(attr: Int): Int {
        val value = TypedValue()
        if (!themed.theme.resolveAttribute(attr, value, true)) return Color.GRAY
        if (value.resourceId != 0) ContextCompat.getColorStateList(themed, value.resourceId)?.let { return it.defaultColor }
        return value.data
    }

    private fun label(text: String, size: Float, color: Int, bold: Boolean): TextView {
        val view = TextView(context)
        view.text = text
        view.textSize = size
        view.setTextColor(color)
        if (bold) view.setTypeface(view.typeface, android.graphics.Typeface.BOLD)
        return view
    }

    private fun line(text: String) = label(text, 14f, primary, false)

    private fun note(text: String) = label(text, 12f, secondary, false)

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

    /** A little square in the colour of the add-on, and its name and value next to it */
    private fun colorRow(color: Int, name: String, hex: String): View {
        val row = LinearLayout(context)
        row.orientation = LinearLayout.HORIZONTAL
        row.setGravity(Gravity.CENTER_VERTICAL)
        val shape = GradientDrawable()
        shape.setShape(GradientDrawable.RECTANGLE)
        shape.setCornerRadius(dp(4).toFloat())
        shape.setColor(color)
        shape.setStroke(dp(1), secondary)
        val swatch = View(context)
        swatch.background = shape
        swatch.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        row.addView(swatch, LinearLayout.LayoutParams(dp(28), dp(28)))
        val text = label("$name  $hex", 14f, primary, false)
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        params.leftMargin = dp(12)
        row.addView(text, params)
        return row
    }

    /** "Italian (Italy) (it_it)" for the code of Kodi's folder name; the code alone when Android knows no name for it */
    private fun languageName(code: String): String {
        val name = Locale.forLanguageTag(code.substringBefore('@').replace('_', '-')).getDisplayName(Locale.getDefault())
        return if (name.isBlank() || name.equals(code, ignoreCase = true)) code else "$name ($code)"
    }
}
