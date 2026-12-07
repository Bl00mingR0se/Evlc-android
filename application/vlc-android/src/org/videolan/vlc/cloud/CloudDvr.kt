package org.videolan.vlc.cloud

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import org.videolan.tools.Settings
import java.io.IOException
import java.util.UUID

/**
 * Cloud DVR: the finished recordings are also copied to a folder called "EVLC DVR" in the Google Drive or the OneDrive
 * of the user, with an index of what is in it, so that E-VLC on another phone with the same account finds and plays
 * the same library. This object holds the settings and the names that every phone has to agree on.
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

    // The first two keys are the keys of the switches in res/xml/preferences_cloud_dvr.xml; the settings screen
    // watches the next two to show which account is linked
    const val KEY_ENABLED = "cloud_dvr_enabled"
    const val KEY_WIFI_ONLY = "cloud_dvr_wifi_only"
    const val KEY_PROVIDER = "cloud_dvr_provider"
    const val KEY_ACCOUNT = "cloud_dvr_account_name"
    private const val KEY_DEVICE_ID = "cloud_dvr_device_id"
    private const val KEY_FOLDER_ID = "cloud_dvr_folder_id"

    /** True when the user turned Cloud DVR on */
    fun isEnabled(context: Context): Boolean = Settings.getInstance(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        Settings.getInstance(context).edit { putBoolean(KEY_ENABLED, enabled) }
        // Signed in again: the recordings that waited for that are uploaded now
        if (enabled) CloudUploader.resumeWaiting(context)
    }

    /** True when the uploads wait for a Wi-Fi connection (the default: a recording is large) */
    fun wifiOnly(context: Context): Boolean = Settings.getInstance(context).getBoolean(KEY_WIFI_ONLY, true)

    /** The service the user linked, null when none */
    fun provider(context: Context): Provider? = Provider.fromKey(Settings.getInstance(context).getString(KEY_PROVIDER, null))

    /** The name of the linked account, as far as the service tells it */
    fun accountName(context: Context): String? = Settings.getInstance(context).getString(KEY_ACCOUNT, null)?.takeIf { it.isNotEmpty() }

    /** An account is linked, whether or not Cloud DVR is turned on */
    fun isLinked(context: Context): Boolean = provider(context) != null

    /** Cloud DVR is on and an account is linked: the recordings are uploaded */
    fun isReady(context: Context): Boolean = isEnabled(context) && isLinked(context)

    fun setLinked(context: Context, provider: Provider, accountName: String?) {
        Settings.getInstance(context).edit {
            putString(KEY_PROVIDER, provider.key)
            putString(KEY_ACCOUNT, accountName)
            remove(KEY_FOLDER_ID)
        }
    }

    /** Forgets the account of this phone. What is already in the cloud stays there. */
    fun unlink(context: Context) {
        Settings.getInstance(context).edit {
            remove(KEY_PROVIDER)
            remove(KEY_ACCOUNT)
            remove(KEY_FOLDER_ID)
            putBoolean(KEY_ENABLED, false)
        }
        // The uploads that were queued or under way stop with the account
        CloudUploader.cancelAll(context)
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
