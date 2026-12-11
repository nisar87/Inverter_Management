package pk.nisar.solarmaster

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.core.DayBinding
import pk.nisar.solarmaster.core.HistoryIdentity
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.*
import java.time.LocalDate

/** CP1-04 on a real Room database: a date-range confirmation moves only agreeing readings inside the range, once, for current equipment. */
class RangeConfirmationTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: HistoryDatabase
    private val eq = "c".repeat(32)
    private val zone = pk.nisar.solarmaster.core.MeterAccounting.zone
    private fun minute(date: String, hour: Int) = LocalDate.parse(date).atTime(hour, 0).atZone(zone).toEpochSecond() / 60
    private fun row(src: String, m: Long, pv: Double) = TelemetryRow(src, m, "import", null, null, null, null, 500.0, null, null, null, null, null, null, pv, "", "L", "0")

    @Before fun setUp() {
        Store.init(ctx); pk.nisar.solarmaster.data.DeviceLinkRepository.stopLoop()
        Store.set("install_member", ""); Store.set("server_url", "")
        Store.quiet("equipment_local_inverter", eq); Store.quiet("history_source_inverter", "")
        db = Room.inMemoryDatabaseBuilder(ctx, HistoryDatabase::class.java).allowMainThreadQueries().build()
        db.sources().add(HistorySourceRow("legacy-inverter", "inverter", "legacy", 0, null, 1, "UNVERIFIED", "legacy"))
        db.sources().add(HistorySourceRow("import-x", "inverter", "import", 0, null, 1, "UNVERIFIED", "import"))
        db.telemetry().insert(listOf(
            row("legacy-inverter", minute("2026-11-02", 10), 100.0), row("import-x", minute("2026-11-02", 10), 100.0),   // agree
            row("legacy-inverter", minute("2026-11-03", 10), 200.0), row("import-x", minute("2026-11-03", 10), 999.0),   // disagree
            row("import-x", minute("2026-11-04", 10), 300.0),
            row("legacy-inverter", minute("2026-11-20", 10), 400.0)))                                                      // outside
    }
    @After fun tearDown() { db.close(); Store.quiet("equipment_local_inverter", "") }

    @Test fun onlyAgreeingReadingsInsideTheRangeBecomeTrustedAndRepeatingChangesNothing() {
        val range = DayBinding.Range(LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-10"))
        assertEquals(2 to 1, HistorySources.confirmRange(db, HistoryIdentity.INVERTER, eq, range))
        val trusted = HistorySources.trusted(db, HistoryIdentity.INVERTER)
        val readings = History.trusted(db, 0, Long.MAX_VALUE)
        assertEquals(listOf(100.0, 300.0), readings.map { it.pvW })
        assertTrue(trusted.all { it.startsWith("conf-") })
        assertEquals("the disagreeing minute stays unconfirmed in both sources", 2, db.telemetry().rangeFor(listOf("legacy-inverter", "import-x"), minute("2026-11-03", 10), minute("2026-11-03", 10) + 1).size)
        assertEquals("outside the range is untouched", 1, db.telemetry().rangeFor(listOf("legacy-inverter"), minute("2026-11-20", 10), minute("2026-11-20", 10) + 1).size)
        assertEquals("applying the same confirmation again moves nothing", 0 to 1, HistorySources.confirmRange(db, HistoryIdentity.INVERTER, eq, range))
        assertEquals(listOf(100.0, 300.0), History.trusted(db, 0, Long.MAX_VALUE).map { it.pvW })
    }

    @Test fun aConfirmationForOtherEquipmentChangesNothing() {
        val range = DayBinding.Range(LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-30"))
        assertEquals(0 to 0, HistorySources.confirmRange(db, HistoryIdentity.INVERTER, "d".repeat(32), range))
        assertTrue(History.trusted(db, 0, Long.MAX_VALUE).isEmpty())
    }
}
