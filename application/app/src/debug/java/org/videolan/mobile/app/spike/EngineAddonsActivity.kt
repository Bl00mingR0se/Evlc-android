package org.videolan.mobile.app.spike

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import org.videolan.vlc.addons.kodi.KodiAddons
import org.videolan.vlc.addons.kodi.KodiEngineRequest
import org.videolan.vlc.addons.kodi.KodiRecord
import kotlin.concurrent.thread

/**
 * EVLC: add-on engine test (branch py-spike). The Kodi add-ons that were imported into EVLC, and what the engine can do with each one: a
 * plugin that is ready (it and what it needs are imported and turned on) runs in the engine, and the settings of every add-on can be
 * changed. The engine gets the files of an add-on when the add-on runs (see EngineBrowserActivity), nothing is sent before.
 */
class EngineAddonsActivity : Activity() {
    private class Row(val record: KodiRecord, val ready: Boolean, val text: String)

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var client: EngineClient
    private lateinit var info: TextView
    private lateinit var list: ListView
    private var rows: List<Row> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        client = EngineClient(this) { }
        val page = SpikeUi.page(this)
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.addView(SpikeUi.button(this, "Refresh") { refresh() })
        bar.addView(SpikeUi.button(this, "Clear the engine's copies") { clearEngine() })
        page.addView(bar)
        info = TextView(this)
        page.addView(info)
        list = ListView(this)
        list.setOnItemClickListener { _, _, position, _ -> rows.getOrNull(position)?.let { onItem(it) } }
        page.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(page)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        client.close()
        super.onDestroy()
    }

    // the index of the add-ons is read from disk: not on the main thread
    private fun refresh() {
        val app = applicationContext
        thread(name = "evlc-addons-list", isDaemon = true) {
            val on = KodiAddons.isOn(app)
            val records = try {
                KodiAddons.handler(app).list()
            } catch (e: Exception) {
                emptyList()
            }
            val made = records.sortedWith(compareBy({ !it.isPlugin }, { it.name.lowercase() })).map { r ->
                if (r.isPlugin) {
                    val plan = KodiEngineRequest.plan(records, r.id)
                    val ready = r.enabled && plan.ready
                    val state = if (!r.enabled) "turned off" else if (plan.ready) "ready" else "NOT ready: " + plan.problems()
                    Row(r, ready, "[plugin] " + r.name + " " + r.version + "\n" + r.id + "  -  " + state)
                } else {
                    Row(r, false, "[module] " + r.name + " " + r.version + "\n" + r.id + (if (r.enabled) "" else "  -  turned off"))
                }
            }
            ui.post { if (!isFinishing) show(on, made) }
        }
    }

    private fun show(on: Boolean, made: List<Row>) {
        rows = made
        val plugins = made.count { it.record.isPlugin }
        info.text = (if (!on) "Kodi add-ons are switched OFF in EVLC (\"Use Kodi add-ons\" in the add-ons screen): nothing can run.\n" else "") +
            plugins + " plugins and " + (made.size - plugins) + " modules imported." +
            (if (made.isEmpty()) "\nImport an add-on and the modules it needs in EVLC first (the add-ons screen), then come back here." else "\nTap an add-on.")
        list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, made.map { it.text })
    }

    private fun onItem(row: Row) {
        val labels = ArrayList<String>()
        if (row.record.isPlugin) labels.add("Run it in the engine")
        labels.add("Settings")
        AlertDialog.Builder(this).setTitle(row.record.name).setItems(labels.toTypedArray()) { _, which ->
            if (labels[which].startsWith("Run")) {
                if (!row.ready) {
                    Toast.makeText(this, row.text.substringAfter("  -  "), Toast.LENGTH_LONG).show()
                } else {
                    startActivity(Intent(this, EngineBrowserActivity::class.java).putExtra(EngineBrowserActivity.EXTRA_ADDON, row.record.id))
                }
            } else {
                startActivity(Intent(this, EngineSettingsActivity::class.java).putExtra(EngineSettingsActivity.EXTRA_ADDON, row.record.id))
            }
        }.show()
    }

    /** The engine keeps its own copy of every add-on that ran; this removes them all (the demo add-on belongs to the engine and stays). */
    private fun clearEngine() {
        client.listAddons { have ->
            if (have == null) {
                Toast.makeText(this, "The engine did not answer (is the engine app installed?)", Toast.LENGTH_LONG).show()
                return@listAddons
            }
            val ids = have.keys.filter { it != EngineBrowserActivity.DEMO_ID }
            if (ids.isEmpty()) {
                Toast.makeText(this, "The engine holds no copies.", Toast.LENGTH_SHORT).show()
                return@listAddons
            }
            removeNext(ids, 0, 0)
        }
    }

    private fun removeNext(ids: List<String>, index: Int, removed: Int) {
        if (isFinishing) return
        if (index >= ids.size) {
            Toast.makeText(this, "Removed $removed of " + ids.size + " copies.", Toast.LENGTH_LONG).show()
            return
        }
        client.removeAddon(ids[index]) { text -> removeNext(ids, index + 1, if (text == "OK") removed + 1 else removed) }
    }
}
