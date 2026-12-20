package org.videolan.vlc.gui.addons

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.util.Linkify
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.vlc.R
import org.videolan.vlc.addons.AddonColors
import org.videolan.vlc.addons.AddonManager
import org.videolan.vlc.addons.AddonManifest
import org.videolan.vlc.addons.AddonPackage
import org.videolan.vlc.addons.AddonPackageReader
import org.videolan.vlc.addons.AddonPermission
import org.videolan.vlc.addons.AddonRoute
import org.videolan.vlc.addons.AddonRouter
import org.videolan.vlc.addons.AddonSettings
import org.videolan.vlc.addons.AddonThemeResolver
import org.videolan.vlc.addons.AddonType
import org.videolan.vlc.addons.InstallResult
import org.videolan.vlc.addons.InstalledAddon
import org.videolan.vlc.addons.PackageResult
import org.videolan.vlc.addons.kodi.KodiAddons
import org.videolan.vlc.gui.SecondaryActivity
import java.io.ByteArrayOutputStream
import java.io.IOException

private const val TAG = "VLC/Plugins"

/**
 * More > Add-ons: the add-ons that are installed, a way to install one from a file, to turn it on or off, to open it, to use a
 * theme pack and to remove it. Installing always shows what the add-on asks for (see [AddonPermission]) and waits for a yes.
 * Hosted by [SecondaryActivity], opened from the More tab.
 *
 * Below the standard add-ons is the section of the Kodi add-ons ([KodiSection]). A picked file goes to one side or the other by its
 * name alone ([AddonRouter]): a name that ends in .kodi goes to the Kodi side, every other file takes the path that it always took.
 */
class PluginsFragment : Fragment() {

    private var colors: AddonColors? = null
    private var themeLine: TextView? = null
    private var cards: LinearLayout? = null
    private var emptyLine: TextView? = null
    private var kodi: KodiSection? = null

    /** The notice about the use of add-ons while it is shown (see [RiskNotice]) */
    private var notice: AlertDialog? = null

    /** True when the picker was opened by the button of the Kodi section: a file that is not a .kodi file is then told so, not installed as a standard add-on */
    private var pickForKodi = false

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val forKodi = pickForKodi
        pickForKodi = false
        if (uri == null) return@registerForActivityResult
        route(uri, forKodi)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun label(context: Context, text: String, size: Float, color: Int, bold: Boolean): TextView {
        val view = TextView(context)
        view.text = text
        view.textSize = size
        view.setTextColor(color)
        if (bold) view.setTypeface(view.typeface, android.graphics.Typeface.BOLD)
        return view
    }

    private fun button(context: Context, text: String, onClick: () -> Unit): MaterialButton {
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

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val context = requireContext()
        // The management screen keeps the colours of the app, so a theme pack can never make it unreadable
        val palette = AddonThemeResolver.resolve(context, null)
        colors = palette

        val scroll = ScrollView(context)
        scroll.setBackgroundColor(palette.background)
        val page = LinearLayout(context)
        page.orientation = LinearLayout.VERTICAL
        page.setPadding(dp(16), dp(16), dp(16), dp(24))
        scroll.addView(page, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        page.addView(label(context, getString(R.string.evlc_addons_intro), 14f, palette.text, false), wide())
        val docs = label(context, getString(R.string.evlc_addons_docs), 12f, palette.textSecondary, false)
        Linkify.addLinks(docs, Linkify.WEB_URLS)
        page.addView(docs, wide(dp(8)))
        page.addView(label(context, getString(R.string.evlc_risk_line), 12f, palette.textSecondary, false), wide(dp(8)))
        page.addView(button(context, getString(R.string.evlc_addons_install)) { pickFile.launch(arrayOf("*/*")) }, wide(dp(16)))

        val theme = label(context, "", 14f, palette.text, false)
        themeLine = theme
        page.addView(theme, wide(dp(16)))

        page.addView(label(context, getString(R.string.evlc_addons_installed), 16f, palette.text, true), wide(dp(20)))
        val empty = label(context, getString(R.string.evlc_addons_empty), 14f, palette.textSecondary, false)
        emptyLine = empty
        page.addView(empty, wide(dp(8)))
        val list = LinearLayout(context)
        list.orientation = LinearLayout.VERTICAL
        cards = list
        page.addView(list, wide())

        val section = KodiSection(this, palette) {
            pickForKodi = true
            pickFile.launch(arrayOf("*/*"))
        }
        kodi = section
        page.addView(section.view, wide(dp(32)))
        return scroll
    }

    override fun onResume() {
        super.onResume()
        activity?.title = getString(R.string.evlc_addons_title)
        if (notice == null && !RiskNotice.accepted(requireContext())) {
            // Nothing of the screen is usable before the notice is accepted; "Go back" leaves the screen
            notice = RiskNotice.require(requireContext(), onDeclined = {
                notice = null
                requireActivity().onBackPressedDispatcher.onBackPressed()
            }) { notice = null }
        }
        refresh()
        kodi?.refresh()
    }

    override fun onDestroyView() {
        notice?.dismiss()
        notice = null
        kodi?.release()
        kodi = null
        colors = null
        themeLine = null
        cards = null
        emptyLine = null
        super.onDestroyView()
    }

    // ---- the list ------------------------------------------------------------------------------------------------------

    private fun refresh() {
        val app = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val installed = withContext(Dispatchers.IO) { AddonManager.list(app) }
                val activeId = withContext(Dispatchers.IO) { AddonSettings.activeThemeId(app) }
                show(installed, activeId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not list the add-ons", e)
            }
        }
    }

    private fun show(installed: List<InstalledAddon>, activeId: String?) {
        val context = context ?: return
        val box = cards ?: return
        val palette = colors ?: return
        box.removeAllViews()
        emptyLine?.visibility = if (installed.isEmpty()) View.VISIBLE else View.GONE
        val activeName = installed.firstOrNull { it.id == activeId && it.enabled }?.manifest?.name
        themeLine?.text = if (activeName == null) getString(R.string.evlc_addons_theme_none) else getString(R.string.evlc_addons_theme_in_use, activeName)
        for (addon in installed) box.addView(card(context, palette, addon, activeId), wide(dp(12)))
    }

    private fun card(context: Context, palette: AddonColors, addon: InstalledAddon, activeId: String?): View {
        val manifest = addon.manifest
        val card = LinearLayout(context)
        card.orientation = LinearLayout.VERTICAL
        card.setBackgroundColor(palette.surface)
        card.setPadding(dp(12), dp(12), dp(12), dp(12))
        card.addView(label(context, manifest.name + "  " + manifest.version, 16f, palette.text, true), wide())
        if (manifest.author.isNotEmpty()) card.addView(label(context, getString(R.string.evlc_addon_by, manifest.author), 12f, palette.textSecondary, false), wide())
        if (manifest.description.isNotEmpty()) card.addView(label(context, manifest.description, 14f, palette.text, false), wide(dp(6)))
        card.addView(label(context, getString(R.string.evlc_addon_info, typeName(manifest), permissionLines(manifest).replace("\n", ", ")), 12f, palette.textSecondary, false), wide(dp(6)))

        val toggle = SwitchCompat(context)
        toggle.text = getString(R.string.evlc_addon_turned_on)
        toggle.setTextColor(palette.text)
        toggle.isChecked = addon.enabled
        toggle.setOnCheckedChangeListener { _, on -> setEnabled(addon, on) }
        card.addView(toggle, wide(dp(8)))

        val row = LinearLayout(context)
        row.orientation = LinearLayout.HORIZONTAL
        if (addon.enabled && manifest.type == AddonType.SCRIPT) {
            row.addView(button(context, getString(R.string.evlc_addon_open)) { open(addon) })
        }
        if (addon.enabled && manifest.type == AddonType.THEME) {
            if (activeId == addon.id) {
                row.addView(button(context, getString(R.string.evlc_addon_theme_stop)) { useTheme(null) })
            } else {
                row.addView(button(context, getString(R.string.evlc_addon_theme_use)) { useTheme(addon.id) })
            }
        }
        val remove = button(context, getString(R.string.evlc_addon_remove)) { askRemove(addon) }
        val removeParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        removeParams.marginStart = dp(8)
        row.addView(remove, removeParams)
        card.addView(row, wide(dp(8)))
        return card
    }

    private fun typeName(manifest: AddonManifest) =
            if (manifest.type == AddonType.THEME) getString(R.string.evlc_addon_type_theme) else getString(R.string.evlc_addon_type_script)

    /** What the add-on may do, one line each (also the list that the user accepts when installing) */
    private fun permissionLines(manifest: AddonManifest): String {
        val lines = ArrayList<String>()
        if (AddonPermission.NETWORK in manifest.permissions) lines.add(getString(R.string.evlc_addon_perm_network, manifest.hosts.joinToString(", ")))
        if (AddonPermission.PLAYER in manifest.permissions) lines.add(getString(R.string.evlc_addon_perm_player))
        if (lines.isEmpty()) lines.add(getString(R.string.evlc_addon_perm_none))
        return lines.joinToString("\n")
    }

    // ---- actions -------------------------------------------------------------------------------------------------------

    private fun open(addon: InstalledAddon) {
        val intent = Intent(requireActivity(), SecondaryActivity::class.java)
        intent.putExtra(SecondaryActivity.KEY_FRAGMENT, SecondaryActivity.ADDON_HOST)
        intent.putExtra(AddonHostFragment.KEY_ADDON_ID, addon.id)
        startActivity(intent)
    }

    private fun setEnabled(addon: InstalledAddon, on: Boolean) {
        val app = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) { AddonManager.setEnabled(app, addon.id, on) }
            refresh()
        }
    }

    private fun useTheme(id: String?) {
        val app = requireContext().applicationContext
        AddonSettings.setActiveTheme(app, id)
        if (id != null) Toast.makeText(app, R.string.evlc_addon_theme_on, Toast.LENGTH_LONG).show()
        refresh()
    }

    private fun askRemove(addon: InstalledAddon) {
        AlertDialog.Builder(requireContext())
                .setTitle(R.string.evlc_addon_remove)
                .setMessage(getString(R.string.evlc_addon_remove_message, addon.manifest.name))
                .setPositiveButton(R.string.evlc_addon_remove) { _, _ -> remove(addon) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
    }

    private fun remove(addon: InstalledAddon) {
        val app = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) { AddonManager.remove(app, addon.id) }
            refresh()
        }
    }

    // ---- installing ----------------------------------------------------------------------------------------------------

    /** Sends the picked file to its side by its name (see [AddonRouter]). Nothing is passed on from one side to the other. */
    private fun route(uri: Uri, forKodi: Boolean) {
        val app = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val picked = withContext(Dispatchers.IO) { KodiAddons.describe(app, uri) }
            when (AddonRouter.routeForName(picked.name)) {
                AddonRoute.KODI -> kodi?.importPicked(uri, picked.name, picked.size)
                AddonRoute.STANDARD -> when {
                    // EVLC: .zip files for the Kodi button (the content decides, see AddonRouter.isKodiPickerName)
                    forKodi && AddonRouter.isKodiPickerName(picked.name) -> kodi?.importPicked(uri, picked.name, picked.size)
                    forKodi -> kodi?.notAKodiFile()
                    else -> readPackage(uri)
                }
            }
        }
    }

    private fun readPackage(uri: Uri) {
        val app = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val bytes = readLimited(app, uri)
                    if (bytes == null) null else AddonPackageReader.read(bytes)
                } catch (e: IOException) {
                    Log.w(TAG, "Could not read the file", e)
                    null
                } catch (e: SecurityException) {
                    Log.w(TAG, "No access to the file", e)
                    null
                }
            }
            when (result) {
                null -> showProblem(getString(R.string.evlc_addon_read_failed))
                is PackageResult.Invalid -> showProblem(result.reason)
                is PackageResult.Ok -> askToInstall(result.pkg)
            }
        }
    }

    /** At most the allowed size plus one byte: the reader then refuses the file as too big */
    private fun readLimited(app: Context, uri: Uri): ByteArray? {
        val input = app.contentResolver.openInputStream(uri) ?: return null
        return input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (out.size() <= AddonPackageReader.MAX_PACKAGE_BYTES) {
                val n = stream.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
    }

    private fun showProblem(reason: String) {
        val context = context ?: return
        AlertDialog.Builder(context)
                .setTitle(R.string.evlc_addon_cannot_install)
                .setMessage(reason)
                .setPositiveButton(android.R.string.ok, null)
                .show()
    }

    private fun askToInstall(pkg: AddonPackage) {
        val context = context ?: return
        val manifest = pkg.manifest
        val installed = AddonManager.get(context.applicationContext, manifest.id)
        val title = if (installed == null) getString(R.string.evlc_addon_install_title, manifest.name) else getString(R.string.evlc_addon_update_title, manifest.name)
        val by = if (manifest.author.isEmpty()) "" else " " + getString(R.string.evlc_addon_by, manifest.author)
        val versionLine = if (installed == null) getString(R.string.evlc_addon_install_version, manifest.version, by)
        else getString(R.string.evlc_addon_update_version, installed.manifest.version, manifest.version, by)
        val message = versionLine + "\n\n" + (if (manifest.description.isEmpty()) "" else manifest.description + "\n\n") +
                getString(R.string.evlc_addon_install_can, typeName(manifest), permissionLines(manifest)) + "\n\n" + getString(R.string.evlc_addon_install_trust)
        AlertDialog.Builder(context)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(if (installed == null) R.string.evlc_addon_install_button else R.string.evlc_addon_update_button) { _, _ -> install(pkg) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
    }

    private fun install(pkg: AddonPackage) {
        val app = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { AddonManager.install(app, pkg) }
            when (result) {
                is InstallResult.Ok -> Toast.makeText(app, getString(R.string.evlc_addon_installed, result.addon.manifest.name), Toast.LENGTH_LONG).show()
                is InstallResult.Failed -> showProblem(result.reason)
            }
            refresh()
        }
    }
}
