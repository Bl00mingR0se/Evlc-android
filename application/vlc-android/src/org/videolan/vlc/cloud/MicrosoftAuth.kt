package org.videolan.vlc.cloud

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import org.videolan.vlc.BuildConfig
import java.net.URLEncoder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The sign-in with a Microsoft account, for OneDrive: the authorization code flow with PKCE, done in the browser of the
 * phone. Microsoft sends the browser back to [redirectUri], which [MicrosoftAuthActivity] receives.
 *
 * It needs the application (client) ID of an app registered in Microsoft Entra, in the Gradle property
 * `evlcMicrosoftClientId` (see the notes of the project). Without it OneDrive can't be linked.
 */
object MicrosoftAuth {

    // "consumers": a personal Microsoft account. The permission Files.ReadWrite.AppFolder, which keeps the app to its own
    // folder in OneDrive, only exists for those accounts.
    private const val AUTHORITY = "https://login.microsoftonline.com/consumers/oauth2/v2.0"
    private const val SCOPES = "User.Read Files.ReadWrite.AppFolder offline_access"

    private const val T_ACCESS = "ms_access"
    private const val T_EXPIRES = "ms_expires"
    private const val T_REFRESH = "ms_refresh"
    private const val T_VERIFIER = "ms_verifier"
    private const val T_STATE = "ms_state"

    /** The application (client) ID of the registration in Microsoft Entra, empty when the build has none */
    val clientId: String get() = BuildConfig.MS_CLIENT_ID

    val isConfigured: Boolean get() = clientId.isNotBlank()

    /**
     * Where Microsoft sends the browser back to: msauth://package/hash, the hash being the Base64 of the SHA-1 of the
     * signing certificate of the app, URL-encoded. It has to be one of the redirect URIs of the registration in Entra
     * (the Android platform of the registration makes exactly this address from the package name and the hash).
     */
    fun redirectUri(context: Context): String = "msauth://${context.packageName}/${Uri.encode(signatureHash(context))}"

    /** The signing certificate of this app, as the bytes that the Android platform keeps of it */
    @Suppress("DEPRECATION")
    private fun signingCertificate(context: Context): ByteArray {
        val packageManager = context.packageManager
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners
        } else {
            packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
        }
        val first = signatures?.firstOrNull() ?: throw CloudException("The signature of the app can't be read")
        return first.toByteArray()
    }

    /** The Base64 of the SHA-1 of the signing certificate of this app: the "signature hash" of the Android platform in Entra */
    fun signatureHash(context: Context): String =
            Base64.encodeToString(MessageDigest.getInstance("SHA-1").digest(signingCertificate(context)), Base64.NO_WRAP)

    /** The SHA-1 fingerprint of the signing certificate of this app, written the way the keytool tool shows it (hex pairs and colons) */
    fun certificateSha1(context: Context): String =
            MessageDigest.getInstance("SHA-1").digest(signingCertificate(context)).joinToString(":") { "%02X".format(it) }

    /** The page where the user signs in. Open it in the browser; the answer comes back to [MicrosoftAuthActivity]. */
    fun authorizeUri(context: Context): Uri {
        val verifier = randomText(48)
        val state = randomText(16)
        TokenStore.put(context, T_VERIFIER, verifier)
        TokenStore.put(context, T_STATE, state)
        val challenge = Base64.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        return Uri.parse("$AUTHORITY/authorize").buildUpon()
                .appendQueryParameter("client_id", clientId)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("redirect_uri", redirectUri(context))
                .appendQueryParameter("response_mode", "query")
                .appendQueryParameter("scope", SCOPES)
                .appendQueryParameter("state", state)
                .appendQueryParameter("code_challenge", challenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("prompt", "select_account")
                .build()
    }

    /**
     * Completes the sign-in with the address the browser came back to: the code in it is exchanged for the tokens.
     * @throws CloudException when Microsoft sent an error, or the answer does not belong to a sign-in this app started
     */
    fun finish(context: Context, redirect: Uri) {
        val error = redirect.getQueryParameter("error")
        if (error != null) {
            throw CloudException("Microsoft: $error ${redirect.getQueryParameter("error_description").orEmpty()}".trim())
        }
        val code = redirect.getQueryParameter("code") ?: throw CloudException("Microsoft did not send a code")
        val expectedState = TokenStore.get(context, T_STATE)
        val verifier = TokenStore.get(context, T_VERIFIER)
        if (expectedState == null || verifier == null || redirect.getQueryParameter("state") != expectedState) {
            throw CloudException("The answer does not belong to a sign-in that this app started")
        }
        TokenStore.remove(context, T_STATE)
        TokenStore.remove(context, T_VERIFIER)
        val tokens = tokenRequest(
                "client_id" to clientId,
                "grant_type" to "authorization_code",
                "code" to code,
                "redirect_uri" to redirectUri(context),
                "code_verifier" to verifier,
                "scope" to SCOPES
        )
        store(context, tokens)
    }

    /**
     * An access token for the Microsoft Graph, renewed with the refresh token when the one in hand has run out. Blocks.
     * @throws NeedsLinkException when there is no refresh token or Microsoft no longer accepts it
     */
    fun accessToken(context: Context): String {
        val cached = TokenStore.get(context, T_ACCESS)
        val expiresAt = TokenStore.get(context, T_EXPIRES)?.toLongOrNull() ?: 0L
        if (cached != null && System.currentTimeMillis() < expiresAt - 60_000L) return cached
        val refresh = TokenStore.get(context, T_REFRESH) ?: throw NeedsLinkException(CloudDvr.Provider.MICROSOFT)
        val tokens = try {
            tokenRequest(
                    "client_id" to clientId,
                    "grant_type" to "refresh_token",
                    "refresh_token" to refresh,
                    "scope" to SCOPES
            )
        } catch (e: CloudException) {
            // 400 and 401: the refresh token ran out or was withdrawn, only a new sign-in helps
            if (e.code == 400 || e.code == 401) throw NeedsLinkException(CloudDvr.Provider.MICROSOFT)
            throw e
        }
        store(context, tokens)
        return tokens.getString("access_token")
    }

    /** Throws away the tokens of this phone */
    fun forget(context: Context) {
        for (name in listOf(T_ACCESS, T_EXPIRES, T_REFRESH, T_VERIFIER, T_STATE)) TokenStore.remove(context, name)
    }

    private fun tokenRequest(vararg form: Pair<String, String>): JSONObject {
        val reply = CloudHttp.request("POST", "$AUTHORITY/token", FORM_HEADERS, formBody(*form))
        if (!reply.ok) {
            val detail = try {
                JSONObject(reply.text).optString("error_description").ifEmpty { JSONObject(reply.text).optString("error") }
            } catch (e: Exception) {
                ""
            }
            throw CloudException("Microsoft refused the sign-in (${reply.code}): $detail", reply.code)
        }
        return JSONObject(reply.text)
    }

    private fun store(context: Context, tokens: JSONObject) {
        TokenStore.put(context, T_ACCESS, tokens.getString("access_token"))
        val refresh = tokens.optString("refresh_token")
        if (refresh.isNotEmpty()) TokenStore.put(context, T_REFRESH, refresh)
        val expiresAt = System.currentTimeMillis() + tokens.optLong("expires_in", 3600L) * 1000L
        TokenStore.put(context, T_EXPIRES, expiresAt.toString())
    }

    /** Random text made of letters, digits, "-" and "_" */
    private fun randomText(bytes: Int): String {
        val data = ByteArray(bytes)
        SecureRandom().nextBytes(data)
        return Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}

/** Keeps the tokens of the cloud services encrypted, with a key that never leaves the Android keystore */
internal object TokenStore {

    private const val KEY_ALIAS = "evlc_cloud_dvr"
    private const val PREFS = "evlc_cloud_dvr_tokens"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_SIZE = 12

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        val existing = store.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
        )
        return generator.generateKey()
    }

    fun put(context: Context, name: String, value: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val packed = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(name, Base64.encodeToString(packed, Base64.NO_WRAP))
                .apply()
    }

    /** The value, or null when there is none or it can't be decrypted (the key is gone: the account has to be linked again) */
    fun get(context: Context, name: String): String? {
        val text = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(name, null) ?: return null
        return try {
            val packed = Base64.decode(text, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, packed, 0, IV_SIZE))
            String(cipher.doFinal(packed, IV_SIZE, packed.size - IV_SIZE), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    fun remove(context: Context, name: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(name).apply()
    }

    /** Removes every value whose name starts with [prefix] */
    fun removeAll(context: Context, prefix: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        for (name in prefs.all.keys) {
            if (name.startsWith(prefix)) editor.remove(name)
        }
        editor.apply()
    }
}
