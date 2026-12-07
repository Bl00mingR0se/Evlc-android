package org.videolan.vlc.cloud

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.vlc.R

/**
 * The sign-in to the Google Drive or the OneDrive that the recordings are saved to. The settings and the first-run
 * screen both offer it, so it lives here and works from any screen ([activity]). Once an account is signed in,
 * [CloudDvr.finishLink] makes it the one save location of the recordings and tells it to the rest of the app through the
 * settings. Recordings are saved to one place at a time, so [link] refuses while another drive is signed in.
 */
class CloudSignIn(private val activity: FragmentActivity) {

    /** The Google sign-in that waits for the user (its code is on the screen), null when none */
    private var linkJob: Job? = null

    /**
     * Starts the sign-in to [kind]. While another drive is signed in it is refused, and the user is told to sign out of that
     * one first: recordings are saved to one place only. Signing in again to the drive that is signed in is allowed, it is
     * how a sign-in that expired is renewed.
     */
    fun link(kind: CloudDvr.Provider) {
        val app = activity.applicationContext
        val current = CloudDvr.provider(app)
        if (current != null && current != kind) {
            showToast(app.getString(R.string.cloud_dvr_signout_first, current.title))
            return
        }
        when (kind) {
            CloudDvr.Provider.GOOGLE -> linkGoogle()
            CloudDvr.Provider.MICROSOFT -> linkMicrosoft()
        }
    }

    /**
     * Google: the screen shows a code, the user types it at google.com/device (any device), and the app, which asks Google
     * every few seconds meanwhile, gets its access. The dialog closes by itself when that happened.
     */
    private fun linkGoogle() {
        val app = activity.applicationContext
        if (!GoogleAuth.isConfigured) {
            showToast(app.getString(R.string.cloud_dvr_google_missing))
            return
        }
        linkJob?.cancel()
        linkJob = activity.lifecycleScope.launch {
            val code = try {
                GoogleAuth.requestCode()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showToast(app.getString(R.string.cloud_dvr_link_failed, e.message.orEmpty()))
                return@launch
            }
            val dialog = showCodeDialog(code)
            try {
                GoogleAuth.waitForSignIn(app, code)
                val account = CloudDvr.service(app, CloudDvr.Provider.GOOGLE)?.accountName()
                showToast(CloudDvr.finishLink(app, CloudDvr.Provider.GOOGLE, account))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showToast(app.getString(R.string.cloud_dvr_link_failed, e.message.orEmpty()))
            } finally {
                dialog.dismiss()
            }
        }
    }

    /** The dialog with the code of the Google sign-in; closing it stops the sign-in */
    private fun showCodeDialog(code: GoogleDeviceCode): AlertDialog {
        val message = activity.getString(R.string.cloud_dvr_google_code_message, code.verificationUrl, code.userCode)
        val text = SpannableString(message)
        val start = message.indexOf(code.userCode)
        if (start >= 0) {
            val end = start + code.userCode.length
            text.setSpan(RelativeSizeSpan(1.8f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.cloud_dvr_google_code_title)
                .setMessage(text)
                .setPositiveButton(R.string.cloud_dvr_open_google, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create()
        dialog.setOnDismissListener { linkJob?.cancel() }
        dialog.show()
        // Set after show(): this way the button does not close the dialog, which has to stay while Google is asked
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            copyText(code.userCode)
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(code.verificationUrl)))
            } catch (e: ActivityNotFoundException) {
                showToast(activity.getString(R.string.cloud_dvr_no_browser))
            }
        }
        return dialog
    }

    /** Microsoft: the sign-in page opens in the browser, which comes back to [MicrosoftAuthActivity] */
    private fun linkMicrosoft() {
        val app = activity.applicationContext
        if (!MicrosoftAuth.isConfigured) {
            showToast(app.getString(R.string.cloud_dvr_ms_missing))
            return
        }
        activity.lifecycleScope.launch {
            try {
                // Making the address of the page uses the Android keystore, which is kept off the main thread
                val page = withContext(Dispatchers.IO) { MicrosoftAuth.authorizeUri(app) }
                activity.startActivity(Intent(Intent.ACTION_VIEW, page))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ActivityNotFoundException) {
                showToast(app.getString(R.string.cloud_dvr_no_browser))
            } catch (e: Exception) {
                showToast(app.getString(R.string.cloud_dvr_link_failed, e.message.orEmpty()))
            }
        }
    }

    private fun copyText(text: String) {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("E-VLC", text))
        Toast.makeText(activity, R.string.cloud_dvr_code_copied, Toast.LENGTH_SHORT).show()
    }

    private fun showToast(message: String) {
        Toast.makeText(activity.applicationContext, message, Toast.LENGTH_LONG).show()
    }
}
