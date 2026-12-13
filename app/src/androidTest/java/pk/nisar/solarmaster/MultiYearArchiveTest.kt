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

/**
 * LAI-FINAL-04 at realistic scale through the production repository: three years of minute telemetry (1 576 800 rows) archived to
 * a fake Drive with a dropped connection and a killed process during the upload, then a late import of readings two years old and a
 * contradicted knowledge revision carried by the next incremental archive, then recovery onto an empty phone database. Checks row
 * counts and totals, that nothing is uploaded twice, and memory and time (product-review/profile-archive.txt).
 */
class MultiYearArchiveTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var source: HistoryDatabase
    private lateinit var target: HistoryDatabase
    private lateinit var drive: FakeDrive
    private val minutes = 3 * 525_600
    private val first = 27_000_000L
    private var peakHeap = 0L
    private val sampler = Thread { val rt = Runtime.getRuntime(); while (!Thread.currentThread().isInterrupted) { peakHeap = maxOf(peakHeap, rt.totalMemory() - rt.freeMemory()); try { Thread.sleep(50) } catch (e: InterruptedException) { return@Thread } } }
    private val dir get() = File(ctx.cacheDir, "my-archive").apply { mkdirs() }
    private val recoverDir get() = File(ctx.cacheDir, "my-recover").apply { mkdirs() }
    private fun db(name: String): HistoryDatabase { ctx.deleteDatabase(name); return Room.databaseBuilder(ctx, HistoryDatabase::class.java, name).build() }
    private fun row(m: Long) = TelemetryRow("live-inverter", m, "live", 230.0, 50.0, 230.0, 600.0, 520.0, 17.0, 25.4, 3.0, 0.0, 80.0, 180.0, ((m * 7919) % 3200).toDouble(), "", "L", "0")
    private fun count(d: HistoryDatabase) = d.openHelper.readableDatabase.query("SELECT COUNT(*), TOTAL(pvW) FROM telemetry").use { it.moveToFirst(); it.getLong(0) to it.getDouble(1) }

    @Before fun setUp() {
        Store.init(ctx); DeviceLinkRepository.stopLoop(); Store.set("install_member", ""); Store.set("server_url", "")
        listOf("id", "progress", "problem", "ran_day", "pending", "keyring").forEach { Store.quiet("archive_${it}_standalone", "") }
        listOf("seq", "through", "snapshot_at", "pending_since", "verified_at", "change_mark").forEach { Store.quiet("archive_${it}_standalone", 0L) }
        Store.secureSet("archive_key_standalone", ""); Store.quiet("archive_owner_scope", ""); Store.quiet("recovery_restore_journal", "")
        drive = FakeDrive(File(ctx.cacheDir, "my-drive").apply { deleteRecursively() })
        source = db("my-source.db"); target = db("my-target.db")
        source.sources().add(HistorySourceRow("live-inverter", "inverter", "live", 1, null, 1, "VERIFIED", "live"))
        var m = first
        while (m < first + minutes) {
            val batch = (m until minOf(m + 20_000, first + minutes)).map { row(it) }
            source.runInTransaction(Runnable { source.telemetry().insert(batch) })
            m += 20_000
        }
        source.experience().insertKnowledge(KnowledgeItem(knowledgeKey = "night-plan-hypothesis", revision = 1, scope = "INSTALLATION", installation = "standalone",
            equipmentEpoch = "b".repeat(32), topic = "night-plan", statement = "s", parameters = "{}", applicability = "{}", status = "OBSERVED", origin = "AI",
            provenance = "{}", support = 5, contradict = 0, current = true, createdAt = 1, updatedAt = 10))
        ArchiveRepository.scopeOf = { "standalone" }; ArchiveRepository.mayWrite = { true }
        RecoveryRepository.database = { source }; ArchiveRepository.service = { drive }; ArchiveRepository.cacheDir = { dir }
        sampler.isDaemon = true; sampler.start()
    }
    @After fun tearDown() {
        sampler.interrupt(); source.close(); target.close()
        ctx.deleteDatabase("my-source.db"); ctx.deleteDatabase("my-target.db")
        RecoveryRepository.database = { History.meterDatabase() }; ArchiveRepository.service = { null }
        ArchiveRepository.mayWrite = { !DeviceLinkRepository.member || DeviceLinkRepository.mayDecide() }
        ArchiveRepository.scopeOf = { DeviceLinkRepository.installationScope() }
        dir.deleteRecursively(); recoverDir.deleteRecursively(); File(ctx.cacheDir, "my-drive").deleteRecursively()
    }

    @Test fun threeYearsArchiveThroughFailuresAndRecoverExactlyOnceInBoundedMemory() {
        val log = StringBuilder()
        fun <T> timed(name: String, f: () -> T): T { val t = System.nanoTime(); try { return f() } finally { log.append("$name=${(System.nanoTime() - t) / 1_000_000}ms ") } }
        val recovery = ArchiveRepository.setUp(drive, 1_000L)
        // Both failures are set early, so they fire whatever the export size turns out to be (the old +3/+8 needed at least 8 chunks of
        // 1 MiB; a smaller export finished without any failure and the test could not tell why).
        drive.failChunkOnce = drive.chunks + 1                                     // a dropped connection at the first data chunk
        drive.crashChunkOnce = drive.chunks + 3                                    // and the process killed a little later
        val chunksAtStart = drive.chunks
        // The dropped connection makes a round return "offline" (work waits, nothing lost). The kill must still come, so after an
        // "offline" round the kill is set for the very next chunk and the round is repeated (at most 3 rounds).
        var interrupted = runCatching { timed("snapshot-interrupted") { ArchiveRepository.runOnce(2_000L) } }
        var round = 0
        while (interrupted.isSuccess && interrupted.getOrNull() == "offline" && round++ < 3) {
            drive.crashChunkOnce = drive.chunks + 1
            interrupted = runCatching { timed("snapshot-interrupted-$round") { ArchiveRepository.runOnce(2_000L + round) } }
        }
        assertTrue("the upload should have been killed, but runOnce returned '${interrupted.getOrNull()}'; chunks sent ${drive.chunks - chunksAtStart}" +
            " (chunk ${ArchiveFormat.CHUNK} bytes), files on drive ${drive.files.values.map { it.name to it.size }}, archive problem '${Store.s("archive_problem_standalone", "")}'," +
            " source rows ${count(source)}, $log", interrupted.isFailure)
        assertEquals(0L, Store.l("archive_through_standalone", 0))
        val chunksBefore = drive.chunks
        assertEquals("snapshot", timed("snapshot-resumed") { ArchiveRepository.runOnce(3_000L) })
        val snapshot = drive.dataFiles().single()
        assertTrue("the resumed upload sent only the rest of the file: ${drive.chunks - chunksBefore} chunks for ${snapshot.size} bytes", (drive.chunks - chunksBefore).toLong() * ArchiveFormat.CHUNK < snapshot.size + 2L * ArchiveFormat.CHUNK)
        // Two years later readings are imported late; a knowledge revision is contradicted.
        source.telemetry().insert((0 until 43_200L).map { row(first - 2 * 525_600 + it) })
        source.openHelper.writableDatabase.execSQL("UPDATE knowledge_item SET status = 'CONTRADICTED', updatedAt = 20")
        assertEquals("delta", timed("delta") { ArchiveRepository.runOnce(4_000L) })
        val delta = drive.dataFiles().first { it.name.startsWith("delta") }
        assertTrue("the delta carries only what changed: delta ${delta.size} bytes, snapshot ${snapshot.size} bytes", delta.size < snapshot.size / 20)
        // A replacement phone with an empty database recovers everything, once.
        RecoveryRepository.database = { target }
        Store.quiet("archive_id_standalone", ""); Store.secureSet("archive_key_standalone", "")
        val id = drive.files.values.first { it.folder && it.parent != null }.name
        val msg = timed("recover") { ArchiveRepository.recover(drive, id, recovery, recoverDir) { true } }
        assertTrue(msg, msg.startsWith("Recovered 2"))
        assertEquals("row-for-row", count(source), count(target))
        assertEquals("CONTRADICTED", target.experience().knowledgeHistory("night-plan-hypothesis").single().status)
        val again = timed("recover-again") { ArchiveRepository.recover(drive, id, recovery, recoverDir) { true } }
        assertTrue(again, again.contains("(0 rows)"))
        assertEquals(count(source), count(target))
        val line = "PROFILE_ARCHIVE rows=${minutes + 43_200} snapshotBytes=${snapshot.size} deltaBytes=${delta.size} ${log}peakHeapMB=${peakHeap / (1024 * 1024)} " +
            "maxHeapMB=${Runtime.getRuntime().maxMemory() / (1024 * 1024)}"
        File(File(ctx.getExternalFilesDir(null), "product-review").apply { mkdirs() }, "profile-archive.txt").writeText(line + "\n")
        assertTrue("memory stays bounded: $line", peakHeap < Runtime.getRuntime().maxMemory() / 2)
    }
}
