package pk.nisar.solarmaster.data

import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/**
 * LAI-08: Google authorisation with the narrow `drive.file` scope only (files this app creates), through Google's supported
 * authorisation client. The owner's password is never seen; no Drive-wide, photo or e-mail access is requested. Tokens stay with
 * Google Play services; nothing is stored by the app. Must be called off the main thread except [request].
 */
object GoogleAuth {
    const val DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
    /** Removes a rejected token from Google Play services' cache (off the main thread). */
    fun clearToken(ctx: Context, token: String) { runCatching { com.google.android.gms.auth.GoogleAuthUtil.clearToken(ctx, token) } }
    fun request(): AuthorizationRequest = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(DRIVE_FILE))).build()

    /** A current access token if the owner has already authorised; null when the owner must authorise (or authorise again). */
    fun tokenOrNull(ctx: Context): String? = runCatching {
        val r: AuthorizationResult = Tasks.await(Identity.getAuthorizationClient(ctx).authorize(request()), 30, TimeUnit.SECONDS)
        if (r.hasResolution()) null else r.accessToken
    }.getOrNull()

    /** Withdraws this app's access at Google; backups pause and local operation continues. */
    fun revoke(token: String): Boolean = runCatching {
        OkHttpClient().newCall(Request.Builder().url("https://oauth2.googleapis.com/revoke").post("token=$token".toRequestBody("application/x-www-form-urlencoded".toMediaType())).build())
            .execute().use { it.isSuccessful }
    }.getOrDefault(false)
}

/**
 * The Drive v3 REST calls the archive needs: folders, listing, resumable upload (308 / Range / Content-Range), status query and
 * download. Errors are classified for the archive: 401 after one fresh token = access withdrawn; 403 rate limits and 429 = slow
 * down; 404 on a session = expired; 5xx and I/O = transient.
 */
class GoogleDriveRest(private val token: () -> String?, private val http: OkHttpClient = OkHttpClient.Builder().callTimeout(120, TimeUnit.SECONDS).build(),
                      /** Drops a rejected access token from Google Play services' cache, so the next request gets a fresh one. */
                      private val invalidate: (String) -> Unit = {}) : DriveService {
    private val api = "https://www.googleapis.com/drive/v3/files"
    private val upload = "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable"
    private val json = "application/json; charset=UTF-8".toMediaType()

    private fun call(b: Request.Builder, retried: Boolean = false): okhttp3.Response {
        val t = token() ?: throw DriveAuthRevoked()
        val r = try { http.newCall(b.header("Authorization", "Bearer $t").build()).execute() } catch (e: java.io.IOException) { throw DriveTransient("connection: ${e.javaClass.simpleName}") }
        when {
            // An access token lives about an hour: the first 401 clears it and asks once more; a second 401 means access was withdrawn.
            r.code == 401 && !retried -> { r.close(); runCatching { invalidate(t) }; return call(b, true) }
            r.code == 401 -> { r.close(); throw DriveAuthRevoked() }
            r.code == 429 || (r.code == 403 && r.peekBody(4096).string().contains("ateLimit")) -> {
                val after = r.header("Retry-After")?.toLongOrNull()?.times(1000) ?: 5_000L; r.close(); throw DriveRateLimited(after) }
            r.code >= 500 -> { r.close(); throw DriveTransient("server ${r.code}") }
        }
        return r
    }
    private fun q(s: String) = s.replace("\\", "\\\\").replace("'", "\\'")

    override fun folder(name: String, parent: String?): String {
        val query = "name = '${q(name)}' and mimeType = 'application/vnd.google-apps.folder' and trashed = false" + (parent?.let { " and '${q(it)}' in parents" } ?: "")
        call(Request.Builder().url("$api?q=${java.net.URLEncoder.encode(query, "UTF-8")}&fields=files(id)&spaces=drive")).use { r ->
            if (r.isSuccessful) JSONObject(r.body!!.string()).getJSONArray("files").optJSONObject(0)?.getString("id")?.let { return it }
            else throw DriveTransient("list folders ${r.code}") }
        val body = JSONObject().put("name", name).put("mimeType", "application/vnd.google-apps.folder").apply { parent?.let { put("parents", JSONArray().put(it)) } }
        call(Request.Builder().url("$api?fields=id").post(body.toString().toRequestBody(json))).use { r ->
            if (!r.isSuccessful) throw DriveTransient("create folder ${r.code}"); return JSONObject(r.body!!.string()).getString("id") }
    }

    override fun list(folderId: String): List<DriveFile> {
        val out = ArrayList<DriveFile>(); var page: String? = null
        do {
            val query = java.net.URLEncoder.encode("'${q(folderId)}' in parents and trashed = false", "UTF-8")
            call(Request.Builder().url("$api?q=$query&fields=nextPageToken,files(id,name,size,md5Checksum)&pageSize=1000" + (page?.let { "&pageToken=$it" } ?: ""))).use { r ->
                if (!r.isSuccessful) throw DriveTransient("list ${r.code}")
                val o = JSONObject(r.body!!.string()); val a = o.getJSONArray("files")
                for (i in 0 until a.length()) a.getJSONObject(i).let { out += DriveFile(it.getString("id"), it.getString("name"), it.optString("size", "0").toLongOrNull() ?: 0, it.optString("md5Checksum").ifEmpty { null }) }
                page = o.optString("nextPageToken").ifEmpty { null }
            }
        } while (page != null)
        return out
    }

    override fun startUpload(name: String, parent: String, size: Long): String {
        val body = JSONObject().put("name", name).put("parents", JSONArray().put(parent)).toString()
        call(Request.Builder().url(upload).header("X-Upload-Content-Type", "application/octet-stream").header("X-Upload-Content-Length", size.toString())
            .post(body.toRequestBody(json))).use { r ->
            if (!r.isSuccessful) throw DriveTransient("start upload ${r.code}")
            return r.header("Location") ?: throw DriveTransient("no upload session")
        }
    }

    private fun interpret(r: okhttp3.Response): UploadStatus = when (r.code) {
        200, 201 -> UploadStatus.Done(JSONObject(r.body!!.string()).getString("id"))
        308 -> UploadStatus.Partial(r.header("Range")?.substringAfter("-")?.toLongOrNull()?.plus(1) ?: 0L)
        // Google's guidance: 404 means the session expired, and any other 4xx during a resumable upload means start a new session.
        in 400..499 -> UploadStatus.Expired
        else -> throw DriveTransient("upload ${r.code}")
    }

    override fun putChunk(session: String, data: ByteArray, offset: Long, total: Long): UploadStatus =
        call(Request.Builder().url(session).header("Content-Range", "bytes $offset-${offset + data.size - 1}/$total")
            .put(data.toRequestBody("application/octet-stream".toMediaType()))).use { interpret(it) }

    override fun status(session: String, total: Long): UploadStatus =
        call(Request.Builder().url(session).header("Content-Range", "bytes */$total").put(ByteArray(0).toRequestBody(null))).use { interpret(it) }

    override fun delete(fileId: String): Boolean = call(Request.Builder().url("$api/$fileId").delete()).use { it.isSuccessful || it.code == 404 }

    override fun download(fileId: String, out: OutputStream) {
        // Streamed straight into [out] (a file or a hash), never held whole; a broken connection mid-transfer is transient.
        call(Request.Builder().url("$api/$fileId?alt=media")).use { r -> if (!r.isSuccessful) throw DriveTransient("download ${r.code}")
            try { r.body!!.byteStream().copyTo(out, 64 * 1024) } catch (e: BoundedBuffer.TooLarge) { throw e } catch (e: java.io.IOException) { throw DriveTransient("download interrupted") } }
    }
}
