package pk.nisar.solarmaster.core

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/** Audit item 5: the phone's own signing key (Android Keystore, never exported). The intake pins it per phone on first sight. */
interface DiagSigner {
    /** X.509 SubjectPublicKeyInfo of an EC P-256 key. */
    val publicKey: ByteArray
    /** ECDSA with SHA-256 over [data], DER encoded. */
    fun sign(data: ByteArray): ByteArray
}

/**
 * M02 / audit item 5: a diagnostic batch, compressed, sealed for the maintenance intake only, and signed by the phone.
 *
 * The phone holds only the intake's PUBLIC key (an RSA key, published as the build setting DIAG_PUBLIC_KEY), so a batch on Drive
 * can be read by nobody but the holder of the private key. Because that key is public, a signature by the phone's own key proves
 * which phone made a batch: the intake pins each phone's key the first time it appears and refuses later batches signed otherwise.
 * Layout ("SMD2"): magic | u16 header length | header JSON (authenticated; carries the phone's public key) | u16 wrapped-key length |
 * RSA-OAEP(SHA-256) wrapped AES key | 12-byte nonce | u32 body length | AES-256-GCM(gzip(JSONL)) | u16 signature length |
 * ECDSA-P256-SHA256 signature over everything before it. Diagnostics never use the archive key, the recovery key or the vault key.
 */
object DiagSeal {
    const val MAGIC = "SMD2"
    private val random = SecureRandom()
    private val oaep = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)

    fun publicKey(base64: String?): PublicKey? = runCatching {
        val der = Base64.getDecoder().decode(base64!!.trim().replace(Regex("-----[A-Z ]+-----|\\s"), ""))
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der)).takeIf { (it as java.security.interfaces.RSAPublicKey).modulus.bitLength() >= 3072 }
    }.getOrNull()
    fun keyId(k: PublicKey) = Diag.sha12(Base64.getEncoder().encodeToString(k.encoded))
    fun deviceKeyId(pub: ByteArray) = Diag.sha12(Base64.getEncoder().encodeToString(pub))

    fun gzip(b: ByteArray): ByteArray = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()
    fun gunzip(b: ByteArray, limit: Int = 64 * 1024 * 1024): ByteArray = GZIPInputStream(b.inputStream()).use { i ->
        val o = ByteArrayOutputStream(); val buf = ByteArray(64 * 1024)
        while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n); require(o.size() <= limit) { "batch too large" } }
        o.toByteArray()
    }

    fun seal(plain: ByteArray, header: JSONObject, key: PublicKey, signer: DiagSigner): ByteArray {
        val h = JSONObject(header.toString()).put("kid", keyId(key)).put("alg", "RSA-OAEP-256+A256GCM+ES256")
            .put("devicePub", Base64.getEncoder().encodeToString(signer.publicKey)).put("dkid", deviceKeyId(signer.publicKey)).toString().toByteArray()
        val aes = ByteArray(32).also(random::nextBytes); val nonce = ByteArray(12).also(random::nextBytes)
        val wrapped = Cipher.getInstance("RSA/ECB/OAEPPadding").run { init(Cipher.ENCRYPT_MODE, key, oaep); doFinal(aes) }
        val body = Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, SecretKeySpec(aes, "AES"), GCMParameterSpec(128, nonce)); updateAAD(h); doFinal(gzip(plain)) }
        aes.fill(0)
        val unsigned = ByteArrayOutputStream().also { o -> DataOutputStream(o).run {
            write(MAGIC.toByteArray()); writeShort(h.size); write(h); writeShort(wrapped.size); write(wrapped); write(nonce); writeInt(body.size); write(body) } }.toByteArray()
        val sig = signer.sign(unsigned)
        return ByteArrayOutputStream().also { o -> DataOutputStream(o).run { write(unsigned); writeShort(sig.size); write(sig) } }.toByteArray()
    }

    data class Opened(val header: JSONObject, val text: String, val deviceKeyId: String)

    /** Verifies the phone's signature, then decrypts. Null for anything damaged, altered, unsigned or sealed for another key. */
    fun open(sealed: ByteArray, key: PrivateKey): Opened? = runCatching {
        DataInputStream(sealed.inputStream()).run {
            val m = ByteArray(4).also { readFully(it) }; require(String(m) == MAGIC)
            val h = ByteArray(readUnsignedShort()).also { readFully(it) }
            val w = ByteArray(readUnsignedShort()).also { readFully(it) }
            val nonce = ByteArray(12).also { readFully(it) }
            val blen = readInt(); require(blen in 16..MAX_BATCH)
            val body = ByteArray(blen).also { readFully(it) }
            val signedLength = 4 + 2 + h.size + 2 + w.size + 12 + 4 + blen
            val sig = ByteArray(readUnsignedShort()).also { readFully(it) }
            require(read() == -1)
            val header = JSONObject(String(h))
            val pub = Base64.getDecoder().decode(header.getString("devicePub"))
            val ok = java.security.Signature.getInstance("SHA256withECDSA").run {
                initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(pub))); update(sealed, 0, signedLength); verify(sig) }
            require(ok)
            val aes = Cipher.getInstance("RSA/ECB/OAEPPadding").run { init(Cipher.DECRYPT_MODE, key, oaep); doFinal(w) }
            val gz = Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, SecretKeySpec(aes, "AES"), GCMParameterSpec(128, nonce)); updateAAD(h); doFinal(body) }
            Opened(header, String(gunzip(gz)), deviceKeyId(pub))
        }
    }.getOrNull()

    const val MAX_BATCH = 16 * 1024 * 1024
}

/**
 * M02: moves spooled diagnostics to the owner's Drive. Pure JVM (Drive is the [DriveService] interface), so every production
 * path — offline, interrupted, repeated, full — is tested on the JVM and on the device.
 *
 * - [seal] drains the spool into ONE sealed batch in the outbox (persisted before any upload; the spool is emptied only then).
 * - [upload] sends outbox batches oldest first through the same resumable upload as the archive. A batch whose name already
 *   exists on Drive with the same size and checksum is not sent again, so a retry after an interrupted or unacknowledged
 *   upload never makes a duplicate; batch names carry the content digest, and the intake also de-duplicates lines.
 * - The outbox is bounded ([maxOutboxFiles], [maxOutboxBytes]); when full, the oldest routine batch is dropped first and the
 *   loss is reported in the next batch. Critical batches are dropped only when nothing else is left.
 * - [retention] deletes this phone's batches on Drive older than [keepDays] or beyond [keepFiles], once a day.
 */
class DiagUploader(private val dir: File, private val spool: DiagSpool, private val publicKey: () -> PublicKey?, private val diagId: () -> String,
                   private val signer: () -> DiagSigner?,
                   private val maxOutboxFiles: Int = 96, private val maxOutboxBytes: Long = 8L * 1024 * 1024,
                   private val keepDays: Int = 30, private val keepFiles: Int = 1500) {
    companion object {
        const val ROOT = "SolarMaster-diagnostics"
        private val NAME = Regex("diag-(\\d{8}T\\d{6})-([0-9a-f]{12})(-c)?\\.smd")
        fun batchTime(name: String): Long? = NAME.matchEntire(name)?.groupValues?.get(1)?.let {
            runCatching { java.time.LocalDateTime.parse(it, java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")).toInstant(java.time.ZoneOffset.UTC).toEpochMilli() }.getOrNull() }
    }
    private val outbox = File(dir, "outbox").apply { mkdirs() }
    private val progressFile = File(dir, "upload-progress.json")
    /** Outbox losses survive a restart and are reported in the next batch. */
    private val lossFile = File(dir, "outbox-lost.txt")
    private var droppedBatches: Int
        get() = runCatching { lossFile.readText().trim().toInt() }.getOrDefault(0)
        set(v) { DiagSpool.durableWrite(lossFile, v.toString().toByteArray()) }
    @Volatile var lastError: String? = null; private set

    data class Report(val sealed: Boolean = false, val uploaded: Int = 0, val skippedExisting: Int = 0, val pending: Int = 0, val deleted: Int = 0, val error: String? = null)

    fun pending(): List<File> = (outbox.listFiles { f -> NAME.matches(f.name) } ?: emptyArray()).sortedBy { it.name }

    /**
     * Seals what is spooled into one batch. Order matters (audit item 4): the batch is written to a temporary file, synced and renamed
     * into the outbox BEFORE the spool segments it came from are deleted; an interruption anywhere leaves the lines in the spool.
     * Without a configured intake key or device key nothing is sealed (lines stay in the bounded spool).
     */
    fun seal(now: Long, critical: Boolean, app: String, build: Int): File? {
        val key = publicKey() ?: return null
        val sig = signer() ?: return null
        val snap = spool.snapshot(maxBytes = 2L * 1024 * 1024)
        val lostBatches = droppedBatches
        if (snap.lines.isEmpty() && snap.droppedRoutine == 0L && snap.droppedCritical == 0L && lostBatches == 0) return null
        val isCritical = critical || snap.critical
        val stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss").withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.ofEpochMilli(now))
        val head = JSONObject().put("v", 2).put("diag", diagId()).put("created", now).put("app", app).put("build", build).put("lines", snap.lines.size)
            .put("droppedSegments", snap.droppedRoutine).put("droppedCritical", snap.droppedCritical).put("droppedBatches", lostBatches).put("critical", isCritical)
        val plain = (listOf(JSONObject().put("batch", head).toString()) + snap.lines).joinToString("\n", postfix = "\n").toByteArray()
        val name = "diag-$stamp-${ArchiveFormat.sha256(plain).take(12)}${if (isCritical) "-c" else ""}.smd"
        val f = File(outbox, name)
        DiagSpool.durableWrite(f, DiagSeal.seal(plain, head.put("name", name), key, sig))
        spool.commit(snap)
        if (lostBatches > 0) droppedBatches = (droppedBatches - lostBatches).coerceAtLeast(0)
        bound()
        return f
    }

    private fun bound() {
        var files = pending()
        while (files.size > maxOutboxFiles || files.sumOf { it.length() } > maxOutboxBytes) {
            val victim = files.firstOrNull { !it.name.endsWith("-c.smd") } ?: files.first()
            if (files.size == 1) break
            victim.delete(); droppedBatches = droppedBatches + 1; files = files - victim
        }
    }

    private fun loadProgress(): ResumableUpload.Progress? = runCatching { JSONObject(progressFile.readText()).let {
        ResumableUpload.Progress(it.getString("name"), it.optString("session").ifEmpty { null }, it.getLong("offset"), it.getLong("total")) } }.getOrNull()
    private fun saveProgress(p: ResumableUpload.Progress?) {
        if (p == null) { progressFile.delete(); return }
        progressFile.writeText(JSONObject().put("name", p.name).put("session", p.session ?: "").put("offset", p.offset).put("total", p.total).toString())
    }

    fun folder(svc: DriveService): String = svc.folder(diagId(), svc.folder(ROOT, null))

    /** Uploads waiting batches, oldest first; stops at the first failure (the rest stay in the outbox for the next run). */
    fun upload(svc: DriveService, sleep: (Long) -> Unit = { Thread.sleep(it) }): Report {
        val files = pending(); if (files.isEmpty()) return Report()
        var sent = 0; var existing = 0
        return try {
            val folder = folder(svc)
            val there = svc.list(folder).associateBy { it.name }
            for (f in files) {
                val bytes = f.readBytes(); val md5 = ArchiveFormat.md5(bytes)
                val have = there[f.name]
                if (have != null && have.size == bytes.size.toLong() && have.md5 == md5) { existing++; f.delete(); continue }
                val saved = loadProgress()?.takeIf { it.name == f.name }
                ResumableUpload.upload(svc, folder, f.name, BytesSource(bytes), md5, ArchiveFormat.sha256(bytes), saved, ::saveProgress, sleep)
                saveProgress(null); f.delete(); sent++
            }
            lastError = null
            Report(uploaded = sent, skippedExisting = existing, pending = pending().size)
        } catch (e: DriveException) {
            lastError = e.javaClass.simpleName
            Report(uploaded = sent, skippedExisting = existing, pending = pending().size, error = lastError)
        }
    }

    /** Deletes this phone's batches on Drive beyond the retention window. Errors leave them for the next day. */
    fun retention(svc: DriveService, now: Long): Int = runCatching {
        val folder = folder(svc)
        val mine = svc.list(folder).mapNotNull { f -> batchTime(f.name)?.let { f to it } }.sortedByDescending { it.second }
        val cutoff = now - keepDays * 86_400_000L
        val doomed = mine.filterIndexed { i, (_, t) -> t < cutoff || i >= keepFiles }
        doomed.count { (f, _) -> runCatching { svc.delete(f.id) }.getOrDefault(false) }
    }.getOrDefault(0)
}
