package org.videolan.vlc.gui.guide

import android.content.Context
import android.net.Uri
import android.widget.CheckBox
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import org.videolan.vlc.R
import org.videolan.vlc.util.IntentGuard
import org.videolan.vlc.util.StreamSafety
import org.videolan.vlc.util.StreamTrust

/**
 * The warning that comes before a stream is played or recorded when the stream is not encrypted or is on a private
 * network, and its source is not trusted yet. Nothing is blocked: the user reads it and goes on with "Trust & Continue"
 * (for good, when "Remember for this source" is ticked), or cancels.
 */
object UntrustedSourceDialog {

    /**
     * Calls [proceed] at once when the stream has nothing to warn about, or when its [source] is trusted. Otherwise the
     * warning is shown and [proceed] is called when the user goes on.
     * @param source what the choice to remember is kept for ([StreamTrust.sourceOf]), null when it is not known
     */
    fun guard(context: Context, source: String?, url: String, proceed: () -> Unit) {
        val risks = StreamSafety.risks(url)
        if (risks.isEmpty() || (source != null && StreamTrust.isTrusted(context, source))) {
            proceed()
            return
        }
        show(context, source, url, risks, proceed)
    }

    private fun show(context: Context, source: String?, url: String, risks: Set<StreamSafety.Risk>, proceed: () -> Unit) {
        val reasons = risks.joinToString("\n\n") { risk ->
            val reason = if (risk == StreamSafety.Risk.UNENCRYPTED) R.string.untrusted_reason_unencrypted else R.string.untrusted_reason_private
            "\u2022 " + context.getString(reason)
        }
        val message = context.getString(R.string.untrusted_source_message, source ?: "-", IntentGuard.describe(Uri.parse(url)), reasons)

        val builder = AlertDialog.Builder(context)
                .setTitle(R.string.untrusted_source_title)
                .setMessage(message)
                .setNegativeButton(R.string.cancel, null)
        val remember = CheckBox(context)
        remember.setText(R.string.untrusted_source_remember)
        if (source != null) {
            val padding = (context.resources.displayMetrics.density * 24).toInt()
            val holder = LinearLayout(context)
            holder.orientation = LinearLayout.VERTICAL
            holder.setPadding(padding, 0, padding, 0)
            holder.addView(remember)
            builder.setView(holder)
        }
        builder.setPositiveButton(R.string.untrusted_source_trust) { _, _ ->
            if (source != null && remember.isChecked) StreamTrust.trust(context, source)
            proceed()
        }
        builder.show()
    }
}
