package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.io.File
import java.io.OutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.Base64

/** An in-memory Drive with failure injection, for the diagnostic upload paths (M02/M08). */
class MemDrive : DriveService {
    class F(val id: String, val name: String, val parent: String?, val folder: Boolean, var bytes: ByteArray = ByteArray(0))
    val files = LinkedHashMap<String, F>()
    private val sessions = HashMap<String, Triple<String, String, java.io.ByteArrayOutputStream>>()
    private val completed = HashMap<String, String>()   // as on Drive, a finished session answers "done" with its file
    private var n = 0
    var offline = 0                // the next N calls fail as transient
    var revoked = false
    var loseDoneResponse = 0       // the next N completed uploads are stored, but the reply is lost
    var deletes = 0
    var forgetCompleted = false    // a finished session that has already expired
    private fun id() = "f${++n}"
    private fun gate() { if (revoked) throw DriveAuthRevoked(); if (offline > 0) { offline--; throw DriveTransient("offline") } }
    override fun folder(name: String, parent: String?): String { gate()
        return files.values.firstOrNull { it.folder && it.name == name && it.parent == parent }?.id ?: id().also { files[it] = F(it, name, parent, true) } }
    override fun list(folderId: String): List<DriveFile> { gate(); return files.values.filter { it.parent == folderId }.map { DriveFile(it.id, it.name, it.bytes.size.toLong(), if (it.folder) null else ArchiveFormat.md5(it.bytes)) } }
    override fun startUpload(name: String, parent: String, size: Long): String { gate(); return "s${++n}".also { sessions[it] = Triple(name, parent, java.io.ByteArrayOutputStream()) } }
    override fun putChunk(session: String, data: ByteArray, offset: Long, total: Long): UploadStatus { gate()
        completed[session]?.let { return UploadStatus.Done(it) }
        val s = sessions[session] ?: return UploadStatus.Expired
        if (offset != s.third.size().toLong()) return UploadStatus.Partial(s.third.size().toLong())
        s.third.write(data)
        if (s.third.size() < total) return UploadStatus.Partial(s.third.size().toLong())
        sessions.remove(session)
        val f = F(id(), s.first, s.second, false, s.third.toByteArray()); files[f.id] = f; completed[session] = f.id
        if (loseDoneResponse > 0) { loseDoneResponse--; throw DriveTransient("connection reset after upload") }
        return UploadStatus.Done(f.id)
    }
    override fun status(session: String, total: Long): UploadStatus { gate(); if (!forgetCompleted) completed[session]?.let { return UploadStatus.Done(it) }; return sessions[session]?.let { UploadStatus.Partial(it.third.size().toLong()) } ?: UploadStatus.Expired }
    override fun download(fileId: String, out: OutputStream) { gate(); out.write(files.getValue(fileId).bytes) }
    override fun delete(fileId: String): Boolean { gate(); deletes++; return files.remove(fileId) != null }
    fun batches() = files.values.filter { !it.folder && it.name.endsWith(".smd") }
}

class DiagnosticsTest {
    private lateinit var dir: File
    private val events = ArrayList<DiagEvent>()
    companion object { val pair: KeyPair by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair() } }
    private val pub get() = Base64.getEncoder().encodeToString(pair.public.encoded)

    @Before fun setUp() { dir = java.nio.file.Files.createTempDirectory("diag").toFile(); DiagRedact.forget(); Diag.sink = DiagSink { events += it }; Diag.clock = System::currentTimeMillis; Diag.onCritical = {} }
    @After fun tearDown() { Diag.sink = null; DiagRedact.forget(); dir.deleteRecursively() }

    @Test fun registeredCredentialsAndPersonalDataNeverReachALine() {
        val inverterKey = "Zq8vendorKEY-4471-abcdefgh"
        DiagRedact.register(inverterKey); DiagRedact.register("short")
        val e = IllegalStateException("GET https://api.vendor.example/status?key=$inverterKey failed for owner@example.com at 33.6844, 73.0479 from 192.168.1.20 " +
            "with Bearer abc.def.ghi token ghp_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa sk-proj-AAAAAAAAAAAAAAAAAAAAAAAA meter 0300 1234567 id 0123456789abcdef0123")
        Diag.warn(DiagCat.INVERTER, "vendor.status", "reply ${inverterKey}", ctx = mapOf("apiKey" to inverterKey, "localKey" to "x", "deviceId" to "d1", "latitude" to 33.6,
            "description" to "kept", "ms" to 120, "ok" to true, "url" to "https://h/x?token=$inverterKey"), error = e)
        val line = events.single().json().toString()
        for (bad in listOf(inverterKey, "owner@example.com", "33.6844", "192.168.1.20", "abc.def.ghi", "ghp_aaaa", "sk-proj-AAAA", "1234567", "0123456789abcdef0123", "token=")) assertFalse(bad, line.contains(bad))
        val ctx = JSONObject(line).getJSONObject("ctx")
        assertEquals(DiagRedact.MASK, ctx.getString("apiKey")); assertEquals(DiagRedact.MASK, ctx.getString("localKey"))
        assertEquals(DiagRedact.MASK, ctx.getString("deviceId")); assertEquals(DiagRedact.MASK, ctx.get("latitude"))
        assertEquals("description is not mistaken for an address field", "kept", ctx.getString("description"))
        assertEquals(120, ctx.getInt("ms")); assertTrue(ctx.getBoolean("ok"))
        val err = JSONObject(line).getJSONObject("error")
        assertEquals("java.lang.IllegalStateException", err.getString("type"))
        assertTrue("first app frame is kept for root cause", err.getString("at").startsWith("pk.nisar.solarmaster.DiagnosticsTest"))
    }

    @Test fun everyLineCarriesTimeVersionSessionCorrelationAndAStableFingerprint() {
        Diag.version = "1.0.400"; Diag.build = 400
        var outer: String? = null
        Diag.correlate("archive") { id -> outer = id; Diag.info(DiagCat.BACKUP, "a"); Diag.correlate("inner") { Diag.info(DiagCat.BACKUP, "b") } }
        Diag.info(DiagCat.BACKUP, "c")
        val j = events.map { it.json() }
        assertEquals(listOf(outer, outer), j.take(2).map { it.getString("corr") })
        assertTrue(j[2].isNull("corr"))
        j.forEach { assertTrue(it.getLong("ts") > 0); assertEquals("1.0.400", it.getString("app")); assertEquals(400, it.getInt("build")); assertEquals(Diag.session, it.getString("session")) }
        val f1 = DiagEvent(1, 1, DiagLevel.WARN, DiagCat.DB, "x", "m1", null, "s", "v", 1).fingerprint
        val f2 = DiagEvent(2, 2, DiagLevel.WARN, DiagCat.DB, "x", "other message", null, "s2", "v", 1).fingerprint
        assertEquals("the same problem has the same key across messages and sessions", f1, f2)
    }

    @Test fun aRepeatingProblemIsRateLimitedAndCountedNotLost() {
        var t = 3_600_000L * 1000; Diag.clock = { t }
        repeat(Diag.BURST + 15) { Diag.warn(DiagCat.TUYA, "breaker.read") }
        assertEquals(Diag.BURST, events.size)
        t += 3_600_000L
        Diag.warn(DiagCat.TUYA, "breaker.read")
        val summary = events.first { it.code == "suppressed" }
        assertEquals(15, summary.ctx["count"]); assertEquals("breaker.read", summary.ctx["of"])
        repeat(5) { Diag.critical(DiagCat.CRASH, "uncaught") }
        assertEquals("critical events are never suppressed", 5, events.count { it.code == "uncaught" })
    }

    @Test fun cancellationIsNotAnError() {
        Diag.caught(DiagCat.SYNC, "x", kotlinx.coroutines.CancellationException("normal"))
        assertTrue(events.isEmpty())
        assertThrows(IllegalStateException::class.java) { Diag.timed(DiagCat.DB, "op", 10_000) { error("boom") } }
        assertEquals("op.failed", events.single().code)
    }

    @Test fun theSpoolIsBoundedAndDrainsAtomically() {
        val spool = DiagSpool(dir, segmentBytes = 1000, maxBytes = 5000)
        repeat(200) { spool.append("{\"n\":$it,\"pad\":\"${"x".repeat(60)}\"}", 1_000_000L + it) }
        assertTrue(spool.size() <= 5000)
        val (lines, dropped) = spool.drain()
        assertTrue(dropped > 0)
        assertEquals("newest kept, in order", 199, JSONObject(lines.last()).getInt("n"))
        assertEquals(lines.map { JSONObject(it).getInt("n") }.sorted(), lines.map { JSONObject(it).getInt("n") })
        assertEquals(0L, spool.size()); assertEquals(0L, spool.drain().second)
    }

    /** Leaves a batch sealed by this (phone) code for CI to open with the Python intake; the key is ephemeral and stays in build/. */
    @Test fun writesACrossCheckBatchForTheIntake() {
        val out = File("build"); if (!out.isDirectory) return
        File(out, "diag-vector.smd").writeBytes(DiagSeal.seal("{\"cross-check-line\":1}\n".toByteArray(), JSONObject().put("name", "vector"), DiagSeal.publicKey(pub)!!))
        File(out, "diag-vector.key").writeBytes(pair.private.encoded)
    }

    @Test fun aBatchOpensOnlyWithTheIntakeKeyAndDetectsTampering() {
        val k = DiagSeal.publicKey(pub)!!
        val sealed = DiagSeal.seal("line1\nline2\n".toByteArray(), JSONObject().put("x", 1), k)
        val (h, text) = DiagSeal.open(sealed, pair.private)!!
        assertEquals("line1\nline2\n", text); assertEquals(DiagSeal.keyId(k), h.getString("kid"))
        val other = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        assertNull(DiagSeal.open(sealed, other.private))
        assertNull(DiagSeal.open(sealed.copyOf().also { it[it.size - 5] = (it[it.size - 5] + 1).toByte() }, pair.private))
        assertNull(DiagSeal.open(sealed.copyOf().also { it[10] = (it[10] + 1).toByte() }, pair.private))   // header is authenticated
        val weak = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        assertNull("keys under 3072 bits are refused", DiagSeal.publicKey(Base64.getEncoder().encodeToString(weak.public.encoded)))
        assertNull(DiagSeal.publicKey("")); assertNull(DiagSeal.publicKey(null))
    }

    private fun uploader(spool: DiagSpool, key: String? = pub, files: Int = 96) = DiagUploader(File(dir, "up"), spool, { DiagSeal.publicKey(key) }, { "abcd1234abcd1234" }, maxOutboxFiles = files)
    private fun open(f: MemDrive.F) = DiagSeal.open(f.bytes, pair.private)!!

    @Test fun offlineInterruptedAndRepeatedUploadsNeverLoseOrDuplicateABatch() {
        val spool = DiagSpool(File(dir, "spool")); Diag.sink = spool
        val secret = "VendorSecretValue-998877"; DiagRedact.register(secret)
        Diag.error(DiagCat.INVERTER, "vendor.status", "failed with $secret")
        val up = uploader(spool); val drive = MemDrive()
        assertNotNull(up.seal(1_765_400_000_000, critical = false, app = "1.0.1", build = 1))
        assertEquals(0L, spool.size())
        // Offline: every call fails; the batch stays in the outbox.
        drive.offline = 50
        val r1 = up.upload(drive, sleep = {})
        assertNotNull(r1.error); assertEquals(1, r1.pending); assertTrue(drive.batches().isEmpty())
        // Back online, but the completion reply is lost: the retry finds the stored file and does not send it again.
        drive.offline = 0; drive.loseDoneResponse = 1
        val r2 = up.upload(drive, sleep = {})
        assertNull(r2.error); assertEquals(0, r2.pending); assertEquals(1, drive.batches().size)
        // A run that starts again with the same batch (e.g. the app died before deleting it locally) does not duplicate it.
        val again = File(dir, "up/outbox/${drive.batches().single().name}"); again.writeBytes(drive.batches().single().bytes)
        val r3 = up.upload(drive, sleep = {})
        assertEquals(1, r3.skippedExisting); assertEquals(1, drive.batches().size)
        val (head, text) = open(drive.batches().single())
        assertEquals("abcd1234abcd1234", head.getString("diag"))
        assertTrue(text.contains("vendor.status")); assertFalse("redacted before sealing", text.contains(secret))
    }

    @Test fun aLostReplyOnAnExpiredSessionDoesNotUploadTwice() {
        val spool = DiagSpool(File(dir, "spool")); spool.append("{\"a\":1}", 1)
        val up = uploader(spool); up.seal(1_765_400_000_000, false, "1.0.1", 1)
        val drive = MemDrive().apply { loseDoneResponse = 1; forgetCompleted = true }
        assertNull(up.upload(drive, sleep = {}).error)
        assertEquals(1, drive.batches().size)
    }

    @Test fun withdrawnAccessKeepsBatchesAndReportsIt() {
        val spool = DiagSpool(File(dir, "spool")); spool.append("{\"a\":1}", 1)
        val up = uploader(spool); up.seal(1_765_400_000_000, false, "1.0.1", 1)
        val drive = MemDrive().apply { revoked = true }
        val r = up.upload(drive, sleep = {})
        assertEquals("DriveAuthRevoked", r.error); assertEquals(1, r.pending)
    }

    @Test fun withoutTheIntakeKeyNothingLeavesThePhone() {
        val spool = DiagSpool(File(dir, "spool")); spool.append("{\"a\":1}", 1)
        assertNull(uploader(spool, key = null).seal(1_765_400_000_000, false, "1.0.1", 1))
        assertTrue("lines stay in the bounded spool", spool.size() > 0)
    }

    @Test fun theOutboxIsBoundedKeepsCriticalBatchesAndReportsLosses() {
        val spool = DiagSpool(File(dir, "spool")); val up = uploader(spool, files = 3)
        var t = 1_765_400_000_000
        spool.append("{\"crash\":1}", t); up.seal(t, critical = true, app = "1.0.1", build = 1)
        repeat(5) { spool.append("{\"n\":$it}", t); t += 60_000; up.seal(t, false, "1.0.1", 1) }
        val names = up.pending().map { it.name }
        assertEquals(3, names.size); assertTrue(names.any { it.endsWith("-c.smd") })
        spool.append("{\"n\":9}", t); t += 60_000
        val drive = MemDrive(); up.seal(t, false, "1.0.1", 1); up.upload(drive, sleep = {})
        val heads = drive.batches().map { open(it).first }
        assertTrue("the loss is reported to the intake", heads.any { it.getInt("droppedBatches") > 0 })
    }

    @Test fun retentionRemovesOnlyOldBatchesOfThisPhone() {
        val spool = DiagSpool(File(dir, "spool")); val up = uploader(spool); val drive = MemDrive()
        val now = 1_765_400_000_000L
        for (age in listOf(1, 10, 29, 31, 45)) { spool.append("{\"age\":$age}", now); up.seal(now - age * 86_400_000L, false, "1.0.1", 1) }
        up.upload(drive, sleep = {})
        drive.files["other"] = MemDrive.F("other", "notes.txt", up.folder(drive), false, "x".toByteArray())
        assertEquals(2, up.retention(drive, now))
        assertEquals(3, drive.batches().size); assertTrue(drive.files.containsKey("other"))
    }
}
