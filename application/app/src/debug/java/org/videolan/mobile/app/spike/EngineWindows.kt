package org.videolan.mobile.app.spike

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import org.videolan.vlc.addons.engine.IrHostWindow
import org.videolan.vlc.addons.engine.IrWindowControl
import org.videolan.vlc.addons.engine.IrWindowState

/**
 * EVLC: add-on engine test (branch py-spike). The windows that an add-on draws itself (WindowXML and WindowXMLDialog of Kodi). EVLC does not
 * draw Kodi skins: it shows what the window holds (texts, buttons, lists, a progress bar) in a plain full-screen dialog and tells the add-on what
 * the person did (a tap on a button or an item, the back key). The engine asks again and again ("sync"): the answer waits until there is something
 * to tell, or until the time the engine gave runs out. Everything here runs on the main thread.
 */
class EngineWindows(private val activity: Activity, private val ui: Handler, private val log: (String) -> Unit) {
    private class Win(val id: Int, var state: IrWindowState) {
        val events = ArrayList<JSONObject>()
        var waiting: ((String) -> Unit)? = null
        var timeout: Runnable? = null
        var dialog: Dialog? = null
        var titleView: TextView? = null
        var body: LinearLayout? = null
        var scroll: ScrollView? = null
        var closed = false
    }

    // the windows that are open, the one on top last (a window can open another one: Kodi windows nest)
    private val stack = ArrayList<Win>()

    /** One window call of the add-on; [answer] is called exactly once (maybe later). */
    fun call(c: IrHostWindow, answer: (String) -> Unit) {
        val win = stack.lastOrNull { it.id == c.window }
        when (c.action) {
            "open" -> {
                val state = c.state
                if (state == null || activity.isFinishing) {
                    answer("null")
                    return
                }
                if (win != null) finish(win)
                val w = Win(c.window, state)
                stack.add(w)
                show(w)
                log("window " + w.id + " opens: " + state.title)
                answer("{\"shown\":true}")
            }
            "state" -> {
                if (win != null && !win.closed) {
                    c.state?.let { win.state = it }
                    render(win)
                }
                answer("{}")
            }
            "sync" -> {
                if (win == null || win.closed) {
                    answer("{\"events\":[],\"closed\":true}")
                    return
                }
                c.state?.let {
                    win.state = it
                    render(win)
                }
                release(win)
                if (win.events.isNotEmpty() || c.wait <= 0) {
                    answer(reply(win, false))
                    return
                }
                win.waiting = answer
                val timer = Runnable { release(win) }
                win.timeout = timer
                ui.postDelayed(timer, c.wait.toLong())
            }
            "close" -> {
                if (win != null) finish(win)
                answer("{}")
            }
            else -> answer("null")
        }
    }

    /** All windows go (the run is over, or the person pressed Stop): a sync that waits is told the window is closed. */
    fun closeAll() {
        for (w in ArrayList(stack)) finish(w)
    }

    private fun finish(w: Win) {
        if (w.closed) return
        w.closed = true
        stack.remove(w)
        w.timeout?.let { ui.removeCallbacks(it) }
        w.timeout = null
        val f = w.waiting
        w.waiting = null
        f?.invoke(reply(w, true))
        try {
            w.dialog?.dismiss()
        } catch (e: Exception) {
            // the screen is gone already
        }
        log("window " + w.id + " closed")
    }

    /** The sync that waits (if there is one) is answered with what the person did so far. */
    private fun release(w: Win) {
        val f = w.waiting ?: return
        w.waiting = null
        w.timeout?.let { ui.removeCallbacks(it) }
        w.timeout = null
        f(reply(w, false))
    }

    private fun reply(w: Win, closed: Boolean): String {
        val events = JSONArray()
        for (e in w.events) events.put(e)
        w.events.clear()
        return JSONObject().put("events", events).put("closed", closed || w.closed).toString()
    }

    private fun push(w: Win, vararg events: JSONObject) {
        if (w.closed) return
        for (e in events) w.events.add(e)
        release(w)
    }

    private fun back(w: Win) {
        log("window " + w.id + ": back")
        push(w, JSONObject().put("type", "action").put("id", 92))
    }

    /** A tap: the click first, then the "select" action, as Kodi does it. */
    private fun click(w: Win, id: Int, position: Int?, selected: Boolean?) {
        val click = JSONObject().put("type", "click").put("id", id)
        val action = JSONObject().put("type", "action").put("id", 7).put("control", id)
        if (position != null) {
            click.put("position", position)
            action.put("position", position)
        }
        if (selected != null) click.put("selected", selected)
        log("window " + w.id + ": tap on control " + id + (if (position != null) ", item $position" else ""))
        push(w, click, action)
    }

    @Suppress("DEPRECATION")
    private fun show(w: Win) {
        val d = Dialog(activity, android.R.style.Theme_DeviceDefault_Light_NoActionBar)
        d.setCancelable(false)
        d.setOnKeyListener { _, key, ev ->
            if (key == KeyEvent.KEYCODE_BACK) {
                if (ev.action == KeyEvent.ACTION_UP) back(w)
                true
            } else {
                false
            }
        }
        val root = LinearLayout(activity)
        root.orientation = LinearLayout.VERTICAL
        root.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            insets
        }
        val bar = LinearLayout(activity)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        val title = TextView(activity)
        title.textSize = 16f
        title.setTypeface(null, Typeface.BOLD)
        title.setPadding(24, 0, 8, 0)
        bar.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val backButton = Button(activity)
        backButton.text = "Back"
        backButton.setOnClickListener { back(w) }
        val stopButton = Button(activity)
        stopButton.text = "Stop"
        stopButton.setOnClickListener {
            log("window " + w.id + ": stopped by the person (all windows close)")
            closeAll()
        }
        bar.addView(backButton)
        bar.addView(stopButton)
        val scroll = ScrollView(activity)
        val body = LinearLayout(activity)
        body.orientation = LinearLayout.VERTICAL
        body.setPadding(24, 8, 24, 24)
        scroll.addView(body)
        root.addView(bar)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        d.setContentView(root)
        d.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        w.dialog = d
        w.titleView = title
        w.body = body
        w.scroll = scroll
        render(w)
        d.show()
    }

    private fun render(w: Win) {
        val body = w.body ?: return
        val scroll = w.scroll
        val y = scroll?.scrollY ?: 0
        val s = w.state
        w.titleView?.text = s.title.ifEmpty { "Add-on window" }
        body.removeAllViews()
        val props = s.props.filter { it.value.isNotEmpty() }
        if (props.isNotEmpty()) {
            val t = text(props.entries.joinToString("\n") { it.key + ": " + it.value }, 12f, false)
            t.setTextColor(Color.GRAY)
            body.addView(t)
        }
        if (s.controls.isEmpty()) body.addView(text("(EVLC could read no controls of this window. Back sends the back key to the add-on.)", 12f, false))
        for (c in s.controls) body.addView(view(w, c))
        scroll?.post { scroll.scrollTo(0, y) }
    }

    private fun text(value: String, size: Float, bold: Boolean): TextView {
        val t = TextView(activity)
        t.text = value
        t.textSize = size
        t.setPadding(0, 10, 0, 10)
        t.setTextIsSelectable(true)
        if (bold) t.setTypeface(null, Typeface.BOLD)
        return t
    }

    private fun view(w: Win, c: IrWindowControl): View = when (c.type) {
        "label" -> text(listOf(c.label, c.label2).filter { it.isNotEmpty() }.joinToString("   "), 15f, true)
        "textbox" -> text(c.text, 14f, false)
        "button" -> Button(activity).also { b ->
            b.text = c.label.ifEmpty { "Button " + c.id }
            b.setOnClickListener { click(w, c.id, null, null) }
        }
        "toggle" -> CheckBox(activity).also { b ->
            b.text = c.label
            b.isChecked = c.on
            b.setOnClickListener { click(w, c.id, null, b.isChecked) }
        }
        "progress" -> LinearLayout(activity).also { box ->
            box.orientation = LinearLayout.VERTICAL
            if (c.label.isNotEmpty()) box.addView(text(c.label, 13f, false))
            val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal)
            bar.max = 100
            bar.progress = c.percent
            box.addView(bar)
            box.addView(text(c.percent.toString() + "%", 12f, false))
        }
        "list" -> list(w, c)
        else -> text("(" + c.type + " " + c.id + ")", 12f, false)
    }

    private fun list(w: Win, c: IrWindowControl): View {
        val box = LinearLayout(activity)
        box.orientation = LinearLayout.VERTICAL
        if (c.items.isEmpty()) box.addView(text("(the list is empty)", 12f, false))
        for ((index, item) in c.items.withIndex()) {
            val sb = StringBuilder(item.label)
            if (item.label2.isNotEmpty()) sb.append("\n").append(item.label2)
            val extra = item.props.entries.filter { it.value.isNotEmpty() }.joinToString("   ") { it.key + ": " + it.value }
            if (extra.isNotEmpty()) sb.append("\n").append(extra)
            val row = TextView(activity)
            row.text = sb.toString()
            row.textSize = 14f
            row.setPadding(20, 18, 20, 18)
            row.setBackgroundColor(if (index == c.position) 0xFFD6E4FF.toInt() else if (index % 2 == 0) 0xFFF4F4F4.toInt() else 0xFFFFFFFF.toInt())
            row.setOnClickListener { click(w, c.id, index, null) }
            row.setOnLongClickListener {
                log("window " + w.id + ": long press on item " + index + " of control " + c.id)
                push(w, JSONObject().put("type", "action").put("id", 117).put("control", c.id).put("position", index))
                true
            }
            box.addView(row)
        }
        return box
    }
}
