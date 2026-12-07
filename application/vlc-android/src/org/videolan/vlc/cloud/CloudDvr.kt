package org.videolan.vlc.cloud

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import org.videolan.tools.Settings
import org.videolan.vlc.R
import org.videolan.vlc.recording.RecordingLocation
import org.videolan.vlc.recording.RecordingSetup
import java.io.IOException
import java.util.UUID

/**
 * Cloud DVR: the finished recordings go to a folder called "EVLC DVR" in the Google Drive or the OneDrive of the user,
 * with an index of what is in it, so that E-VLC on another phone with the same account finds and plays the same
 * library. A drive that is signed in IS the save location: recordings are saved to one place at a time, so with a drive
 * there is no recordings folder on the phone, and to use a folder or the other drive the user signs out first (see
 * [org.videolan.vlc.recording.RecordingLocation]). This object holds the settings and the names that every phone has to
 * agree on.
 *
 * Nothing in here is tied to one service: [CloudProvider] is what Google Drive and OneDrive implement.
 */
object CloudDvr {

    /** The folder that every phone finds, or creates when it is the first one, in the cloud storage of the user */
    const val FOLDER_NAME = "EVLC DVR"

    /**
     * The index files in that folder start with this and go on with the id of the phone that wrote them
     * ([indexName]). Each phone only ever writes its own file, so two phones can never overwrite each other, and a
     * phone reads all of them: together they are the shared index of the library.
     */
    const val INDEX_PREFIX = "dvr-index-"

    enum class Provider(val key: String, val title: String) {
        GOOGLE("google", "Google Drive"),
        MICROSOFT("microsoft", "OneDrive");

        companion object {
            fun fromKey(key: String?): Provider? = values().firstOrNull { it.key == key }
        }
    }

    // KEY_WIFI_ONLY is the key of the switch in res/xml/preferences_cloud_dvr.xml; the settings screen watches the
    // next two to show which account is linked. (The switch "cloud_dvr_enabled" of earlier builds is gone: the drive that is
    // signed in is the save location, there is nothing to switch on. A value that is still stored for it is ignored.)
    const val KEY_WIFI_ONLY = "cloud_dvr_wifi_only"
    const val KEY_PROVIDER = "cloud_dvr_provider"
    const val KEY_ACCOUNT = "cloud_dvr_account_name"
    private const val KEY_DEVICE_ID = "cloud_dvr_device_id"
    private const val KEY_FOLDER_ID = "cloud_dvr_folder_id"

    /** The switch "Copy recordings to the cloud" of the builds before 4.0.1, see [dropLegacySwitch] */
    private const val KEY_LEGACY_ENABLED = "cloud_dvr_enabled"

    @Volatile
    private var legacySwitchHandled = false

    /** True when the uploads wait for a Wi-Fi connection (the default: a recording is large) */
    fun wifiOnly(context: Context): Boolean = Settings.getInstance(context).getBoolean(KEY_WIFI_ONLY, true)

    /** The service the user linked, null when none */
    fun provider(context: Context): Provider? {
        dropLegacySwitch(context)
        return Provider.fromKey(Settings.getInstance(context).getString(KEY_PROVIDER, null))
    }

    /**
     * The builds before 4.0.1 had a switch "Copy recordings to the cloud", and an account could stay signed in with the
     * switch off. A drive that is signed in is the save location now, and the app moves the recordings to it and deletes them
     * from the phone: something that a user who had switched Cloud DVR off did not ask for. Such an account is signed out
     * (what is in the cloud stays there). The switch itself is forgotten. This runs once per start of the app.
     */
    private fun dropLegacySwitch(context: Context) {
        if (legacySwitchHandled) return
        legacySwitchHandled = true
        val settings = Settings.getInstance(context)
        if (!settings.contains(KEY_LEGACY_ENABLED)) return
        val wasOn = settings.getBoolean(KEY_LEGACY_ENABLED, false)
        settings.edit {
            remove(KEY_LEGACY_ENABLED)
            if (!wasOn) {
                remove(KEY_PROVIDER)
                remove(KEY_ACCOUNT)
                remove(KEY_FOLDER_ID)
            }
        }
        if (!wasOn) {
            GoogleAuth.forget(context)
            MicrosoftAuth.forget(context)
        }
    }

    /** The name of the linked account, as far as the service tells it */
    fun accountName(context: Context): String? = Settings.getInstance(context).getString(KEY_ACCOUNT, null)?.takeIf { it.isNotEmpty() }

    /** A Google Drive or OneDrive account is signed in: it is where the recordings are saved to */
    fun isLinked(context: Context): Boolean = provider(context) != null

    /** The same as [isLinked]: a drive that is signed in is the save location, and the recordings are uploaded to it */
    fun isReady(context: Context): Boolean = isLinked(context)

    fun setLinked(context: Context, provider: Provider, accountName: String?) {
        Settings.getInstance(context).edit {
            putString(KEY_PROVIDER, provider.key)
            putString(KEY_ACCOUNT, accountName)
            remove(KEY_FOLDER_ID)
        }
    }

    /**
     * The sign-in to [kind] worked: that drive is the one save location from now on. What waited for the account is
     * uploaded, and a recordings folder that was set is moved to the drive (see [org.videolan.vlc.recording.RecordingLocation]).
     * Returns false, and changes nothing, when another drive is signed in already: only one can be.
     */
    fun completeLink(context: Context, kind: Provider, accountName: String?): Boolean {
        val app = context.applicationContext
        val current = provider(app)
        if (current != null && current != kind) return false
        setLinked(app, kind, accountName)
        CloudUploader.resumeWaiting(app)
        RecordingLocation.onCloudLinked(app)
        return true
    }

    /**
     * The sign-in to [kind] worked: it is made the save location ([completeLink]). Returns what to tell the user.
     * When another drive was signed in to in the meantime (two sign-ins were started), that one stays, and what this
     * sign-in stored is thrown away again.
     */
    fun finishLink(context: Context, kind: Provider, accountName: String?): String {
        val app = context.applicationContext
        // A folder that is set is moved to the drive, which the message says
        val hadFolder = RecordingSetup.hasFolder(app)
        if (!completeLink(app, kind, accountName)) {
            when (kind) {
                Provider.GOOGLE -> GoogleAuth.forget(app)
                Provider.MICROSOFT -> MicrosoftAuth.forget(app)
            }
            return app.getString(R.string.cloud_dvr_signout_first, provider(app)?.title.orEmpty())
        }
        return app.getString(if (hadFolder) R.string.cloud_dvr_linked_moving else R.string.cloud_dvr_linked, kind.title)
    }

    /**
     * Signs out of the account of this phone. What is already in the cloud stays there, and so do the recordings that were
     * not uploaded yet: they stay on this phone, and go to the next save location that the user chooses.
     */
    fun unlink(context: Context) {
        Settings.getInstance(context).edit {
            remove(KEY_PROVIDER)
            remove(KEY_ACCOUNT)
            remove(KEY_FOLDER_ID)
        }
        // The uploads that were queued or under way stop with the account, and so does the move of the recordings to it
        CloudUploader.cancelAll(context)
        RecordingLocation.onCloudUnlinked(context)
        GoogleAuth.forget(context)
        MicrosoftAuth.forget(context)
    }

    /** The id of the "EVLC DVR" folder, kept after the first time it was found or created */
    fun cachedFolderId(context: Context): String? = Settings.getInstance(context).getString(KEY_FOLDER_ID, null)?.takeIf { it.isNotEmpty() }

    fun cacheFolderId(context: Context, id: String?) {
        Settings.getInstance(context).edit { putString(KEY_FOLDER_ID, id) }
    }

    /**
     * A short random id of this installation, the same for as long as the app stays installed. It is kept with the
     * sign-in tokens, in the store that is locked with a key of this phone: when the settings of the app are restored
     * from a backup onto another phone, that phone does not get the id of the first one (two phones with one id would
     * overwrite the index file of each other) but makes its own.
     */
    fun deviceId(context: Context): String {
        TokenStore.get(context, KEY_DEVICE_ID)?.takeIf { it.isNotEmpty() }?.let { return it }
        val created = UUID.randomUUID().toString().replace("-", "").take(8)
        TokenStore.put(context, KEY_DEVICE_ID, created)
        return created
    }

    /** What the other phones show as "recorded on" */
    fun deviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    /** The name of the index file of this phone */
    fun indexName(context: Context): String = "$INDEX_PREFIX${deviceId(context)}.json"

    /** The object that talks to the linked service, null when none is linked */
    fun service(context: Context, kind: Provider? = provider(context)): CloudProvider? = when (kind) {
        Provider.GOOGLE -> GoogleDriveProvider(context.applicationContext)
        Provider.MICROSOFT -> OneDriveProvider(context.applicationContext)
        null -> null
    }
}

/** A cloud service answered with an error, or could not be reached */
open class CloudException(message: String, val code: Int = 0, cause: Throwable? = null) : IOException(message, cause)

/** The account has to be linked again, which only the user can do (the access was withdrawn or expired) */
class NeedsLinkException(val provider: CloudDvr.Provider) : CloudException("${provider.title} has to be linked again")

/** The account has no room left for the file: only the user can free some */
class CloudFullException(val provider: CloudDvr.Provider) : CloudException("${provider.title} is full", 507)
