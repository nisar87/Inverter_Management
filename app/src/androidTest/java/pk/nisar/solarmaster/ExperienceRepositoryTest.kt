package pk.nisar.solarmaster

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.EquipmentProfiles
import pk.nisar.solarmaster.data.ExperienceRepository
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.*

/** LAI-01 on real Room: an episode is written once, completed honestly, and equipment profiles retire without losing history. */
class ExperienceRepositoryTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: HistoryDatabase
    private val b = PlanBinding("standalone", "e".repeat(32), "standalone")
    private val pc = PlanningContext(1L, 1.8, 2.4, 3.0, 11.0, 8.0, 10.0, 0.0, 85.0, 8.0, 9600.0, listOf(9_000L, 5_000L), 0, null, PumpEvidence.CLEAR, 600.0, Intent.AUTO, null)

    @Before fun setUp() { Store.init(ctx); db = Room.inMemoryDatabaseBuilder(ctx, HistoryDatabase::class.java).allowMainThreadQueries().build() }
    @After fun tearDown() { db.close() }

    @Test fun aNightPlanIsOneEpisodeAndASimulatedOutcomeNeverClaimsSuccess() {
        val plan = IntelligenceEngine.plan(pc)
        val e = ExperienceRepository.recordNightPlan(db, pc, plan, 29_000_000, 29_000_660, b, 1_000L)
        ExperienceRepository.recordNightPlan(db, pc, plan, 29_000_000, 29_000_660, b, 2_000L)
        assertEquals("written once", 1L, db.experience().count())
        assertEquals("SIMULATED", e.decisionStatus); assertEquals("PENDING", e.outcomeStatus); assertTrue(e.permanent)
        assertEquals(3, org.json.JSONArray(e.strategies).length())
        val rec = PlanRecord(29_000_000, 29_000_660, plan.chosen!!, 50.0, 3.0, b, DecisionStatus.SIMULATED, 1_000L)
        ExperienceRepository.complete(db, e, PlanOutcomes.evaluate(rec, b, GridDuringNight.OPEN_ALL, 2.5, 55.0), 3_000L)
        val done = db.experience().episode(e.episodeKey)!!
        assertNull("a simulated strategy is never judged successful", done.objectiveMet)
        assertFalse(JSONObject(done.outcome!!).getBoolean("strategyExecuted"))
        assertTrue(done.outcomeStatus in setOf("OBSERVED", "NOT_COMPARABLE"))
    }

    @Test fun aChangedBatteryRetiresTheOldProfileAndKeepsIt() {
        Store.set("sp_battery_sig", "sig-a"); Store.set("sp_battery_epoch", "")
        EquipmentProfiles.ensure(db, "standalone", 10L)
        val first = db.experience().activeProfile("battery")!!
        Store.set("sp_battery_sig", "sig-b"); Store.set("sp_battery_epoch", "2026-12-10")
        EquipmentProfiles.ensure(db, "standalone", 20L)
        val all = db.experience().profiles("battery")
        assertEquals(2, all.size)
        assertEquals(20L, all.first { it.epochId == first.epochId }.retiredAt)
        assertEquals(first.epochId, db.experience().activeProfile("battery")!!.predecessor)
    }
}
