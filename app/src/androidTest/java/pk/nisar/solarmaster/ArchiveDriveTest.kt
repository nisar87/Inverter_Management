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

/**
 * A fake Google Drive with failure injection: no network, no account. File contents live on disk (as on a real service), so the
 * app's memory use can be measured honestly; the listing carries each file's MD5 as Drive does.
 */
class FakeDrive(private val store: File) : DriveService {
    inner class F(val id: String, val name: String, val parent: String?, val folder: Boolean) {
        val path get() = File(store, id)
        var md5: String? = null
        val size get() = if (folder) 0L else path.length()
        fun bytes() = path.readBytes()
    }
    val files = LinkedHashMap<String, F>()
    private val sessions = HashMap<String, Triple<String, String, File>>()
    var failChunkOnce: Int? = null; var crashChunkOnce: Int? = null; var revoked = false; var chunks = 0; var expireSessions = false
    /** Called when a file has been stored completely (before the upload call returns): lets a test kill the "process" there. */
    var afterStored: (String) -> Unit = {}
    /** When false the listing gives no MD5 (the app must then read the file back to verify it). */
    var listMd5 = true
    private var n = 0
    init { store.mkdirs() }
    private fun id() = "f${++n}"
    private fun check() { if (revoked) throw DriveAuthRevoked() }
    override fun folder(name: String, parent: String?): String { check()
        return files.values.firstOrNull { it.folder && it.name == name && it.parent == parent }?.id ?: id().also { files[it] = F(it, name, parent, true) } }
    override fun list(folderId: String): List<DriveFile> { check(); return files.values.filter { it.parent == folderId }.map { DriveFile(it.id, it.name, it.size, if (it.folder || !listMd5) null else it.md5) } }
    override fun startUpload(name: String, parent: String, size: Long): String { check()
        return "s${++n}".also { sessions[it] = Triple(name, parent, File(store, "$it.part").apply { delete() }) } }
    override fun putChunk(session: String, data: ByteArray, offset: Long, total: Long): UploadStatus { check()
        val s = sessions[session] ?: return UploadStatus.Expired
        chunks++
        if (failChunkOnce == chunks) { failChunkOnce = null; throw DriveTransient("connection reset") }
        if (crashChunkOnce == chunks) { crashChunkOnce = null; throw IllegalStateException("process killed") }
        if (offset != s.third.length()) return UploadStatus.Partial(s.third.length())
        s.third.appendBytes(data)
        if (s.third.length() < total) return UploadStatus.Partial(s.third.length())
        sessions.remove(session)
        val f = F(id(), s.first, s.second, false); s.third.renameTo(f.path); f.md5 = ArchiveFormat.digests(f.path).second; files[f.id] = f
        afterStored(f.name)
        return UploadStatus.Done(f.id)
    }
    override fun status(session: String, total: Long): UploadStatus { check(); if (expireSessions) return UploadStatus.Expired
        return sessions[session]?.let { UploadStatus.Partial(it.third.length()) } ?: UploadStatus.Expired }
    override fun download(fileId: String, out: OutputStream) { check(); files.getValue(fileId).path.inputStream().use { it.copyTo(out, 64 * 1024) } }
    fun dataFiles() = files.values.filter { !it.folder && it.name.endsWith(".sma") }
    fun manifests() = files.values.filter { !it.folder && it.name.startsWith("manifest-") }
    /** Damage a stored file in place; the listing's MD5 follows the content, as on Drive. */
    fun corrupt(f: F) { val b = f.bytes(); b[100] = (b[100] + 1).toByte(); f.path.writeBytes(b); f.md5 = ArchiveFormat.md5(b) }
    /** A second file with an existing name (Drive allows that), with different content. */
    fun duplicateDamaged(f: F) { val c = F(id(), f.name, f.parent, false); f.path.copyTo(c.path); files[c.id] = c; corrupt(c) }
    fun remove(f: F) { files.remove(f.id); f.path.delete() }
    fun injectFile(name: String, parent: String, content: ByteArray) { val c = F(id(), name, parent, false); c.path.writeBytes(content); c.md5 = ArchiveFormat.md5(content); files[c.id] = c }
}

/**
 * LAI-08/09/10 and LAI-FINAL-04 through the production repository with a fake Drive: interrupted upload and export, interrupted
 * manifest commit, expired sessions, late imports and corrected knowledge in incremental archives, duplicate and damaged files,
 * missing parts, a damaged newest record, a stale or second writer, authority lost mid-round, revocation, offline, phone replacement
 * and pairing afterwards.
 */
class ArchiveDriveTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: HistoryDatabase
    private lateinit var drive: FakeDrive
    private val dir get() = File(ctx.cacheDir, "archive-test").apply { mkdirs() }
    private val recoverDir get() = File(ctx.cacheDir, "archive-recover").apply { mkdirs() }
    private var scope = "standalone"
    private fun row(m: Long) = TelemetryRow("live-inverter", m, "live", 230.0, 50.0, 230.0, 600.0, 520.0, 17.0, 25.4, 3.0, 0.0, 80.0, 180.0, ((m * 7919) % 3200).toDouble(), "", "L", "0")
    private fun count() = db.openHelper.readableDatabase.query("SELECT COUNT(*), TOTAL(pvW) FROM telemetry").use { it.moveToFirst(); it.getLong(0) to it.getDouble(1) }
    private fun s(name: String) = Store.s("archive_${name}_$scope", "")
    private fun l(name: String) = Store.l("archive_${name}_$scope", 0)
    private fun knowledge(status: String, updated: Long) = KnowledgeItem(knowledgeKey = "night-plan-hypothesis", revision = 1, scope = "INSTALLATION",
        installation = "standalone", equipmentEpoch = "b".repeat(32), topic = "night-plan", statement = "s", parameters = "{}", applicability = "{}",
        status = status, origin = "AI", provenance = "{}", support = 0, contradict = 0, current = true, createdAt = 1, updatedAt = updated)

    @Before fun setUp() {
        Store.init(ctx); DeviceLinkRepository.stopLoop(); Store.set("install_member", ""); Store.set("server_url", "")
        for (sc in listOf("standalone", "inst-test-installation", "inst-other-installation")) {
            listOf("id", "progress", "problem", "ran_day", "pending", "keyring", "installation").forEach { Store.quiet("archive_${it}_$sc", "") }
            listOf("seq", "through", "snapshot_at", "pending_since", "verified_at", "change_mark").forEach { Store.quiet("archive_${it}_$sc", 0L) }
            Store.secureSet("archive_key_$sc", "")
        }
        Store.quiet("archive_owner_scope", ""); Store.quiet("archive_adopt_refused", ""); Store.quiet(ArchiveRepository.CAPTURE_GAP, false)
        drive = FakeDrive(File(ctx.cacheDir, "fake-drive").apply { deleteRecursively() })
        db = Room.inMemoryDatabaseBuilder(ctx, HistoryDatabase::class.java).allowMainThreadQueries().build()
        db.sources().add(HistorySourceRow("live-inverter", "inverter", "live", 1, null, 1, "VERIFIED", "live"))
        db.telemetry().insert((0 until 150_000L).map { row(28_000_000 + it) })
        scope = "standalone"
        ArchiveRepository.scopeOf = { scope }
        RecoveryRepository.database = { db }; ArchiveRepository.service = { drive }; ArchiveRepository.cacheDir = { dir }; ArchiveRepository.mayWrite = { true }
    }
    @After fun tearDown() {
        db.close(); RecoveryRepository.database = { History.meterDatabase() }; ArchiveRepository.service = { null }
        ArchiveRepository.mayWrite = { !DeviceLinkRepository.member || DeviceLinkRepository.mayDecide() }
        ArchiveRepository.scopeOf = { DeviceLinkRepository.installationScope() }
        dir.deleteRecursively(); recoverDir.deleteRecursively(); File(ctx.cacheDir, "fake-drive").deleteRecursively()
    }

    /** An "offline" round only means the fake Drive was not reachable at that instant (an app background job on the emulator can race the test);
     *  work waits, nothing is lost. A real failure still shows: the same call is repeated, never a different expectation. */
    private fun settledRun(now: Long): String {
        var r = ArchiveRepository.runOnce(now)
        var n = 0
        while (r == "offline" && n++ < 3) { Thread.sleep(300); r = ArchiveRepository.runOnce(now) }
        return r
    }

    @Test fun anInterruptedUploadResumesWithoutDuplicatesAndOnlyVerifiedArchivesCount() {
        val recovery = setUpArchive()
        assertEquals(32, recovery.length)                                  // 26 characters in seven groups of four, six dashes
        drive.failChunkOnce = drive.chunks + 1                              // a dropped connection on the first data chunk
        assertEquals("snapshot", settledRun(2_000L))
        assertEquals(1, drive.dataFiles().size)
        assertEquals(2_000L, ArchiveRepository.status.value.verifiedThroughMs)
        // A process death in the middle of the next upload: the saved session resumes; the file is stored once.
        db.telemetry().insert((150_000L until 160_000L).map { row(28_000_000 + it) })
        drive.crashChunkOnce = drive.chunks + 1
        assertTrue(runCatching { settledRun(3_000L) }.isFailure)
        assertEquals("verified-through does not move on a failed round", 2_000L, ArchiveRepository.status.value.verifiedThroughMs)
        assertEquals("delta", settledRun(4_000L))
        assertEquals(2, drive.dataFiles().size)
        assertEquals("the resumed round covers what existed when it was exported", 3_000L, ArchiveRepository.status.value.verifiedThroughMs)
        assertTrue("nothing plain in the archive", drive.files.values.filter { !it.folder }.none { String(it.bytes()).contains("live-inverter") })
    }

    @Test fun anExpiredSessionAndAMissingChecksumStillEndInOneVerifiedFile() {
        setUpArchive()
        drive.crashChunkOnce = drive.chunks + 1
        assertTrue(runCatching { settledRun(2_000L) }.isFailure)
        drive.expireSessions = true; drive.listMd5 = false                  // the session is gone and the listing gives no MD5
        assertEquals("snapshot", settledRun(3_000L))
        assertEquals(1, drive.dataFiles().size)
        assertEquals(1, drive.manifests().size)
    }

    @Test fun anInterruptedLocalExportIsNeverUploadedAsFinished() {
        setUpArchive()
        // Leftovers of an export killed while writing, and a pending record pointing at a file that never got renamed into place.
        File(dir, "archive-1500.tmp").writeText("partial")
        File(dir, "archive-1500-snapshot.sma").writeText("partial")
        Store.quiet("archive_pending_standalone", "{\"file\":\"archive-1500-snapshot.sma\",\"name\":\"snapshot-000001-aaaaaaaaaaaa.sma\",\"kind\":\"snapshot\"," +
            "\"exportAt\":1500,\"sha\":\"" + "0".repeat(64) + "\",\"md5\":\"" + "0".repeat(32) + "\",\"size\":7,\"changeTo\":0}")
        assertEquals("snapshot", settledRun(2_000L))
        assertEquals(1, drive.dataFiles().size)
        assertTrue("the partial export was not uploaded", drive.dataFiles().single().size > 1000)
        assertFalse(File(dir, "archive-1500.tmp").exists())
        val id = s("id"); db.clearAllTables()
        assertTrue(ArchiveRepository.recover(drive, id, recoveryOf(), recoverDir) { true }.startsWith("Recovered"))
    }

    private var lastRecovery = ""
    private fun recoveryOf() = lastRecovery
    private fun setUpArchive(now: Long = 1_000L) = ArchiveRepository.setUp(drive, now).also { lastRecovery = it }

    @Test fun lateImportsCorrectedKnowledgeAndAnsweredConsultationsGoIntoTheNextIncrementalArchive() {
        val recovery = setUpArchive()
        db.experience().insertKnowledge(knowledge("SIMULATION_TESTED", 10))
        db.experience().insertConsultation(AiConsultation(requestKey = "r1", installation = "standalone", trigger = "UNFAMILIAR", schemaVersion = 1, evidence = "{}",
            provider = null, model = null, response = null, validation = "PENDING", validationReason = "", costMicroUsd = null, createdAt = 10, answeredAt = null))
        assertEquals("snapshot", settledRun(2_000L))
        // After the snapshot: readings measured two years earlier are imported, the knowledge is contradicted, the consultation answered.
        db.telemetry().insert((0 until 500L).map { row(26_000_000 + it) })
        db.openHelper.writableDatabase.execSQL("UPDATE knowledge_item SET status = 'CONTRADICTED', updatedAt = 20 WHERE knowledgeKey = 'night-plan-hypothesis'")
        val c = db.experience().consultation("r1")!!
        db.experience().updateConsultation(c.copy(validation = "REJECTED", answeredAt = 30))
        assertEquals("delta", settledRun(3_000L))
        assertTrue("the delta is small: only what changed", drive.dataFiles().minOf { it.size } < drive.dataFiles().maxOf { it.size } / 10)
        val before = count()
        val id = s("id"); db.clearAllTables()
        val msg = ArchiveRepository.recover(drive, id, recovery, recoverDir) { true }
        assertTrue(msg, msg.startsWith("Recovered 2"))
        assertEquals(before, count())
        assertEquals("the late import is in the archive", 500, db.telemetry().rangeFor(listOf("live-inverter"), 26_000_000, 26_000_500).size)
        assertEquals("CONTRADICTED", db.experience().knowledgeHistory("night-plan-hypothesis").single().status)
        assertEquals("REJECTED", db.experience().consultation("r1")!!.validation)
    }

    @Test fun aManifestThatReachedDriveBeforeThePhoneRecordedItIsCommittedNotRepeated() {
        setUpArchive()
        drive.afterStored = { name -> if (name.startsWith("manifest-")) { drive.afterStored = {}; throw IllegalStateException("process killed") } }
        assertTrue(runCatching { settledRun(2_000L) }.isFailure)
        assertEquals(0L, l("through"))
        assertEquals("committed-earlier-round", settledRun(3_000L))
        assertEquals(2_000L, l("through"))
        assertEquals(1, drive.dataFiles().size); assertEquals(1, drive.manifests().size)
        db.telemetry().insert((150_000L until 150_100L).map { row(28_000_000 + it) })
        assertEquals("delta", settledRun(4_000L))
        assertEquals(2, drive.manifests().size)
    }

    @Test fun aStalePhoneContinuesTheChainFromDriveAndASecondWriterIsNeverOverwritten() {
        setUpArchive()
        assertEquals("snapshot", settledRun(2_000L))
        // This phone's own record is behind Drive (another phone with the key archived meanwhile): the chain continues from Drive.
        Store.quiet("archive_seq_standalone", 0L)
        db.telemetry().insert((150_000L until 150_100L).map { row(28_000_000 + it) })
        assertEquals("delta", settledRun(3_000L))
        assertNotNull(drive.manifests().firstOrNull { it.name == "manifest-000002.json" })
        // Another writer creates manifest 3 between this phone's listing and its own write: nothing is overwritten or recorded.
        db.telemetry().insert((150_100L until 150_200L).map { row(28_000_000 + it) })
        val folder = drive.files.values.first { it.folder && it.name == s("id") }.id
        drive.afterStored = { name -> if (name.endsWith(".sma")) { drive.afterStored = {}; drive.injectFile("manifest-000003.json", folder, "{\"body\":{},\"mac\":\"x\"}".toByteArray()) } }
        assertEquals("conflict", settledRun(4_000L))
        assertEquals(3_000L, l("through"))
        // The next round finds a record it cannot verify at the top: it starts a fresh full chain, and recovery uses that.
        assertEquals("snapshot", settledRun(5_000L))
        val before = count(); val id = s("id"); db.clearAllTables()
        assertTrue(ArchiveRepository.recover(drive, id, lastRecovery, recoverDir) { true }.startsWith("Recovered"))
        assertEquals(before, count())
    }

    @Test fun authorityLostDuringARoundRecordsNothing() {
        setUpArchive()
        var allowed = true
        ArchiveRepository.mayWrite = { allowed }
        drive.afterStored = { name -> if (name.endsWith(".sma")) allowed = false }
        assertEquals("context-changed", settledRun(2_000L))
        assertEquals(0, drive.manifests().size)
        assertEquals(0L, l("through"))
        allowed = true; drive.afterStored = {}
        assertEquals("snapshot", settledRun(3_000L))
        assertEquals("the already uploaded file is reused, not uploaded twice", 1, drive.dataFiles().size)
    }

    @Test fun aReplacementPhoneRecoversWithTheRecoveryKeyAndDamageIsHandled() {
        val recovery = setUpArchive()
        settledRun(2_000L)
        db.telemetry().insert((150_000L until 150_100L).map { row(28_000_000 + it) })
        settledRun(3_000L)
        val id = s("id")
        val before = count()
        db.clearAllTables()
        assertEquals("That recovery key does not open this archive.", ArchiveRepository.recover(drive, id, ArchiveKeys.newRecoveryKey(), recoverDir) { true })
        // A damaged duplicate of a part (same name) is skipped; the intact copy is used.
        drive.duplicateDamaged(drive.dataFiles().first())
        val msg = ArchiveRepository.recover(drive, id, recovery, recoverDir) { true }
        assertTrue(msg, msg.startsWith("Recovered"))
        assertEquals(before, count())
        assertEquals("recovering again adds nothing", before, count().also { ArchiveRepository.recover(drive, id, recovery, recoverDir) { true } })
        // Every copy of a part damaged: refused. A part missing: refused. Nothing restored either way.
        drive.dataFiles().filter { it.name == drive.dataFiles().first().name }.forEach { drive.corrupt(it) }
        db.clearAllTables()
        assertTrue(ArchiveRepository.recover(drive, id, recovery, recoverDir) { true }.contains("corrupted"))
        assertEquals("nothing is restored from a corrupted archive", 0L, count().first)
        drive.remove(drive.dataFiles().last())
        assertTrue(ArchiveRepository.recover(drive, id, recovery, recoverDir) { true }.let { it.contains("missing") || it.contains("corrupted") })
        assertEquals(0L, count().first)
    }

    @Test fun aDamagedNewestRecordBlocksAnIncompleteRestoreUntilAFreshChainExists() {
        val recovery = setUpArchive()
        settledRun(2_000L)
        db.telemetry().insert((150_000L until 150_100L).map { row(28_000_000 + it) })
        settledRun(3_000L)
        drive.corrupt(drive.manifests().first { it.name == "manifest-000002.json" })
        val id = s("id"); val before = count()
        // A replacement phone (its own empty database) cannot restore: an older state is never presented as complete.
        val target = Room.inMemoryDatabaseBuilder(ctx, HistoryDatabase::class.java).allowMainThreadQueries().build()
        try {
            RecoveryRepository.database = { target }
            assertTrue(ArchiveRepository.recover(drive, id, recovery, recoverDir) { true }.contains("incomplete"))
            assertEquals(0, target.telemetry().count())
            // The phone that still has the data notices the damaged record and starts a fresh full chain.
            RecoveryRepository.database = { db }
            assertEquals("snapshot", settledRun(4_000L))
            RecoveryRepository.database = { target }
            assertTrue(ArchiveRepository.recover(drive, id, recovery, recoverDir) { true }.startsWith("Recovered"))
            assertEquals(before.first, target.telemetry().count().toLong())
        } finally { target.close(); RecoveryRepository.database = { db } }
    }

    /** Final acceptance item 1: an archive moves to a newly paired installation only if its authenticated manifests name it. */
    @Test fun afterRecoveryAndFreshPairingTheSameArchiveContinuesButNeverIntoAnotherInstallation() {
        scope = "inst-test-installation"
        val recovery = setUpArchive()
        assertEquals("snapshot", settledRun(2_000L))
        val id = s("id")
        // A replacement phone: nothing on it, unpaired, recovers with the key.
        Store.quiet("archive_id_inst-test-installation", ""); Store.secureSet("archive_key_inst-test-installation", ""); Store.quiet("archive_owner_scope", "")
        scope = "standalone"
        db.clearAllTables()
        assertTrue(ArchiveRepository.recover(drive, id, recovery, recoverDir) { true }.startsWith("Recovered"))
        // Paired first with an unrelated installation: the archive is not carried there.
        scope = "inst-other-installation"
        assertFalse(ArchiveRepository.configured)
        ArchiveRepository.refreshStatus()
        assertTrue(ArchiveRepository.status.value.problem!!.contains("another installation"))
        assertEquals("not-configured", settledRun(3_000L))
        assertEquals(1, drive.manifests().size)
        // Paired with its own installation: the archive moves with the phone and the chain continues (with a full snapshot first).
        scope = "inst-test-installation"
        assertTrue(ArchiveRepository.configured)
        assertEquals(id, s("id"))
        db.telemetry().insert((150_000L until 150_100L).map { row(28_000_000 + it) })
        assertEquals("snapshot", settledRun(4_000L))
        assertEquals(2, drive.manifests().size)
        assertEquals("then incremental again", "delta", settledRun(5_000L))
    }

    @Test fun anArchiveMadeBeforePairingIsNotCarriedIntoAnInstallation() {
        setUpArchive()                                                    // made on an unpaired phone: bound to no installation
        assertEquals("snapshot", settledRun(2_000L))
        scope = "inst-test-installation"
        assertFalse("pairing alone does not prove the backup belongs to this installation", ArchiveRepository.configured)
        ArchiveRepository.refreshStatus()
        assertTrue(ArchiveRepository.status.value.problem!!.contains("installation"))
        // The owner sees the true reason: the phone's own archive predates linking; it is not "another installation".
        assertFalse(ArchiveRepository.status.value.problem!!.contains("another installation"))
        assertTrue(ArchiveRepository.status.value.problem!!.contains("before the phone was linked"))
    }

    /** Final acceptance item 2: recovering onto a phone that already holds data proves nothing about that data being archived. */
    @Test fun recoveryOntoANonEmptyPhoneArchivesNothingUnprovenUntilAFullSnapshotIsVerified() {
        val recovery = setUpArchive()
        assertEquals("snapshot", settledRun(2_000L))
        val id = s("id")
        Store.quiet("archive_id_standalone", ""); Store.secureSet("archive_key_standalone", "")
        db.clearAllTables()
        val sql = db.openHelper.writableDatabase
        ChangeCapture.install(sql)
        db.sources().add(HistorySourceRow("other-inverter", "inverter", "live", 1, null, 1, "VERIFIED", "live"))
        db.telemetry().insert((0 until 500L).map { row(40_000_000 + it).copy(sourceKey = "other-inverter") })   // local readings not in any archive
        val localChanges = ChangeCapture.maxSeq(sql)
        assertTrue(ArchiveRepository.recover(drive, id, recovery, recoverDir) { true }.startsWith("Recovered"))
        assertNull("nothing counts as archived yet", ArchiveRepository.status.value.verifiedThroughMs)
        assertEquals("retention holds", DataRetention.Hold.ARCHIVE_NOT_VERIFIED, DataRetention.plan(java.time.LocalDate.of(2026, 12, 10),
            java.time.LocalDate.of(2020, 1, 1), { true }, RetentionRepository.archive().first, RetentionRepository.archive().second, 0).hold)
        assertTrue("the local readings' change entries are kept", sql.query("SELECT COUNT(*) FROM archive_change WHERE seq <= $localChanges").use { it.moveToFirst(); it.getLong(0) } >= 500)
        assertEquals("the next archive is a full snapshot", "snapshot", settledRun(3_000L))
        assertEquals(3_000L, ArchiveRepository.status.value.verifiedThroughMs)
        // The local readings are now provably in the archive.
        db.clearAllTables()
        assertTrue(ArchiveRepository.recover(drive, id, recovery, recoverDir) { true }.startsWith("Recovered"))
        assertEquals(500, db.telemetry().rangeFor(listOf("other-inverter"), 0, Long.MAX_VALUE).size)
    }

    /** Final acceptance item 3: a round started for one installation never records anything once another is selected. */
    @Test fun aRoundStartedForOneInstallationNeverWritesIntoANewlySelectedOne() {
        scope = "inst-test-installation"
        setUpArchive()
        drive.afterStored = { name -> if (name.endsWith(".sma")) scope = "inst-other-installation" }
        assertEquals("context-changed", settledRun(2_000L))
        assertEquals(0, drive.manifests().size)
        assertEquals("nothing recorded for the installation it began under", 0L, Store.l("archive_through_inst-test-installation", 0))
        assertEquals("nothing written into the newly selected one", "", Store.s("archive_id_inst-other-installation", ""))
        assertEquals("", Store.s("archive_pending_inst-other-installation", ""))
        drive.afterStored = {}
        scope = "inst-test-installation"
        assertEquals("snapshot", settledRun(3_000L))
    }

    @Test fun revokedAccessOrNoConnectionPausesBackupsButNothingElse() {
        setUpArchive()
        drive.revoked = true
        assertEquals("revoked", settledRun(2_000L))
        assertTrue(ArchiveRepository.status.value.problem!!.contains("withdrawn"))
        assertNull(ArchiveRepository.status.value.verifiedThroughMs)
        assertEquals("retention waits for a verified archive", DataRetention.Hold.ARCHIVE_NOT_VERIFIED,
            DataRetention.plan(java.time.LocalDate.of(2026, 12, 10), java.time.LocalDate.of(2020, 1, 1), { true }, RetentionRepository.archive().first, RetentionRepository.archive().second, 0).hold)
        assertEquals(150_000L, count().first)
        drive.revoked = false; ArchiveRepository.service = { throw DriveTransient("offline") }
        assertEquals("offline", ArchiveRepository.runOnce(3_000L))
        ArchiveRepository.service = { drive }
        assertEquals("snapshot", settledRun(4_000L))
    }
}
