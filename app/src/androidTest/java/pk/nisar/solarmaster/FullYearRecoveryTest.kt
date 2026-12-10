package pk.nisar.solarmaster

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.data.RecoveryRepository
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.*
import java.io.File

/**
 * Item 3: a full year of minute telemetry (525 600 rows) through the encrypted recovery package on the device: export, validation,
 * an interrupted restore that changes nothing, a complete restore, a repeat that adds nothing, row-for-row integrity, and the time,
 * file size and memory it takes (written to product-review/profile-recovery.txt).
 */
class FullYearRecoveryTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var source: HistoryDatabase
    private lateinit var target: HistoryDatabase
    private val pass = "owner recovery phrase".toCharArray()
    private val file get() = File(ctx.cacheDir, "full-year.txt")
    private val cut get() = File(ctx.cacheDir, "full-year-cut.txt")
    private val minutes = 525_600
    private val first = 28_000_000L
    private var peakHeap = 0L
    private val sampler = Thread { val rt = Runtime.getRuntime(); while (!Thread.currentThread().isInterrupted) { peakHeap = maxOf(peakHeap, rt.totalMemory() - rt.freeMemory()); try { Thread.sleep(50) } catch (e: InterruptedException) { return@Thread } } }

    private fun db(name: String): HistoryDatabase { ctx.deleteDatabase(name); return Room.databaseBuilder(ctx, HistoryDatabase::class.java, name).build() }
    private fun pv(m: Long) = ((m * 7919) % 3200).toDouble()

    @Before fun setUp() {
        Store.init(ctx); pk.nisar.solarmaster.data.DeviceLinkRepository.stopLoop()
        Store.set("install_member", ""); Store.set("server_url", ""); Store.quiet("equipment_local_inverter", "e".repeat(32)); Store.quiet("recovery_restore_journal", "")
        source = db("fy-source.db"); target = db("fy-target.db")
        source.sources().add(HistorySourceRow("live-inverter", "inverter", "live", 1, null, 1, "VERIFIED", "live"))
        var m = first
        while (m < first + minutes) {
            val batch = (m until minOf(m + 10_000, first + minutes)).map { TelemetryRow("live-inverter", it, "live", 230.0, 50.0, 230.0, 600.0, 520.0, 17.0, 25.4, 3.0, 0.0, 80.0, 180.0, pv(it), "", "L", "0") }
            source.runInTransaction(Runnable { source.telemetry().insert(batch) })
            m += 10_000
        }
        sampler.isDaemon = true; sampler.start()
    }
    @After fun tearDown() {
        sampler.interrupt(); source.close(); target.close(); file.delete(); cut.delete()
        ctx.deleteDatabase("fy-source.db"); ctx.deleteDatabase("fy-target.db")
        RecoveryRepository.database = { History.meterDatabase() }; Store.quiet("equipment_local_inverter", "")
    }

    private fun count(d: HistoryDatabase) = d.openHelper.readableDatabase.query("SELECT COUNT(*), TOTAL(pvW) FROM telemetry").use { it.moveToFirst(); it.getLong(0) to it.getDouble(1) }

    @Test fun aFullYearRestoresOnceIntactAndAnInterruptionChangesNothing() {
        val log = StringBuilder()
        fun timed(name: String, f: () -> Unit) { val t = System.nanoTime(); f(); log.append("$name=${(System.nanoTime() - t) / 1_000_000}ms ") }
        RecoveryRepository.database = { source }
        timed("export") { file.bufferedWriter().use { RecoveryRepository.create(it, pass) } }
        RecoveryRepository.database = { target }
        lateinit var review: RecoveryRepository.Review
        timed("review") { review = RecoveryRepository.review(file, pass) }
        assertTrue(review.summary(), review.ok); assertEquals(minutes.toLong(), review.tableRows["telemetry"])

        // Interrupted: the last chunk is missing. The transaction rolls back; the journal says so.
        cut.bufferedWriter().use { w -> file.bufferedReader().use { r -> var prev: String? = null; while (true) { val l = r.readLine() ?: break; prev?.let { w.write(it); w.write("\n") }; prev = l } } }
        assertTrue(runCatching { RecoveryRepository.apply(cut, pass, review) }.isFailure)
        assertEquals(0L, count(target).first); assertTrue(RecoveryRepository.interrupted())

        lateinit var applied: RecoveryRepository.Applied
        timed("restore") { applied = RecoveryRepository.apply(file, pass, review) }
        assertEquals(minutes.toLong(), applied.added["telemetry"]); assertFalse(RecoveryRepository.interrupted())
        assertEquals("row-for-row integrity", count(source), count(target))

        lateinit var again: RecoveryRepository.Applied
        timed("repeat") { again = RecoveryRepository.apply(file, pass, RecoveryRepository.review(file, pass)) }
        assertNull(again.added["telemetry"]); assertEquals(minutes.toLong(), again.present["telemetry"]); assertEquals(count(source), count(target))

        val line = "PROFILE_RECOVERY rows=$minutes fileBytes=${file.length()} ${log}peakHeapMB=${peakHeap / (1024 * 1024)} maxHeapMB=${Runtime.getRuntime().maxMemory() / (1024 * 1024)}"
        File(File(ctx.getExternalFilesDir(null), "product-review").apply { mkdirs() }, "profile-recovery.txt").writeText(line + "\n")
        assertTrue(line, peakHeap < Runtime.getRuntime().maxMemory() / 2)
    }
}
