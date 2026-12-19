package org.videolan.vlc.cloud

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Cloud DVR on OneDrive, through the Microsoft Graph. The folder is made inside the special folder of the app
 * (`/me/drive/special/approot`, "Apps/<name of the registration>" in OneDrive), which is all the permission
 * Files.ReadWrite.AppFolder gives access to.
 */
internal class OneDriveProvider(private val context: Context) : CloudProvider {

    override val kind = CloudDvr.Provider.MICROSOFT

    private companion object {
        const val GRAPH = "https://graph.microsoft.com/v1.0"
        const val JSON_UTF8 = "application/json; charset=UTF-8"

        /** The size of a piece of an upload: OneDrive wants a multiple of 320 KiB (32 of them is 10 MiB) */
        const val PIECE = 32L * 320 * 1024

        /** The pieces in a row after which OneDrive has still not moved on: the upload is given up (for now) instead of looping */
        const val MAX_STALLS = 3
    }

    /** The headers of a call to the Graph. Blocks: it may have to renew the access token. */
    private fun bearer(): Map<String, String> = mapOf("Authorization" to "Bearer ${MicrosoftAuth.accessToken(context)}")

    private fun check(reply: HttpReply, what: String) {
        if (reply.ok) return
        throw failure(reply, what)
    }

    private fun failure(reply: HttpReply, what: String): CloudException {
        if (reply.code == 401) return NeedsLinkException(kind)
        // 507 Insufficient Storage: the OneDrive of the user is full
        if (reply.code == 507) return CloudFullException(kind)
        return CloudException("OneDrive: could not $what (${reply.code}) ${errorMessage(reply)}", reply.code)
    }

    private fun errorMessage(reply: HttpReply): String = try {
        JSONObject(reply.text).optJSONObject("error")?.optString("message").orEmpty()
    } catch (e: Exception) {
        ""
    }

    override suspend fun accountName(): String? = withContext(Dispatchers.IO) {
        try {
            val reply = CloudHttp.request("GET", "$GRAPH/me", bearer())
            if (reply.ok) {
                val user = JSONObject(reply.text)
                val name = user.optString("userPrincipalName").ifEmpty { user.optString("mail") }.ifEmpty { user.optString("displayName") }
                name.ifEmpty { null }
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun ensureFolder(): String = withContext(Dispatchers.IO) {
        val folderUrl = "$GRAPH/me/drive/special/approot:/${Uri.encode(CloudDvr.FOLDER_NAME)}"
        val found = CloudHttp.request("GET", folderUrl, bearer())
        if (found.ok) {
            JSONObject(found.text).getString("id")
        } else {
            if (found.code != 404) check(found, "look for the folder ${CloudDvr.FOLDER_NAME}")
            // "fail": OneDrive never holds two items of the same name in a folder, so when two phones create it at the
            // same moment one of them is told it exists already and takes the folder of the other one
            val body = JSONObject()
                    .put("name", CloudDvr.FOLDER_NAME)
                    .put("folder", JSONObject())
                    .put("@microsoft.graph.conflictBehavior", "fail")
                    .toString().toByteArray(Charsets.UTF_8)
            val created = CloudHttp.request("POST", "$GRAPH/me/drive/special/approot/children", bearer() + ("Content-Type" to JSON_UTF8), body)
            if (created.ok) {
                JSONObject(created.text).getString("id")
            } else if (created.code == 409) {
                val again = CloudHttp.request("GET", folderUrl, bearer())
                check(again, "find the folder ${CloudDvr.FOLDER_NAME}")
                JSONObject(again.text).getString("id")
            } else {
                check(created, "create the folder ${CloudDvr.FOLDER_NAME}")
                throw CloudException("OneDrive: the folder ${CloudDvr.FOLDER_NAME} was not created")
            }
        }
    }

    override suspend fun readIndex(folderId: String): DvrIndex = withContext(Dispatchers.IO) {
        var merged = DvrIndex(emptyList())
        val listing = CloudHttp.request("GET", "$GRAPH/me/drive/items/$folderId/children?\$top=200", bearer())
        check(listing, "list the folder ${CloudDvr.FOLDER_NAME}")
        val items = JSONObject(listing.text).optJSONArray("value")
        if (items != null) {
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                if (!item.optString("name").startsWith(CloudDvr.INDEX_PREFIX)) continue
                val text = download(item)
                if (text != null) merged = merged.merge(DvrIndex.parse(text))
            }
        }
        merged
    }

    override suspend fun writeOwnIndex(folderId: String, name: String, index: DvrIndex) {
        withContext(Dispatchers.IO) {
            // A PUT replaces the file of that name, or creates it; only this phone writes this name
            val url = "$GRAPH/me/drive/items/$folderId:/${Uri.encode(name)}:/content"
            val reply = CloudHttp.request("PUT", url, bearer() + ("Content-Type" to "application/json"), index.toJson().toByteArray(Charsets.UTF_8))
            check(reply, "write $name")
        }
    }

    override suspend fun readStateFiles(folderId: String, prefix: String): List<String> = withContext(Dispatchers.IO) {
        val texts = ArrayList<String>()
        val listing = CloudHttp.request("GET", "$GRAPH/me/drive/items/$folderId/children?\$top=200", bearer())
        check(listing, "list the folder ${CloudDvr.FOLDER_NAME}")
        val items = JSONObject(listing.text).optJSONArray("value")
        if (items != null) {
            // OneDrive never holds two items of one name in a folder, so there is one file per phone
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                if (!item.optString("name").startsWith(prefix)) continue
                download(item)?.let { texts.add(it) }
            }
        }
        texts
    }

    override suspend fun writeStateFile(folderId: String, name: String, text: String) {
        withContext(Dispatchers.IO) {
            // A PUT replaces the file of that name, or creates it; only this phone writes this name
            val url = "$GRAPH/me/drive/items/$folderId:/${Uri.encode(name)}:/content"
            val reply = CloudHttp.request("PUT", url, bearer() + ("Content-Type" to "application/json"), text.toByteArray(Charsets.UTF_8))
            check(reply, "write $name")
        }
    }

    override suspend fun upload(folderId: String, name: String, source: UploadSource, onProgress: suspend (Long) -> Unit): String =
            withContext(Dispatchers.IO) {
                val total = source.size
                val itemUrl = "$GRAPH/me/drive/items/$folderId:/${Uri.encode(name)}"
                // A file of this name and size is in the folder already: an earlier attempt finished before it could say so
                val existing = CloudHttp.request("GET", "$itemUrl?select=id,size", bearer())
                if (existing.ok) {
                    val item = JSONObject(existing.text)
                    if (item.optLong("size", -1L) == total) return@withContext item.getString("id")
                } else if (existing.code != 404) {
                    throw failure(existing, "look for $name")
                }
                var session = UploadSessions.get(context, kind, name, total)
                var offset = 0L
                if (session != null) {
                    val state = sessionState(session)
                    if (state >= 0L) offset = state else session = null
                }
                if (session == null) {
                    session = startSession(itemUrl, name)
                    UploadSessions.put(context, kind, name, total, session)
                }
                val id = sendPieces(session, source, offset, onProgress)
                UploadSessions.remove(context, kind, name, total)
                id
            }

    override suspend fun remoteSize(remoteId: String): Long = withContext(Dispatchers.IO) {
        val reply = CloudHttp.request("GET", "$GRAPH/me/drive/items/$remoteId?select=id,size", bearer())
        if (reply.code == 404) {
            -1L
        } else {
            check(reply, "check the size of the upload")
            JSONObject(reply.text).optLong("size", -1L)
        }
    }

    /** Asks OneDrive to start an upload session for the file. It answers with the address that the pieces are sent to. */
    private fun startSession(itemUrl: String, name: String): String {
        // "replace": the name of a file only exists once per phone, so a file of that name is an earlier attempt
        val item = JSONObject().put("@microsoft.graph.conflictBehavior", "replace").put("name", name)
        val body = JSONObject().put("item", item).toString().toByteArray(Charsets.UTF_8)
        val reply = CloudHttp.request("POST", "$itemUrl:/createUploadSession", bearer() + ("Content-Type" to JSON_UTF8), body)
        check(reply, "start the upload of $name")
        return JSONObject(reply.text).getString("uploadUrl")
    }

    /** What OneDrive holds of the upload at [session]: the first byte that it still wants, or -1 when the session is gone. It takes no access token. */
    private fun sessionState(session: String): Long {
        val reply = CloudHttp.request("GET", session)
        if (reply.code == 404 || reply.code == 410) return -1L
        if (!reply.ok) throw failure(reply, "check the upload")
        return nextStart(JSONObject(reply.text))
    }

    /** "nextExpectedRanges": ["26-"] means that OneDrive has the first 26 bytes; nothing in the answer means none */
    private fun nextStart(answer: JSONObject): Long {
        val ranges = answer.optJSONArray("nextExpectedRanges") ?: return 0L
        if (ranges.length() == 0) return 0L
        return ranges.optString(0).substringBefore('-').toLongOrNull() ?: 0L
    }

    /** Sends what is left of [source] to the upload session, one piece at a time, and returns the id of the finished file */
    private suspend fun sendPieces(session: String, source: UploadSource, start: Long, onProgress: suspend (Long) -> Unit): String {
        val total = source.size
        var offset = start
        var stalls = 0
        var itemId: String? = null
        onProgress(offset)
        while (itemId == null) {
            // Cancelling the work (the Wi-Fi went away, the user stopped it) takes effect between two pieces
            currentCoroutineContext().ensureActive()
            val left = total - offset
            if (left <= 0L) throw CloudException("OneDrive: the upload did not finish")
            val length = minOf(PIECE, left).toInt()
            val range = "bytes $offset-${offset + length - 1}/$total"
            val reply = CloudHttp.putPiece(session, mapOf("Content-Range" to range), source, offset, length)
            var next = offset
            when {
                reply.code == 200 || reply.code == 201 -> itemId = JSONObject(reply.text).getString("id")
                reply.code == 202 -> next = nextStart(JSONObject(reply.text))
                // 416: OneDrive already has some of this piece (an earlier try got through): ask where it stands
                reply.code == 416 -> {
                    next = sessionState(session)
                    if (next < 0L) throw CloudException("OneDrive: the upload session is gone", 404)
                }
                else -> throw failure(reply, "upload a piece")
            }
            if (itemId == null) {
                if (next <= offset) {
                    stalls++
                    if (stalls >= MAX_STALLS) throw CloudException("OneDrive: the upload does not move on")
                } else {
                    stalls = 0
                }
                offset = next
                onProgress(offset)
            }
        }
        return checkNotNull(itemId)
    }

    /**
     * The text of a file of the folder. The listing holds a temporary address for each file, which is used as it is
     * (it must not get the access token); a file without one is asked for.
     */
    private fun download(item: JSONObject): String? {
        var address = item.optString("@microsoft.graph.downloadUrl")
        if (address.isEmpty()) {
            val asked = CloudHttp.request("GET", "$GRAPH/me/drive/items/${item.getString("id")}/content", bearer())
            if (asked.ok) return asked.text
            address = asked.header("location").orEmpty()
        }
        if (address.isEmpty()) return null
        val reply = CloudHttp.request("GET", address)
        return if (reply.ok) reply.text else null
    }
}
