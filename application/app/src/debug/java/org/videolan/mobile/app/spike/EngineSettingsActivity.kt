package org.videolan.mobile.app.spike

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import org.videolan.vlc.addons.kodi.KodiAddons
import org.videolan.vlc.addons.kodi.KodiEngineRequest
import org.videolan.vlc.addons.kodi.KodiRow
import org.videolan.vlc.addons.kodi.KodiRowKind
import org.videolan.vlc.addons.kodi.KodiScreenItem
import org.videolan.vlc.addons.kodi.KodiSetResult
import org.videolan.vlc.addons.kodi.KodiSettingValues
import org.videolan.vlc.addons.kodi.KodiSettingsParser
import org.videolan.vlc.addons.kodi.KodiSettingsResult
import org.videolan.vlc.addons.kodi.KodiSettingsScreen
import org.videolan.vlc.addons.kodi.KodiSettingsStore
import org.videolan.vlc.addons.kodi.KodiStrings
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

/**
 * EVLC: add-on engine test (branch py-spike). The settings of an imported Kodi add-on in a plain list, and two things that the settings
 * window of EVLC does not do: a setting can be set by its id (the ones the add-on keeps for itself, such as a token, are never shown in a
 * list), and an action of the add-on (RunPlugin) runs in the engine. The values are the same files that the settings window reads.
 */
class EngineSettingsActivity : Activity() {
    companion object {
        const val EXTRA_ADDON = "addon"
    }

    private class Loaded(val note: String?, val values: KodiSettingValues?, val screen: KodiSettingsScreen?, val store: KodiSettingsStore?, val dataDir: File?)
    private class Line(val text: String, val row: KodiRow?)

    private val ui = Handler(Looper.getMainLooper())
    private var addonId = ""
    private var loaded: Loaded? = null
    private var lines: List<Line> = emptyList()
    private lateinit var heading: TextView
    private lateinit var list: ListView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        addonId = intent.getStringExtra(EXTRA_ADDON) ?: ""
        val page = SpikeUi.page(this)
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.addView(SpikeUi.button(this, "Set a value by its id") { setById() })
        bar.addView(SpikeUi.button(this, "Reload") { load() })
        page.addView(bar)
        heading = TextView(this)
        page.addView(heading)
        list = ListView(this)
        list.setOnItemClickListener { _, _, position, _ -> lines.getOrNull(position)?.row?.let { onRow(it) } }
        page.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(page)
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun load() {
        val app = applicationContext
        val id = addonId
        thread(name = "evlc-settings-load", isDaemon = true) {
            val result = try {
                read(app, id)
            } catch (e: Exception) {
                Loaded("Could not read the settings: $e", null, null, null, null)
            }
            ui.post { if (!isFinishing) show(result) }
        }
    }

    private fun read(app: Context, id: String): Loaded {
        val handler = KodiAddons.handler(app)
        val addon = handler.addonDir(id) ?: return Loaded("There is no add-on with the id \"$id\".", null, null, null, null)
        val data = handler.dataDirOf(id) ?: return Loaded("There is no data folder for \"$id\".", null, null, null, null)
        val store = KodiSettingsStore(File(data, KodiSettingsStore.FILE_NAME))
        val saved = store.load()
        return when (val parsed = KodiSettingsParser.load(addon)) {
            is KodiSettingsResult.Ok -> {
                val strings = KodiStrings.load(addon, KodiStrings.codeOf(Locale.getDefault()))
                val values = KodiSettingValues(parsed.schema, saved.values)
                Loaded(null, values, KodiSettingsScreen(values, strings), store, data)
            }
            is KodiSettingsResult.None -> Loaded("The add-on has no settings file.", null, null, store, data)
            is KodiSettingsResult.Legacy -> Loaded("The add-on has settings in the old format of Kodi 17 and before: not read yet.", null, null, store, data)
            is KodiSettingsResult.Invalid -> Loaded("The settings file of the add-on is not valid: " + parsed.reason, null, null, store, data)
        }
    }

    private fun show(l: Loaded) {
        loaded = l
        val made = ArrayList<Line>()
        val screen = l.screen
        if (screen != null) {
            for (category in screen.categories()) {
                made.add(Line("== " + category.title, null))
                for (item in screen.items(category.index)) {
                    when (item) {
                        is KodiScreenItem.Header -> made.add(Line("-- " + item.text, null))
                        is KodiScreenItem.Entry -> {
                            val row = item.row
                            val value = if (row.kind == KodiRowKind.ACTION) "[tap to run]" else row.shownValue
                            made.add(Line(row.title + ": " + value + (if (!row.enabled) "   (switched off)" else ""), row))
                        }
                    }
                }
            }
        }
        // what is kept in the file but not on the list (the add-on's own: tokens, times): the id and the length, never the value
        val stored = l.store?.load()?.values ?: emptyMap()
        val shownIds = made.mapNotNull { it.row?.id }.toSet()
        val hidden = stored.keys.filter { it !in shownIds }.sorted()
        if (hidden.isNotEmpty()) {
            made.add(Line("== Kept by the add-on itself (not shown in EVLC's settings window)", null))
            for (key in hidden) made.add(Line(key + ": " + (if (stored.getValue(key).isEmpty()) "(empty)" else stored.getValue(key).length.toString() + " characters"), null))
        }
        heading.text = addonId + (if (l.note != null) "\n" + l.note else "") + "\nTap a setting to change it."
        lines = made
        list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, made.map { it.text })
    }

    private fun onRow(row: KodiRow) {
        val l = loaded ?: return
        val values = l.values ?: return
        if (!row.enabled) {
            Toast.makeText(this, "This setting is switched off by another one.", Toast.LENGTH_SHORT).show()
            return
        }
        when (row.kind) {
            KodiRowKind.SWITCH -> change(l, row.id, if (values.get(row.id) == "true") "false" else "true")
            KodiRowKind.CHOICE -> {
                val labels = row.choices.map { it.text }.toTypedArray()
                AlertDialog.Builder(this).setTitle(row.title).setItems(labels) { _, which -> change(l, row.id, row.choices[which].value) }.show()
            }
            KodiRowKind.TEXT, KodiRowKind.NUMBER, KodiRowKind.SLIDER -> {
                val input = EditText(this)
                input.setText(values.get(row.id))
                input.inputType = if (row.masked) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
                AlertDialog.Builder(this).setTitle(row.title).setView(input)
                    .setPositiveButton("OK") { _, _ -> change(l, row.id, input.text.toString()) }
                    .setNegativeButton("Cancel", null).show()
            }
            KodiRowKind.ACTION -> runAction(l, row)
            else -> Toast.makeText(this, "Change this one in the settings window of EVLC (the add-ons screen).", Toast.LENGTH_LONG).show()
        }
    }

    private fun change(l: Loaded, id: String, value: String) {
        val values = l.values ?: return
        val store = l.store ?: return
        when (val r = values.set(id, value)) {
            is KodiSetResult.Ok -> {
                val ok = store.save(values.stored())
                if (!ok) Toast.makeText(this, "The settings file could not be written.", Toast.LENGTH_LONG).show()
                load()
            }
            is KodiSetResult.Refused -> Toast.makeText(this, "Not accepted: " + r.problem.name, Toast.LENGTH_LONG).show()
        }
    }

    /** An action of the add-on: only RunPlugin of the add-on's own address runs (in the engine); the rest is shown and not run. */
    private fun runAction(l: Loaded, row: KodiRow) {
        val action = l.values?.schema?.get(row.id)?.action ?: ""
        val match = Regex("^RunPlugin\\((.+)\\)$", RegexOption.IGNORE_CASE).find(action.trim())
        val url = match?.groupValues?.get(1)?.trim()?.trim('"', '\'') ?: ""
        if (!url.startsWith("plugin://$addonId/")) {
            Toast.makeText(this, "Not supported yet: $action", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this).setTitle(row.title).setMessage("Run this in the engine?\n$url")
            .setPositiveButton("Run") { _, _ ->
                startActivity(Intent(this, EngineBrowserActivity::class.java)
                    .putExtra(EngineBrowserActivity.EXTRA_ADDON, addonId)
                    .putExtra(EngineBrowserActivity.EXTRA_URL, url)
                    .putExtra(EngineBrowserActivity.EXTRA_HANDLE, -1))
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** Sets one value by its id, also for the ones that are not on the list (a Real-Debrid token, say: realdebrid.token). */
    private fun setById() {
        val dataDir = loaded?.dataDir
        if (dataDir == null) {
            Toast.makeText(this, "Wait for the settings to load.", Toast.LENGTH_SHORT).show()
            return
        }
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(48, 16, 48, 0)
        val key = EditText(this)
        key.hint = "id, for example realdebrid.token"
        key.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        val value = EditText(this)
        value.hint = "value (it is not shown again)"
        value.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        box.addView(key)
        box.addView(value)
        AlertDialog.Builder(this).setTitle("Set a value by its id").setView(box)
            .setPositiveButton("Save") { _, _ ->
                val saved = KodiEngineRequest.saveSetting(dataDir, key.text.toString().trim(), value.text.toString().trim())
                Toast.makeText(this, if (saved) "Saved." else "Not saved (check the id and the value).", Toast.LENGTH_LONG).show()
                load()
            }
            .setNegativeButton("Cancel", null).show()
    }
}
