package pk.nisar.solarmaster

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.*
import pk.nisar.solarmaster.data.db.*
import java.io.File
import java.io.OutputStream

/** A fake Google Drive with failure injection: no network, no account. */
class FakeDrive : DriveService {
    class F(val id: String, val name: String, val parent: String?, var data: ByteArray, val folder: Boolean)
    val files = LinkedHashMap<String, F>()
    private val sessions = HashMap<String, Triple<String, String, java.io.ByteArrayOutputStream>>()
    var failChunkOnce: Int? = null; var crashChunkOnce: Int? = null; var revoked = false; var chunks = 0; var expireSessions = false
    private var n = 0
    private fun id() = "f${++n}"
    private fun check() { if (revoked) throw DriveAuthRevoked() }
    override fun folder(name: String, parent: String?): String { check()
        return files.values.firstOrNull { it.folder && it.name == name && it.parent == parent }?.id ?: id().also { files[it] = F(it, name, parent, ByteArray(0), true) } }
    override fun list(folderId: String): List<DriveFile> { check(); return files.values.filter { it.parent == folderId }.map { DriveFile(it.id, it.name, it.data.size.toLong(), if (it.folder) null else ArchiveFormat.md5(it.data)) } }
    override fun startUpload(name: String, parent: String, size: Long): String { check(); return "s${++n}".also { sessions[it] = Triple(name, parent, java.io.ByteArrayOutputStream()) } }
    override fun putChunk(session: String, data: ByteArray, offset: Long, total: Long): UploadStatus { check()
        val s = sessions[session] ?: return UploadStatus.Expired
        chunks++
        if (failChunkOnce == chunks) { failChunkOnce = null; throw DriveTransient("connection reset") }
        if (crashChunkOnce == chunks) { crashChunkOnce = null; throw IllegalStateException("process killed") }
        if (offset != s.third.size().toLong()) return UploadStatus.Partial(s.third.size().toLong())
        s.third.write(data)
        if (s.third.size().toLong() < total) return UploadStatus.Partial(s.third.size().toLong())
        sessions.remove(session); val f = F(id(), s.first, s.second, s.third.toByteArray(), false); files[f.id] = f; return UploadStatus.Done(f.id)
    }
    override fun status(session: String, total: Long): UploadStatus { check(); if (expireSessions) return UploadStatus.Expired
        return sessions[session]?.let { UploadStatus.Partial(it.third.size().toLong()) } ?: UploadStatus.Expired }
    override fun download(fileId: String, out: OutputStream) { check(); out.write(files.getValue(fileId).data) }
    fun dataFiles() = files.values.filter { !it.folder && it.name.endsWith(".sma") }
}

/** LAI-08/09/10 acceptance with a fake Drive: interrupted upload, corruption, revocation, offline, phone replacement, no duplicates. */
class ArchiveDriveTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: HistoryDatabase
    private val drive = FakeDrive()
    private val dir get() = File(ctx.cacheDir, "archive-test").apply { mkdirs() }
    private fun row(m: Long) = TelemetryRow("live-inverter", m, "live", 230.0, 50.0, 230.0, 600.0, 520.0, 17.0, 25.4, 3.0, 0.0, 80.0, 180.0, ((m * 7919) % 3200).toDouble(), "", "L", "0")
    private fun count() = db.openHelper.readableDatabase.query("SELECT COUNT(*), TOTAL(pvW) FROM telemetry").use { it.moveToFirst(); it.getLong(0) to it.getDouble(1) }

    @Before fun setUp() {
        Store.init(ctx); DeviceLinkRepository.stopLoop(); Store.set("install_member", ""); Store.set("server_url", "")
        listOf("id", "progress", "problem", "ran_day").forEach { Store.quiet("archive_${it}_standalone", "") }
        listOf("seq", "through", "snapshot_at", "pending_since", "verified_at", "export_at").forEach { Store.quiet("archive_${it}_standalone", 0L) }
        Store.secureSet("archive_key_standalone", "")
        db = Room.inMemoryDatabaseBuilder(ctx, HistoryDatabase::class.java).allowMainThreadQueries().build()
        db.sources().add(HistorySourceRow("live-inverter", "inverter", "live", 1, null, 1, "VERIFIED", "live"))
        db.telemetry().insert((0 until 150_000L).map { row(28_000_000 + it) })
        RecoveryRepository.database = { db }; ArchiveRepository.service = { drive }; ArchiveRepository.cacheDir = { dir }
    }
    @After fun tearDown() { db.close(); RecoveryRepository.database = { History.meterDatabase() }; ArchiveRepository.service = { null }; dir.deleteRecursively() }

    @Test fun anInterruptedUploadResumesWithoutDuplicatesAndOnlyVerifiedArchivesCount() {
        val recovery = ArchiveRepository.setUp(drive, 1_000L)
        assertEquals(32, recovery.length)                                  // 26 characters in seven groups of four, six dashes
        drive.failChunkOnce = 1                                             // a dropped connection on the first data chunk
        assertEquals("snapshot", ArchiveRepository.runOnce(2_000L))
        assertEquals(1, drive.dataFiles().size)
        assertEquals(2_000L, ArchiveRepository.status.value.verifiedThroughMs)
        // A process death in the middle of the next upload: the saved session resumes; the file is stored once.
        db.telemetry().insert((150_000L until 160_000L).map { row(28_000_000 + it) })
        drive.crashChunkOnce = drive.chunks + 1
        assertTrue(runCatching { ArchiveRepository.runOnce(3_000L) }.isFailure)
        assertEquals("verified-through does not move on a failed round", 2_000L, ArchiveRepository.status.value.verifiedThroughMs)
        assertEquals("delta", ArchiveRepository.runOnce(4_000L))
        assertEquals(2, drive.dataFiles().size)
        assertTrue("nothing plain in the archive", drive.files.values.none { String(it.data).contains("live-inverter") })
    }

    @Test fun aReplacementPhoneRecoversWithTheRecoveryKeyAndCorruptionIsRefused() {
        val recovery = ArchiveRepository.setUp(drive, 1_000L)
        ArchiveRepository.runOnce(2_000L)
        val id = Store.s("archive_id_standalone", "")
        val before = count()
        db.clearAllTables()
        assertEquals("That recovery key does not open this archive.", ArchiveRepository.recover(drive, id, ArchiveKeys.newRecoveryKey(), dir) { true })
        val msg = ArchiveRepository.recover(drive, id, recovery, dir) { true }
        assertTrue(msg, msg.startsWith("Recovered"))
        assertEquals(before, count())
        assertEquals("recovering again adds nothing", before, count().also { ArchiveRepository.recover(drive, id, recovery, dir) { true } })
        drive.dataFiles().first().data[100] = (drive.dataFiles().first().data[100] + 1).toByte()
        db.clearAllTables()
        assertTrue(ArchiveRepository.recover(drive, id, recovery, dir) { true }.contains("corrupted"))
        assertEquals("nothing is restored from a corrupted archive", 0L, count().first)
    }

    @Test fun revokedAccessOrNoConnectionPausesBackupsButNothingElse() {
        ArchiveRepository.setUp(drive, 1_000L)
        drive.revoked = true
        assertEquals("revoked", ArchiveRepository.runOnce(2_000L))
        assertTrue(ArchiveRepository.status.value.problem!!.contains("withdrawn"))
        assertNull(ArchiveRepository.status.value.verifiedThroughMs)
        assertEquals("retention waits for a verified archive", DataRetention.Hold.ARCHIVE_NOT_VERIFIED,
            DataRetention.plan(java.time.LocalDate.of(2026, 12, 10), java.time.LocalDate.of(2020, 1, 1), { true }, RetentionRepository.archive().first, RetentionRepository.archive().second, 0).hold)
        assertEquals(150_000L, count().first)
        drive.revoked = false; ArchiveRepository.service = { throw DriveTransient("offline") }
        assertEquals("offline", ArchiveRepository.runOnce(3_000L))
        ArchiveRepository.service = { drive }
        assertEquals("snapshot", ArchiveRepository.runOnce(4_000L))
    }
}
