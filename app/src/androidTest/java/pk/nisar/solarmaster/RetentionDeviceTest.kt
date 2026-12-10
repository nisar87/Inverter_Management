package pk.nisar.solarmaster

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.core.MeterAccounting
import pk.nisar.solarmaster.core.DataRetention
import pk.nisar.solarmaster.data.RetentionRepository
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.*

/** LAI-07 acceptance: the three-year boundary prunes eligible raw data and never permanent knowledge. */
class RetentionDeviceTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: HistoryDatabase
    private val now = System.currentTimeMillis()
    private val zone = MeterAccounting.zone
    private val old = MeterAccounting.date(now).minusDays(DataRetention.RAW_DAYS + 2)
    private fun minute(d: java.time.LocalDate) = d.atStartOfDay(zone).toEpochSecond() / 60

    @Before fun setUp() {
        Store.init(ctx); pk.nisar.solarmaster.data.DeviceLinkRepository.stopLoop(); Store.set("install_member", ""); Store.set("server_url", "")
        db = Room.inMemoryDatabaseBuilder(ctx, HistoryDatabase::class.java).allowMainThreadQueries().build()
        RetentionRepository.database = { db }
        db.sources().add(HistorySourceRow("live-inverter", "inverter", "live", 1, null, 1, "VERIFIED", "live"))
        val rows = (0 until 1440L).map { TelemetryRow("live-inverter", minute(old) + it, "live", null, null, null, null, 500.0, null, 25.0, 2.0, 0.0, 70.0, null, 900.0, "", "L", "0") } +
            (0 until 10L).map { TelemetryRow("live-inverter", minute(MeterAccounting.date(now).minusDays(1)) + it, "live", null, null, null, null, 500.0, null, 25.0, 2.0, 0.0, 70.0, null, 900.0, "", "L", "0") }
        db.telemetry().insert(rows)
        val oldMs = old.atStartOfDay(zone).toInstant().toEpochMilli() + 3_600_000
        db.decisions().add(DecisionRow(0, oldMs, "AUTO", "HOLD", "DWELL", false, "SIMULATION", ""))
        db.decisions().add(DecisionRow(0, oldMs, "AUTO", "REQUEST_OFF", "SOLAR_SUFFICIENT", false, "SIMULATION", ""))
        db.decisions().add(DecisionRow(0, oldMs, "AUTO", "HOLD", "INTERLOCK,IL_RUNWAY_SHORT", false, "SIMULATION", ""))
        db.experience().insertEpisode(ExperienceEpisode(episodeKey = "standalone|NIGHT_PLAN|1", installation = "standalone", kind = "NIGHT_PLAN", startedAt = oldMs, endedAt = oldMs,
            equipment = "{}", engineVersion = "e", policyVersion = "p", situation = "{}", features = "{}", strategies = "[]", chosen = null, confidence = "LOW", consultationKey = null,
            knowledgeUsed = "[]", decisionStatus = "SIMULATED", authority = "standalone", outcome = "{}", outcomeStatus = "OBSERVED", objectiveMet = null, permanent = true, createdAt = oldMs, updatedAt = oldMs))
    }
    @After fun tearDown() { db.close(); RetentionRepository.database = { History.meterDatabase() }; RetentionRepository.archive = { false to null } }

    @Test fun theThreeYearBoundaryPrunesRawDataButNeverPermanentKnowledge() {
        RetentionRepository.archive = { true to null }
        assertEquals("an unverified archive holds everything", DataRetention.Hold.ARCHIVE_NOT_VERIFIED, RetentionRepository.run(now)!!.hold)
        assertEquals(1450, db.telemetry().count())
        assertNotNull("the summary is made before anything is pruned", db.retention().summary(old.toString()))
        RetentionRepository.archive = { true to MeterAccounting.date(now) }
        val r = RetentionRepository.run(now)!!
        assertEquals(DataRetention.Hold.NONE, r.hold); assertEquals(1440, r.telemetry); assertEquals(1, r.decisions)
        assertEquals("recent minutes stay", 10, db.telemetry().count())
        assertEquals(0.9 * 24, db.retention().summary(old.toString())!!.pvKwh!!, 1e-6)
        assertEquals("significant decisions stay", 2, db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM decision").use { it.moveToFirst(); it.getInt(0) })
        assertEquals("episodes are permanent", 1L, db.experience().count())
    }
}
