package org.videolan.vlc.gui.addons

import android.content.Context
import androidx.appcompat.app.AlertDialog
import org.videolan.vlc.R

/**
 * The notice that add-ons and EPG (TV guide) sources are used at the user's own risk and are not for pirated content. It is shown
 * once before the Add-ons screen or an EPG source is used, and again when its [VERSION] is raised (the text changed in a way that
 * matters). The answer is kept in a small file of its own, so that no other setting can switch the notice off by mistake.
 */
object RiskNotice {
    /** Raise this when the text changes so that everybody has to read it again */
    const val VERSION = 1

    private const val FILE = "evlc_risk_notice"
    private const val KEY = "accepted_version"

    fun accepted(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY, 0) >= VERSION

    private fun remember(context: Context) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(KEY, VERSION).apply()
    }

    /**
     * Runs [onAccepted] at once when the notice was accepted before; otherwise shows it first and runs [onAccepted] only after
     * "I understand" ([onDeclined] after "Go back"). Returns the dialog while it is shown (so that a screen can dismiss it), else null.
     */
    fun require(context: Context, onDeclined: () -> Unit = {}, onAccepted: () -> Unit): AlertDialog? {
        if (accepted(context)) {
            onAccepted()
            return null
        }
        return AlertDialog.Builder(context)
            .setTitle(R.string.evlc_risk_title)
            .setMessage(R.string.evlc_risk_message)
            .setCancelable(false)
            .setPositiveButton(R.string.evlc_risk_accept) { _, _ ->
                remember(context)
                onAccepted()
            }
            .setNegativeButton(R.string.evlc_risk_back) { _, _ -> onDeclined() }
            .show()
    }
}
