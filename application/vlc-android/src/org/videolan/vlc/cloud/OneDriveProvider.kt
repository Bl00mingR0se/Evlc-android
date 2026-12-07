package org.videolan.vlc.cloud

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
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
    }

    /** The headers of a call to the Graph. Blocks: it may have to renew the access token. */
    private fun bearer(): Map<String, String> = mapOf("Authorization" to "Bearer ${MicrosoftAuth.accessToken(context)}")

    private fun check(reply: HttpReply, what: String) {
        if (reply.ok) return
        if (reply.code == 401) throw NeedsLinkException(kind)
        throw CloudException("OneDrive: could not $what (${reply.code}) ${errorMessage(reply)}", reply.code)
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
