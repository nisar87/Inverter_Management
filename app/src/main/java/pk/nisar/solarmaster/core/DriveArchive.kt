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
    /** Removes a file this app created (diagnostic retention only; archives are never deleted by the app). */
    fun delete(fileId: String): Boolean = false
}

/**
 * The archive's authenticated manifest. Each upload round adds one: the files it covers with their SHA-256, the data window, the
 * previous manifest's digest (a chain), and an HMAC under a key derived from the archive key — so a corrupted, truncated,
 * reordered or substituted archive is detected before anything is restored. File names are opaque (kind, sequence, digest).
 */
data class ArchiveFileEntry(val name: String, val sha256: String, val bytes: Long, val kind: String)
data class ArchiveManifest(val archiveId: String, val seq: Int, val createdAt: Long, val coversThroughMs: Long, val files: List<ArchiveFileEntry>, val previous: String?,
                           /** The installation this archive belongs to (authenticated by the manifest MAC); null in archives made before binding. */
                           val installation: String? = null) {
    fun body(): JSONObject = JSONObject().put("schema", 1).put("archiveId", archiveId).put("seq", seq).put("createdAt", createdAt).put("coversThroughMs", coversThroughMs)
        .put("previous", previous ?: JSONObject.NULL).apply { installation?.let { put("installation", it) } }
        .put("files", JSONArray(files.map { JSONObject().put("name", it.name).put("sha256", it.sha256).put("bytes", it.bytes).put("kind", it.kind) }))
}

/** LAI-FINAL-04: what is uploaded, read in bounded slices (a file of years of history is never held in memory whole). */
interface ArchiveSource {
    val size: Long
    fun read(offset: Long, length: Int): ByteArray
}
class BytesSource(private val b: ByteArray) : ArchiveSource {
    override val size get() = b.size.toLong()
    override fun read(offset: Long, length: Int) = b.copyOfRange(offset.toInt(), (offset + length).toInt())
}
class FileSource(private val f: java.io.File) : ArchiveSource {
    override val size get() = f.length()
    override fun read(offset: Long, length: Int): ByteArray = java.io.RandomAccessFile(f, "r").use { r ->
        r.seek(offset); ByteArray(length).also { r.readFully(it) } }
}

/** Refuses to hold more than [limit] bytes (manifests and keyrings are small; a huge one is not trusted). */
class BoundedBuffer(private val limit: Int) : OutputStream() {
    class TooLarge : java.io.IOException("unexpectedly large archive metadata")
    private val out = java.io.ByteArrayOutputStream()
    override fun write(b: Int) { if (out.size() >= limit) throw TooLarge(); out.write(b) }
    override fun write(b: ByteArray, off: Int, len: Int) { if (out.size() + len > limit) throw TooLarge(); out.write(b, off, len) }
    fun bytes(): ByteArray = out.toByteArray()
}

/** Hashes what passes through: SHA-256 and MD5 at once, in bounded memory. */
class HashingOutputStream(private val inner: OutputStream?) : OutputStream() {
    private val sha = MessageDigest.getInstance("SHA-256"); private val md5 = MessageDigest.getInstance("MD5")
    var count = 0L; private set
    override fun write(b: Int) { sha.update(b.toByte()); md5.update(b.toByte()); inner?.write(b); count++ }
    override fun write(b: ByteArray, off: Int, len: Int) { sha.update(b, off, len); md5.update(b, off, len); inner?.write(b, off, len); count += len }
    override fun flush() { inner?.flush() }
    override fun close() { inner?.close() }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun sha256() = hex(sha.digest()); fun md5() = hex(md5.digest())
}

object ArchiveFormat {
    const val ROOT = "SolarMaster"
    const val CHUNK = 4 * 256 * 1024
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun sha256(b: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(b))
    fun md5(b: ByteArray) = hex(MessageDigest.getInstance("MD5").digest(b))
    /** Both digests of a file, streamed. */
    fun digests(f: java.io.File): Pair<String, String> = HashingOutputStream(null).also { h -> f.inputStream().use { it.copyTo(h, 64 * 1024) } }.let { it.sha256() to it.md5() }
    fun manifestSeq(name: String): Int? = Regex("manifest-(\\d{6})\\.json").matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()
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
            if (bodyObj.isNull("previous")) null else bodyObj.getString("previous"), bodyObj.optString("installation").ifEmpty { null })
    }.getOrNull()

    /**
     * The restore plan from verified manifests: the newest snapshot and every delta after it, in order, as one unbroken chain.
     * [highestNamedSeq] is the highest sequence number among ALL manifest files present, including ones that failed verification,
     * so a damaged or missing newest manifest makes the plan fail (null) instead of silently restoring an older state as complete.
     * Two different verified manifests with the same number (two writers) are resolved by the chain where possible: the one the
     * next manifest points to. Unresolvable ambiguity fails. A damaged manifest before the newest snapshot does not matter.
     */
    fun restorePlan(manifests: List<Pair<ArchiveManifest, String>>, highestNamedSeq: Int = manifests.maxOfOrNull { it.first.seq } ?: 0): List<ArchiveFileEntry>? {
        val bySeq = manifests.groupBy { it.first.seq }.mapValues { (_, v) -> v.distinctBy { it.second } }
        val snapSeq = bySeq.keys.filter { q -> bySeq.getValue(q).any { (m, _) -> m.files.any { it.kind == "snapshot" } } }.maxOrNull() ?: return null
        if (highestNamedSeq < snapSeq) return null
        // Choose backwards from the newest: each manifest must be the one its successor names.
        val chosen = HashMap<Int, Pair<ArchiveManifest, String>>()
        val last = bySeq[highestNamedSeq]?.takeIf { it.size == 1 }?.single() ?: return null
        chosen[highestNamedSeq] = last
        for (q in highestNamedSeq - 1 downTo snapSeq) {
            val want = chosen.getValue(q + 1).first.previous ?: return null
            chosen[q] = bySeq[q]?.firstOrNull { sha256(it.second.toByteArray()) == want } ?: return null
        }
        if (chosen.getValue(snapSeq).first.files.none { it.kind == "snapshot" }) return null
        return (snapSeq..highestNamedSeq).flatMap { chosen.getValue(it).first.files }.dropWhile { it.kind != "snapshot" }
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

    fun upload(svc: DriveService, folder: String, name: String, data: ByteArray, saved: Progress?, save: (Progress?) -> Unit, sleep: (Long) -> Unit = { Thread.sleep(it) }): DriveFile =
        upload(svc, folder, name, BytesSource(data), ArchiveFormat.md5(data), ArchiveFormat.sha256(data), saved, save, sleep)

    /**
     * Completion means the service lists a file with this name, size and MD5. When the service gives no MD5, the file is read back
     * and its SHA-256 compared ([sha]) — a listed name and size alone never count. A same-named file that does not match (an earlier
     * broken upload) is ignored, never trusted and never overwritten.
     */
    fun upload(svc: DriveService, folder: String, name: String, src: ArchiveSource, md5: String, sha: String, saved: Progress?, save: (Progress?) -> Unit,
               sleep: (Long) -> Unit = { Thread.sleep(it) }): DriveFile {
        fun matches(f: DriveFile): Boolean = f.name == name && f.size == src.size && when (f.md5) {
            null -> HashingOutputStream(null).also { svc.download(f.id, it) }.sha256() == sha
            else -> f.md5 == md5 }
        fun present() = svc.list(folder).filter { it.name == name && it.size == src.size }.firstOrNull { matches(it) }
        present()?.let { save(null); return it }
        var p = saved?.takeIf { it.name == name && it.total == src.size } ?: Progress(name, null, 0, src.size)
        var attempts = 0
        var resuming = p.session != null
        while (true) {
            try {
                if (p.session == null) {
                    // M08: after a failure the file may already be stored (a lost reply on an expired session): never send it twice.
                    if (attempts > 0) present()?.let { save(null); return it }
                    p = p.copy(session = svc.startUpload(name, folder, src.size), offset = 0); save(p)
                }
                else if (resuming) {
                    resuming = false
                    when (val st = svc.status(p.session!!, p.total)) {
                        is UploadStatus.Partial -> { p = p.copy(offset = st.nextOffset); save(p) }
                        is UploadStatus.Done -> { save(null); return present() ?: throw DriveTransient("Uploaded file not listed") }
                        UploadStatus.Expired -> { p = p.copy(session = null, offset = 0); save(p); continue }
                    }
                }
                while (true) {
                    val len = minOf(ArchiveFormat.CHUNK.toLong(), p.total - p.offset).toInt()
                    when (val st = svc.putChunk(p.session!!, src.read(p.offset, len), p.offset, p.total)) {
                        is UploadStatus.Partial -> { p = p.copy(offset = st.nextOffset); save(p) }
                        is UploadStatus.Done -> { save(null); return present() ?: throw DriveTransient("Uploaded file not listed with a matching size and checksum") }
                        UploadStatus.Expired -> { p = p.copy(session = null, offset = 0); save(p); break }
                    }
                }
            } catch (e: DriveRateLimited) {
                if (++attempts > 5) throw e; sleep(e.retryAfterMs.coerceIn(1_000, 60_000))
            } catch (e: DriveTransient) {
                // Exponential backoff with up to a second of random jitter, capped (Google's published retry guidance).
                if (++attempts > 5) throw e; sleep(((1_000L shl attempts) + (Math.random() * 1000).toLong()).coerceAtMost(64_000))
                // Ask the service where the session stands rather than guessing.
                p.session?.let { s -> when (val st = svc.status(s, p.total)) { is UploadStatus.Partial -> p = p.copy(offset = st.nextOffset)
                    is UploadStatus.Done -> { save(null); return present() ?: throw DriveTransient("Uploaded file not listed") }
                    UploadStatus.Expired -> p = p.copy(session = null, offset = 0) } }
                save(p)
            }
        }
    }
}
