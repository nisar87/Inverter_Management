package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * LAI-08: the archive service seen by the app. Google Drive implements it (only `drive.file`: files this app created); tests use a
 * fake. It is storage for encrypted archives and recovery — never a lock, never a proof of authority, never a live database.
 */
data class DriveFile(val id: String, val name: String, val size: Long, val md5: String?)

sealed class UploadStatus {
    data class Partial(val nextOffset: Long) : UploadStatus()
    data class Done(val fileId: String) : UploadStatus()
    object Expired : UploadStatus()
}

open class DriveException(msg: String) : Exception(msg)
class DriveAuthRevoked : DriveException("Google Drive access was withdrawn")
class DriveRateLimited(val retryAfterMs: Long) : DriveException("Google Drive asked to slow down")
class DriveTransient(msg: String) : DriveException(msg)

interface DriveService {
    /** Finds or creates a folder by name under [parent] (root when null). */
    fun folder(name: String, parent: String?): String
    fun list(folderId: String): List<DriveFile>
    /** Starts a resumable upload session for a new file; returns the session address. */
    fun startUpload(name: String, parent: String, size: Long): String
    /** Sends [data] at [offset] of [total]; a chunk other than the last must be a multiple of 256 KiB. */
    fun putChunk(session: String, data: ByteArray, offset: Long, total: Long): UploadStatus
    /** Where an interrupted session stands. */
    fun status(session: String, total: Long): UploadStatus
    fun download(fileId: String, out: OutputStream)
}

/**
 * The archive's authenticated manifest. Each upload round adds one: the files it covers with their SHA-256, the data window, the
 * previous manifest's digest (a chain), and an HMAC under a key derived from the archive key — so a corrupted, truncated,
 * reordered or substituted archive is detected before anything is restored. File names are opaque (kind, sequence, digest).
 */
data class ArchiveFileEntry(val name: String, val sha256: String, val bytes: Long, val kind: String)
data class ArchiveManifest(val archiveId: String, val seq: Int, val createdAt: Long, val coversThroughMs: Long, val files: List<ArchiveFileEntry>, val previous: String?) {
    fun body(): JSONObject = JSONObject().put("schema", 1).put("archiveId", archiveId).put("seq", seq).put("createdAt", createdAt).put("coversThroughMs", coversThroughMs)
        .put("previous", previous ?: JSONObject.NULL)
        .put("files", JSONArray(files.map { JSONObject().put("name", it.name).put("sha256", it.sha256).put("bytes", it.bytes).put("kind", it.kind) }))
}

object ArchiveFormat {
    const val ROOT = "SolarMaster"
    const val CHUNK = 4 * 256 * 1024
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun sha256(b: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(b))
    fun md5(b: ByteArray) = hex(MessageDigest.getInstance("MD5").digest(b))
    private fun macKey(archiveKey: ByteArray) = MessageDigest.getInstance("SHA-256").digest("solar-master-manifest|".toByteArray() + archiveKey)
    fun mac(body: String, archiveKey: ByteArray): String = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(macKey(archiveKey), "HmacSHA256")); hex(doFinal(body.toByteArray())) }

    fun dataName(kind: String, seq: Int, sha: String) = "$kind-${"%06d".format(seq)}-${sha.take(12)}.sma"
    fun manifestName(seq: Int) = "manifest-${"%06d".format(seq)}.json"

    fun seal(m: ArchiveManifest, key: ByteArray): String { val body = m.body().toString(); return JSONObject().put("body", JSONObject(body)).put("mac", mac(body, key)).toString() }

    /** Verifies and parses a manifest; null when its MAC fails or its content is not well formed. */
    fun open(text: String, key: ByteArray): ArchiveManifest? = runCatching {
        val o = JSONObject(text); val bodyObj = o.getJSONObject("body"); val body = bodyObj.toString()
        require(MessageDigest.isEqual(mac(body, key).toByteArray(), o.getString("mac").toByteArray()))
        require(bodyObj.getInt("schema") == 1)
        val f = bodyObj.getJSONArray("files")
        ArchiveManifest(bodyObj.getString("archiveId"), bodyObj.getInt("seq"), bodyObj.getLong("createdAt"), bodyObj.getLong("coversThroughMs"),
            (0 until f.length()).map { f.getJSONObject(it) }.map { ArchiveFileEntry(it.getString("name"), it.getString("sha256"), it.getLong("bytes"), it.getString("kind")) },
            if (bodyObj.isNull("previous")) null else bodyObj.getString("previous"))
    }.getOrNull()

    /**
     * The restore plan from verified manifests: the newest snapshot and every delta after it, in order. Fails (null) when the chain is
     * broken — a missing or substituted manifest between them — so a partial archive is never presented as complete.
     */
    fun restorePlan(manifests: List<Pair<ArchiveManifest, String>>): List<ArchiveFileEntry>? {
        val sorted = manifests.sortedBy { it.first.seq }
        val snapIdx = sorted.indexOfLast { (m, _) -> m.files.any { it.kind == "snapshot" } }
        if (snapIdx < 0) return null
        for (i in snapIdx + 1 until sorted.size) if (sorted[i].first.previous != sha256(sorted[i - 1].second.toByteArray()) || sorted[i].first.seq != sorted[i - 1].first.seq + 1) return null
        return sorted.drop(snapIdx).flatMap { (m, _) -> m.files }.let { files -> files.dropWhile { it.kind != "snapshot" } }
    }
}

/**
 * Resumable, idempotent upload with durable progress. [progress] is persisted by the caller after every chunk, so a process death
 * or a lost connection resumes where the service says it stands instead of starting again; a file already present with the same
 * name, size and MD5 is not uploaded twice. Completion is only reported after the service lists the file with matching size and
 * MD5 — a successful request alone is never taken as a stored file.
 */
object ResumableUpload {
    data class Progress(val name: String, val session: String?, val offset: Long, val total: Long)

    fun upload(svc: DriveService, folder: String, name: String, data: ByteArray, saved: Progress?, save: (Progress?) -> Unit, sleep: (Long) -> Unit = { Thread.sleep(it) }): DriveFile {
        val md5 = ArchiveFormat.md5(data)
        fun present() = svc.list(folder).firstOrNull { it.name == name && it.size == data.size.toLong() && (it.md5 == null || it.md5 == md5) }
        present()?.let { save(null); return it }
        var p = saved?.takeIf { it.name == name && it.total == data.size.toLong() } ?: Progress(name, null, 0, data.size.toLong())
        var attempts = 0
        var resuming = p.session != null
        while (true) {
            try {
                if (p.session == null) { p = p.copy(session = svc.startUpload(name, folder, data.size.toLong()), offset = 0); save(p) }
                else if (resuming) {
                    resuming = false
                    when (val st = svc.status(p.session!!, p.total)) {
                        is UploadStatus.Partial -> { p = p.copy(offset = st.nextOffset); save(p) }
                        is UploadStatus.Done -> { save(null); return present() ?: throw DriveTransient("Uploaded file not listed") }
                        UploadStatus.Expired -> { p = p.copy(session = null, offset = 0); save(p); continue }
                    }
                }
                while (true) {
                    val end = minOf(p.offset + ArchiveFormat.CHUNK, p.total)
                    when (val st = svc.putChunk(p.session!!, data.copyOfRange(p.offset.toInt(), end.toInt()), p.offset, p.total)) {
                        is UploadStatus.Partial -> { p = p.copy(offset = st.nextOffset); save(p) }
                        is UploadStatus.Done -> { save(null); return present() ?: throw DriveTransient("Uploaded file not listed with a matching size and checksum") }
                        UploadStatus.Expired -> { p = p.copy(session = null, offset = 0); save(p); break }
                    }
                }
            } catch (e: DriveRateLimited) {
                if (++attempts > 5) throw e; sleep(e.retryAfterMs.coerceIn(1_000, 60_000))
            } catch (e: DriveTransient) {
                if (++attempts > 5) throw e; sleep((1_000L shl attempts).coerceAtMost(60_000))
                // Ask the service where the session stands rather than guessing.
                p.session?.let { s -> when (val st = svc.status(s, p.total)) { is UploadStatus.Partial -> p = p.copy(offset = st.nextOffset)
                    is UploadStatus.Done -> { save(null); return present() ?: throw DriveTransient("Uploaded file not listed") }
                    UploadStatus.Expired -> p = p.copy(session = null, offset = 0) } }
                save(p)
            }
        }
    }
}
