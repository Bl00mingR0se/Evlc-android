package org.videolan.vlc.cloud

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.videolan.vlc.BuildConfig
import java.util.UUID

/**
 * What Google answers when a sign-in is started.
 * @property userCode the short code the user types on the Google page, for example "ABCD-EFGH"
 * @property verificationUrl the page where the code is typed
 */
class GoogleDeviceCode(
        val deviceCode: String,
        val userCode: String,
        val verificationUrl: String,
        val expiresInSeconds: Int,
        val intervalSeconds: Int
)

/**
 * The sign-in with a Google account, for Google Drive: the flow that Google made for TVs and other devices without a
 * good browser ("OAuth 2.0 for TV and Limited-Input Device Applications"). The app shows a short code, the user types it
 * at google.com/device on any device, chooses the account and allows access, and the app, which asks Google every few
 * seconds meanwhile, receives its tokens. It needs no Google library, no Google Play services and no redirect address.
 *
 * It needs the client ID and the client secret of an OAuth client of the type "TVs and Limited Input devices" in the
 * Google Cloud project, in the Gradle properties `evlcGoogleClientId` and `evlcGoogleClientSecret` (see the notes of the
 * project). For this kind of app Google does not treat the secret as confidential; it is only kept out of the source
 * files. Without them Google Drive can't be linked.
 */
object GoogleAuth {

    /** Access to the files that the app creates, and to nothing else in the Drive of the user */
    const val SCOPE = "https://www.googleapis.com/auth/drive.file"

    private const val DEVICE_CODE_URL = "https://oauth2.googleapis.com/device/code"
    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"

    private const val T_ACCESS = "g_access"
    private const val T_EXPIRES = "g_expires"
    private const val T_REFRESH = "g_refresh"

    /** The client ID of the OAuth client in the Google Cloud project, empty when the build has none */
    val clientId: String get() = BuildConfig.GOOGLE_CLIENT_ID

    private val clientSecret: String get() = BuildConfig.GOOGLE_CLIENT_SECRET

    val isConfigured: Boolean get() = clientId.isNotBlank() && clientSecret.isNotBlank()

    /**
     * Starts a sign-in: Google gives the code to show to the user.
     * @throws CloudException when Google refuses (wrong client, no network)
     */
    suspend fun requestCode(): GoogleDeviceCode = withContext(Dispatchers.IO) {
        val reply = CloudHttp.request("POST", DEVICE_CODE_URL, FORM_HEADERS, formBody("client_id" to clientId, "scope" to SCOPE))
        if (!reply.ok) throw refused(reply)
        val json = JSONObject(reply.text)
        val page = json.optString("verification_url").ifEmpty { json.optString("verification_uri") }
        GoogleDeviceCode(
                deviceCode = json.getString("device_code"),
                userCode = json.getString("user_code"),
                verificationUrl = page.ifEmpty { "https://www.google.com/device" },
                expiresInSeconds = json.optInt("expires_in", 1800),
                intervalSeconds = json.optInt("interval", 5)
        )
    }

    /**
     * Waits until the user has typed the code and allowed access, and keeps the tokens: when it returns, the account is
     * linked. Cancel the coroutine to stop waiting.
     * @throws CloudException when the user refused, the code ran out, or Google answered with an error
     */
    suspend fun waitForSignIn(context: Context, code: GoogleDeviceCode) {
        val app = context.applicationContext
        var interval = maxOf(code.intervalSeconds, 5)
        val deadline = System.currentTimeMillis() + code.expiresInSeconds * 1000L
        while (true) {
            delay(interval * 1000L)
            if (System.currentTimeMillis() > deadline) throw CloudException("The code ran out. Start the sign-in again.")
            val reply = withContext(Dispatchers.IO) {
                CloudHttp.request("POST", TOKEN_URL, FORM_HEADERS, formBody(
                        "client_id" to clientId,
                        "client_secret" to clientSecret,
                        "device_code" to code.deviceCode,
                        "grant_type" to DEVICE_GRANT
                ))
            }
            if (reply.ok) {
                val tokens = JSONObject(reply.text)
                withContext(Dispatchers.IO) { store(app, tokens) }
                return
            }
            // 428 "authorization_pending": the user has not finished yet. "slow_down": Google wants fewer requests.
            when (errorCode(reply)) {
                "authorization_pending" -> Unit
                "slow_down", "rate_limit_exceeded" -> interval += 5
                "access_denied" -> throw CloudException("Access was not allowed on the Google page")
                else -> throw refused(reply)
            }
        }
    }

    /**
     * An access token for the Google Drive API, renewed with the refresh token when the one in hand has run out. Blocks.
     * @throws NeedsLinkException when there is no refresh token or Google no longer accepts it
     */
    fun accessToken(context: Context): String {
        val cached = TokenStore.get(context, T_ACCESS)
        val expiresAt = TokenStore.get(context, T_EXPIRES)?.toLongOrNull() ?: 0L
        if (cached != null && System.currentTimeMillis() < expiresAt - 60_000L) return cached
        val refresh = TokenStore.get(context, T_REFRESH) ?: throw NeedsLinkException(CloudDvr.Provider.GOOGLE)
        val reply = CloudHttp.request("POST", TOKEN_URL, FORM_HEADERS, formBody(
                "client_id" to clientId,
                "client_secret" to clientSecret,
                "refresh_token" to refresh,
                "grant_type" to "refresh_token"
        ))
        if (!reply.ok) {
            // "invalid_grant": the refresh token ran out (in a project that is still in "Testing" they last seven days)
            // or the user withdrew the access: only a new sign-in helps
            if (errorCode(reply) == "invalid_grant") throw NeedsLinkException(CloudDvr.Provider.GOOGLE)
            throw refused(reply)
        }
        val tokens = JSONObject(reply.text)
        store(context, tokens)
        return tokens.getString("access_token")
    }

    /** Throws away the tokens of this phone */
    fun forget(context: Context) {
        for (name in listOf(T_ACCESS, T_EXPIRES, T_REFRESH)) TokenStore.remove(context, name)
    }

    private fun store(context: Context, tokens: JSONObject) {
        TokenStore.put(context, T_ACCESS, tokens.getString("access_token"))
        // A refresh only brings a new access token: the refresh token stays the one that is kept
        val refresh = tokens.optString("refresh_token")
        if (refresh.isNotEmpty()) TokenStore.put(context, T_REFRESH, refresh)
        val expiresAt = System.currentTimeMillis() + tokens.optLong("expires_in", 3600L) * 1000L
        TokenStore.put(context, T_EXPIRES, expiresAt.toString())
    }

    private fun errorCode(reply: HttpReply): String = try {
        JSONObject(reply.text).optString("error")
    } catch (e: Exception) {
        ""
    }

    private fun refused(reply: HttpReply): CloudException {
        val detail = try {
            val json = JSONObject(reply.text)
            json.optString("error_description").ifEmpty { json.optString("error") }
        } catch (e: Exception) {
            ""
        }
        return CloudException("Google refused the sign-in (${reply.code}): $detail", reply.code)
    }
}

/**
 * Cloud DVR on Google Drive, through the Drive API v3. With the scope [GoogleAuth.SCOPE] the app only sees the files it
 * created itself, which are the ones of Cloud DVR: that is also why the folder is found by its name, and not by a path.
 */
internal class GoogleDriveProvider(private val context: Context) : CloudProvider {

    override val kind = CloudDvr.Provider.GOOGLE

    private companion object {
        const val API = "https://www.googleapis.com/drive/v3"
        const val UPLOAD = "https://www.googleapis.com/upload/drive/v3"
        const val FOLDER_MIME = "application/vnd.google-apps.folder"
        const val JSON_MIME = "application/json"
        const val JSON_UTF8 = "application/json; charset=UTF-8"
        const val VIDEO_MIME = "video/mp2t"

        /** The size of a piece of an upload: Drive wants a multiple of 256 KiB (only the last piece may be smaller) */
        const val PIECE = 8L * 1024 * 1024

        /** The pieces in a row after which Drive has still not moved on: the upload is given up (for now) instead of looping */
        const val MAX_STALLS = 3
    }

    /** An access token of the linked account; it may have to renew it, which is a network call */
    private suspend fun freshToken(): String = withContext(Dispatchers.IO) { GoogleAuth.accessToken(context) }

    private fun bearer(access: String): Map<String, String> = mapOf("Authorization" to "Bearer $access")

    private fun check(reply: HttpReply, what: String) {
        if (reply.ok) return
        throw failure(reply, what)
    }

    private fun failure(reply: HttpReply, what: String): CloudException {
        if (reply.code == 401) return NeedsLinkException(kind)
        if (reply.code == 403 && reply.text.contains("storageQuotaExceeded")) return CloudFullException(kind)
        return CloudException("Google Drive: could not $what (${reply.code}) ${errorMessage(reply)}", reply.code)
    }

    private fun errorMessage(reply: HttpReply): String = try {
        JSONObject(reply.text).optJSONObject("error")?.optString("message").orEmpty()
    } catch (e: Exception) {
        ""
    }

    override suspend fun accountName(): String? {
        val access = try {
            freshToken()
        } catch (e: CloudException) {
            return null
        }
        return withContext(Dispatchers.IO) {
            try {
                val reply = CloudHttp.request("GET", "$API/about?fields=${Uri.encode("user(displayName,emailAddress)")}", bearer(access))
                if (reply.ok) {
                    val user = JSONObject(reply.text).optJSONObject("user")
                    val name = user?.optString("emailAddress").orEmpty().ifEmpty { user?.optString("displayName").orEmpty() }
                    name.ifEmpty { null }
                } else {
                    null
                }
            } catch (e: Exception) {
                null
            }
        }
    }

    override suspend fun ensureFolder(): String {
        val access = freshToken()
        return withContext(Dispatchers.IO) {
            val query = "name = '${CloudDvr.FOLDER_NAME}' and mimeType = '$FOLDER_MIME' and trashed = false"
            val existing = firstId(list(access, query, "createdTime"))
            if (existing != null) {
                existing
            } else {
                val created = createFolder(access)
                // Phones that link at the same moment can each have made the folder: all of them use the oldest one,
                // and the others remove the one they made
                val oldest = firstId(list(access, query, "createdTime")) ?: created
                if (oldest != created) deleteFile(access, created)
                oldest
            }
        }
    }

    override suspend fun readIndex(folderId: String): DvrIndex {
        val access = freshToken()
        return withContext(Dispatchers.IO) {
            var merged = DvrIndex(emptyList())
            // The list is newest first; the oldest are read first, so that the newest version of an entry is the one kept
            for (file in indexFiles(access, folderId).asReversed()) {
                val reply = CloudHttp.request("GET", "$API/files/${file.getString("id")}?alt=media", bearer(access))
                if (reply.ok) merged = merged.merge(DvrIndex.parse(reply.text))
            }
            merged
        }
    }

    override suspend fun writeOwnIndex(folderId: String, name: String, index: DvrIndex) {
        val access = freshToken()
        withContext(Dispatchers.IO) {
            val created = createJsonFile(access, folderId, name, index.toJson())
            // Only this phone writes this name, so any other file with it is an older version: those are removed
            for (file in indexFiles(access, folderId)) {
                val id = file.getString("id")
                if (file.optString("name") == name && id != created) deleteFile(access, id)
            }
        }
    }

    override suspend fun readStateFiles(folderId: String, prefix: String): List<String> {
        val access = freshToken()
        return withContext(Dispatchers.IO) {
            val texts = ArrayList<String>()
            // The list is newest first, so the first file of a name is the current one; a second one of the same name is an
            // earlier version that was not removed yet (a write that was cut off)
            val seen = HashSet<String>()
            for (file in indexFiles(access, folderId, prefix)) {
                if (!seen.add(file.optString("name"))) continue
                val reply = CloudHttp.request("GET", "$API/files/${file.getString("id")}?alt=media", bearer(access))
                if (reply.ok) texts.add(reply.text)
            }
            texts
        }
    }

    override suspend fun writeStateFile(folderId: String, name: String, text: String) {
        val access = freshToken()
        withContext(Dispatchers.IO) {
            val created = createJsonFile(access, folderId, name, text)
            // Only this phone writes this name, so any other file with it is an older version: those are removed
            val same = filesNamed(access, folderId, name)
            for (i in 0 until same.length()) {
                val id = same.getJSONObject(i).getString("id")
                if (id != created) deleteFile(access, id)
            }
        }
    }

    override suspend fun upload(folderId: String, name: String, source: UploadSource, onProgress: suspend (Long) -> Unit): String {
        val total = source.size
        val access = freshToken()
        return withContext(Dispatchers.IO) {
            // A file of this name and size is in the folder already: an earlier attempt finished before it could say so
            val existing = findFile(access, folderId, name)
            if (existing != null && existing.optLong("size", -1L) == total) return@withContext existing.getString("id")
            var session = UploadSessions.get(context, kind, name, total)
            var offset = 0L
            if (session != null) {
                val state = sessionState(session, total)
                if (state.id != null) {
                    UploadSessions.remove(context, kind, name, total)
                    return@withContext state.id
                }
                if (state.offset >= 0L) offset = state.offset else session = null
            }
            if (session == null) {
                session = startSession(access, folderId, name, total)
                UploadSessions.put(context, kind, name, total, session)
            }
            val id = sendPieces(session, source, offset, onProgress)
            UploadSessions.remove(context, kind, name, total)
            id
        }
    }

    override suspend fun remoteSize(remoteId: String): Long {
        val access = freshToken()
        return withContext(Dispatchers.IO) {
            val reply = CloudHttp.request("GET", "$API/files/$remoteId?fields=size", bearer(access))
            if (reply.code == 404) {
                -1L
            } else {
                check(reply, "check the size of the upload")
                // Drive writes the size as text
                JSONObject(reply.text).optLong("size", -1L)
            }
        }
    }

    /** Where a resumable upload stands: [offset] bytes are in Drive, or the file is complete ([id]), or the session is gone ([offset] is -1) */
    private class UploadState(val offset: Long, val id: String?)

    /** Asks Drive to start a resumable upload. It answers with the address that the pieces are sent to. */
    private fun startSession(access: String, folderId: String, name: String, total: Long): String {
        val metadata = JSONObject().put("name", name).put("parents", JSONArray().put(folderId)).put("mimeType", VIDEO_MIME)
        val headers = bearer(access) + mapOf(
                "Content-Type" to JSON_UTF8,
                "X-Upload-Content-Type" to VIDEO_MIME,
                "X-Upload-Content-Length" to total.toString()
        )
        val reply = CloudHttp.request("POST", "$UPLOAD/files?uploadType=resumable&fields=id", headers, metadata.toString().toByteArray(Charsets.UTF_8))
        check(reply, "start the upload of $name")
        return reply.header("location") ?: throw CloudException("Google Drive gave no address to upload to")
    }

    /** What Drive holds of the upload at [session]. The address of a session is its key: it takes no access token. */
    private fun sessionState(session: String, total: Long): UploadState {
        val reply = CloudHttp.request("PUT", session, mapOf("Content-Range" to "bytes */$total"), ByteArray(0))
        return when {
            reply.code == 200 || reply.code == 201 -> UploadState(total, JSONObject(reply.text).getString("id"))
            reply.code == 308 -> UploadState(received(reply), null)
            reply.code == 404 || reply.code == 410 -> UploadState(-1L, null)
            else -> throw failure(reply, "check the upload")
        }
    }

    /** How much Drive has, from its "308 Resume Incomplete" answer: "Range: bytes=0-42" is 43 bytes, no Range header is none */
    private fun received(reply: HttpReply): Long {
        val range = reply.header("range") ?: return 0L
        val last = range.substringAfter('-', "").trim().toLongOrNull() ?: return 0L
        return last + 1L
    }

    /** Sends what is left of [source] to the upload session, one piece at a time, and returns the id of the finished file */
    private suspend fun sendPieces(session: String, source: UploadSource, start: Long, onProgress: suspend (Long) -> Unit): String {
        val total = source.size
        var offset = start
        var stalls = 0
        var fileId: String? = null
        onProgress(offset)
        while (fileId == null) {
            // Cancelling the work (the Wi-Fi went away, the user stopped it) takes effect between two pieces
            currentCoroutineContext().ensureActive()
            val left = total - offset
            if (left <= 0L) throw CloudException("Google Drive: the upload did not finish")
            val length = minOf(PIECE, left).toInt()
            val range = "bytes $offset-${offset + length - 1}/$total"
            val reply = CloudHttp.putPiece(session, mapOf("Content-Range" to range), source, offset, length)
            var next = offset
            when {
                reply.code == 200 || reply.code == 201 -> fileId = JSONObject(reply.text).getString("id")
                reply.code == 308 -> next = received(reply)
                else -> throw failure(reply, "upload a piece")
            }
            if (fileId == null) {
                if (next <= offset) {
                    stalls++
                    if (stalls >= MAX_STALLS) throw CloudException("Google Drive: the upload does not move on")
                } else {
                    stalls = 0
                }
                offset = next
                onProgress(offset)
            }
        }
        return checkNotNull(fileId)
    }

    /** The newest file of that name in the folder, as the Drive API describes it, or null */
    private fun findFile(access: String, folderId: String, name: String): JSONObject? {
        val files = filesNamed(access, folderId, name)
        return if (files.length() > 0) files.getJSONObject(0) else null
    }

    /** The files of that name in the folder, newest first, as a Drive API list */
    private fun filesNamed(access: String, folderId: String, name: String): JSONArray {
        val escaped = name.replace("\\", "\\\\").replace("'", "\\'")
        return list(access, "'$folderId' in parents and name = '$escaped' and trashed = false", "createdTime desc")
    }

    /** The files that match [query], as a Drive API list: id, name, creation time and size of each */
    private fun list(access: String, query: String, orderBy: String): JSONArray {
        val url = "$API/files?q=${Uri.encode(query)}&orderBy=${Uri.encode(orderBy)}&pageSize=100&spaces=drive" +
                "&fields=${Uri.encode("files(id,name,createdTime,size)")}"
        val reply = CloudHttp.request("GET", url, bearer(access))
        check(reply, "list the files")
        return JSONObject(reply.text).optJSONArray("files") ?: JSONArray()
    }

    private fun firstId(files: JSONArray): String? = if (files.length() > 0) files.getJSONObject(0).getString("id") else null

    /** The files in the folder that one phone writes each (its index file, its sync manifest): its JSON files whose name starts with [prefix], the newest first */
    private fun indexFiles(access: String, folderId: String, prefix: String = CloudDvr.INDEX_PREFIX): List<JSONObject> {
        val files = list(access, "'$folderId' in parents and mimeType = '$JSON_MIME' and trashed = false", "createdTime desc")
        val found = ArrayList<JSONObject>()
        for (i in 0 until files.length()) {
            val file = files.getJSONObject(i)
            if (file.optString("name").startsWith(prefix)) found.add(file)
        }
        return found
    }

    private fun createFolder(access: String): String {
        val body = JSONObject().put("name", CloudDvr.FOLDER_NAME).put("mimeType", FOLDER_MIME).toString().toByteArray(Charsets.UTF_8)
        val reply = CloudHttp.request("POST", "$API/files?fields=id", bearer(access) + ("Content-Type" to JSON_UTF8), body)
        check(reply, "create the folder ${CloudDvr.FOLDER_NAME}")
        return JSONObject(reply.text).getString("id")
    }

    /** Creates a small JSON file in the folder, with its content, in one request */
    private fun createJsonFile(access: String, folderId: String, name: String, content: String): String {
        val boundary = "evlc" + UUID.randomUUID().toString().replace("-", "")
        val metadata = JSONObject().put("name", name).put("parents", JSONArray().put(folderId)).put("mimeType", JSON_MIME).toString()
        val body = "--$boundary\r\nContent-Type: $JSON_UTF8\r\n\r\n$metadata\r\n" +
                "--$boundary\r\nContent-Type: $JSON_UTF8\r\n\r\n$content\r\n--$boundary--"
        val headers = bearer(access) + ("Content-Type" to "multipart/related; boundary=$boundary")
        val reply = CloudHttp.request("POST", "$UPLOAD/files?uploadType=multipart&fields=id", headers, body.toByteArray(Charsets.UTF_8))
        check(reply, "write $name")
        return JSONObject(reply.text).getString("id")
    }

    private fun deleteFile(access: String, id: String) {
        val reply = CloudHttp.request("DELETE", "$API/files/$id", bearer(access))
        if (reply.code != 404) check(reply, "delete a file that is no longer needed")
    }
}
