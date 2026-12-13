package org.videolan.vlc.gui.addons

import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import org.json.JSONObject
import org.videolan.vlc.R
import org.videolan.vlc.addons.AddonManager
import org.videolan.vlc.addons.AddonThemeResolver
import org.videolan.vlc.addons.AddonType
import org.videolan.vlc.addons.InstalledAddon
import org.videolan.vlc.addons.QuickJsSandbox
import org.videolan.vlc.addons.UiNode
import org.videolan.vlc.media.MediaUtils

/**
 * The screen of one running add-on (a script). The script runs in a [QuickJsSandbox] for as long as this screen is open and
 * draws what it wants with evlc.ui.render; this fragment only shows that, passes the taps back to the script and shows the
 * errors, the messages and the log of the add-on. Closing the screen ends the add-on.
 * Hosted by [org.videolan.vlc.gui.SecondaryActivity], opened from More > Add-ons.
 */
class AddonHostFragment : Fragment(), QuickJsSandbox.Listener {

    private var sandbox: QuickJsSandbox? = null
    private var addon: InstalledAddon? = null
    private var renderer: AddonUiRenderer? = null
    private var scroll: ScrollView? = null
    private var content: LinearLayout? = null
    private var busyBar: ProgressBar? = null
    private var notice: TextView? = null
    private var logLink: TextView? = null
    private var cutOff = false
    private val logLines = ArrayList<String>()

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val context = requireContext()
        val colors = AddonThemeResolver.resolveActive(context)
        renderer = AddonUiRenderer(context, colors) { id, checked -> userAction(id, checked) }

        val root = LinearLayout(context)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(colors.background)

        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
        bar.isIndeterminate = true
        bar.visibility = View.GONE
        busyBar = bar
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val message = TextView(context)
        message.setBackgroundColor(colors.surface)
        message.setTextColor(colors.text)
        message.textSize = 14f
        message.setPadding(dp(16), dp(10), dp(16), dp(10))
        message.visibility = View.GONE
        message.setOnClickListener { onNoticeClicked() }
        notice = message
        root.addView(message, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val scrollView = ScrollView(context)
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(16), dp(16), dp(16), dp(16))
        scrollView.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        scroll = scrollView
        content = box
        root.addView(scrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val link = TextView(context)
        link.setTextColor(colors.textSecondary)
        link.textSize = 12f
        link.setPadding(dp(16), dp(8), dp(16), dp(8))
        link.setOnClickListener { showLog() }
        logLink = link
        updateLogLink()
        root.addView(link, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        startAddon()
    }

    override fun onResume() {
        super.onResume()
        activity?.title = addon?.manifest?.name ?: getString(R.string.evlc_addons_title)
    }

    override fun onDestroyView() {
        sandbox?.stop()
        sandbox = null
        renderer = null
        scroll = null
        content = null
        busyBar = null
        notice = null
        logLink = null
        super.onDestroyView()
    }

    private fun startAddon() {
        cutOff = false
        val id = arguments?.getString(KEY_ADDON_ID)
        val found = if (id == null) null else AddonManager.get(requireContext().applicationContext, id)
        addon = found
        if (found == null) {
            showNotice(getString(R.string.evlc_addon_gone))
            return
        }
        activity?.title = found.manifest.name
        if (!found.enabled) {
            showNotice(getString(R.string.evlc_addon_is_off))
            return
        }
        if (found.manifest.type != AddonType.SCRIPT) {
            showNotice(getString(R.string.evlc_addon_not_script))
            return
        }
        hideNotice()
        content?.removeAllViews()
        val text = TextView(requireContext())
        text.text = getString(R.string.evlc_addon_starting)
        content?.addView(text)
        val running = QuickJsSandbox(found, this)
        sandbox = running
        running.start()
    }

    private fun userAction(id: String, checked: Boolean?) {
        val running = sandbox ?: return
        val values = JSONObject()
        val fields = renderer?.inputs
        if (fields != null) {
            for ((key, field) in fields) values.put(key, field.text.toString())
        }
        val payload = JSONObject().put("inputs", values)
        if (checked != null) payload.put("checked", checked)
        running.dispatch(id, payload.toString())
    }

    private fun showNotice(text: String) {
        val view = notice ?: return
        view.text = text
        view.visibility = View.VISIBLE
    }

    private fun hideNotice() {
        notice?.visibility = View.GONE
    }

    /** A tap on the message: it starts a cut-off add-on again, otherwise it only hides the message */
    private fun onNoticeClicked() {
        if (cutOff) {
            sandbox?.stop()
            sandbox = null
            startAddon()
        } else {
            hideNotice()
        }
    }

    private fun updateLogLink() {
        logLink?.text = getString(R.string.evlc_addon_log_link, logLines.size)
    }

    private fun showLog() {
        val context = context ?: return
        val text = if (logLines.isEmpty()) getString(R.string.evlc_addon_log_empty) else logLines.joinToString("\n")
        AlertDialog.Builder(context)
                .setTitle(R.string.evlc_addon_log_title)
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .show()
    }

    // ---- QuickJsSandbox.Listener (all on the main thread) ----------------------------------------------------------------

    override fun onRender(root: UiNode) {
        val shower = renderer ?: return
        val box = content ?: return
        val scrollView = scroll
        val y = scrollView?.scrollY ?: 0
        val built = shower.build(root)
        box.removeAllViews()
        box.addView(built, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (!cutOff) hideNotice()
        scrollView?.let { sv -> sv.post { sv.scrollTo(0, y) } }
    }

    override fun onToast(text: String) {
        val context = context ?: return
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    }

    override fun onLog(line: String) {
        logLines.add(line)
        if (logLines.size > MAX_LOG_LINES) logLines.removeAt(0)
        updateLogLink()
    }

    override fun onPlay(url: String) {
        val context = context ?: return
        MediaUtils.openMediaNoUi(context.applicationContext, Uri.parse(url))
    }

    override fun onError(message: String) {
        showNotice(getString(R.string.evlc_addon_error, message))
    }

    override fun onBusy(busy: Boolean) {
        busyBar?.visibility = if (busy) View.VISIBLE else View.GONE
    }

    override fun onStopped(reason: String) {
        if (view == null) return
        cutOff = true
        busyBar?.visibility = View.GONE
        showNotice(getString(R.string.evlc_addon_cut_off, reason))
    }

    companion object {
        const val KEY_ADDON_ID = "addon_id"
        private const val MAX_LOG_LINES = 200
    }
}
