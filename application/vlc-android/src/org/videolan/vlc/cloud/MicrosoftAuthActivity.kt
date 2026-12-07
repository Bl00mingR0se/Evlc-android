package org.videolan.vlc.cloud

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.tools.AppScope
import org.videolan.vlc.R
import org.videolan.vlc.gui.preferences.PreferencesActivity

/**
 * Receives the answer of the Microsoft sign-in: after the user signed in, the browser goes to the address
 * msauth://package/hash ([MicrosoftAuth.redirectUri]), which this activity is registered for. It completes the sign-in,
 * says how it went, and brings the settings of the app back to the front.
 */
class MicrosoftAuthActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val answer = intent?.data
        if (answer != null) {
            val app = applicationContext
            AppScope.launch(Dispatchers.IO) {
                val message = try {
                    MicrosoftAuth.finish(app, answer)
                    val account = OneDriveProvider(app).accountName()
                    CloudDvr.setLinked(app, CloudDvr.Provider.MICROSOFT, account)
                    CloudDvr.setEnabled(app, true)
                    app.getString(R.string.cloud_dvr_linked, CloudDvr.Provider.MICROSOFT.title)
                } catch (e: Exception) {
                    Log.w(TAG, "The OneDrive sign-in failed", e)
                    app.getString(R.string.cloud_dvr_link_failed, e.message.orEmpty())
                }
                withContext(Dispatchers.Main) { Toast.makeText(app, message, Toast.LENGTH_LONG).show() }
            }
            // Where the user started: the settings of the app. NEW_TASK brings the task of the app back from behind the
            // browser (or starts it when the system stopped it meanwhile); the other two flags keep the settings that
            // are already open as they are, instead of opening a second copy.
            startActivity(Intent(this, PreferencesActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        finish()
    }

    private companion object {
        const val TAG = "VLC/MicrosoftAuth"
    }
}
