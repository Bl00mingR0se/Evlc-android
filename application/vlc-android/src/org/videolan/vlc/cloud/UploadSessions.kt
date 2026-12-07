package org.videolan.vlc.cloud

import android.content.Context

/**
 * The address of the upload that is under way for a recording (the "resumable upload session" of Google Drive and the
 * "upload session" of OneDrive), so that the next attempt goes on where the last one stopped instead of starting over.
 * The address is a key to the upload: it is kept encrypted, like the sign-in tokens.
 */
internal object UploadSessions {

    const val PREFIX = "up_"

    private fun key(kind: CloudDvr.Provider, name: String, size: Long) = "$PREFIX${kind.key}_${size}_$name"

    fun get(context: Context, kind: CloudDvr.Provider, name: String, size: Long): String? =
            TokenStore.get(context, key(kind, name, size))

    fun put(context: Context, kind: CloudDvr.Provider, name: String, size: Long, address: String) {
        TokenStore.put(context, key(kind, name, size), address)
    }

    fun remove(context: Context, kind: CloudDvr.Provider, name: String, size: Long) {
        TokenStore.remove(context, key(kind, name, size))
    }

    /** Forgets all of them: the uploads were stopped, or the account was signed out of */
    fun clear(context: Context) {
        TokenStore.removeAll(context, PREFIX)
    }
}
