package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** Historical-style scenarios through the same policy as the live controller. */
class ShadowReplayTest {
    private val t0 = 1_800_000_000_000L
    private fun minutes(n: Int, f: (Int) -> ReplaySample): List<ReplaySample> = (0 until n).map { f(it).copy(tMs = t0 + it * 60_000L) }
    private fun base(i: Int, solar: Double?, load: Double?, dis: Double?, reserve: Double? = 80.0) = ReplaySample(0, solar, load, dis, reserve, pumpTraining = TrainingState.VALID, pumpPattern = false)

    @Test fun nothingIsEverActuatedInSimulation() {
        val r = ShadowReplay.run(minutes(120) { base(it, if (it < 60) 2500.0 else 100.0, 600.0, if (it < 60) 0.0 else 500.0) }, mode = Commissioning.SIMULATION)
        assertTrue(r.requests.isNotEmpty())
        assertEquals(0, r.actuated)
    }
    @Test fun manualOnlyAlsoNeverActuates() {
        assertEquals(0, ShadowReplay.run(minutes(60) { base(it, 100.0, 600.0, 500.0) }, mode = Commissioning.MANUAL_ONLY, startClosed = false).actuated)
    }
    @Test fun lowReserveBringsTheGridBackAndDoesNotCutItAgain() {
        val r = ShadowReplay.run(minutes(90) { base(it, 2200.0, 700.0, 0.0, reserve = if (it < 20) 80.0 else 35.0) }, startClosed = false)
        assertEquals("RESERVE_NEEDED", r.requests.first().decision.reasons.first())
        assertEquals(Action.REQUEST_ON, r.requests.first().decision.action)
        assertTrue(r.steps.last().breakerClosed == true)
        assertTrue(r.requests.none { it.decision.action == Action.REQUEST_OFF })   // reserve stays low: the grid is kept
    }
    @Test fun heavyHouseLoadAtStrongSolarBringsTheGridBack() {
        val r = ShadowReplay.run(minutes(40) { base(it, 1800.0, 3000.0, 1200.0) }, startClosed = false)
        val first = r.requests.first()
        assertEquals(Action.REQUEST_ON, first.decision.action)
        assertEquals("EXCESSIVE_LOAD", first.decision.reasons.first())
        assertTrue(((first.sample.tMs - t0) / 60_000L) >= 5)                         // only after the deficit persisted
    }
    @Test fun aPassingCloudIsRiddenOut() {
        val r = ShadowReplay.run(minutes(60) { base(it, if (it in 30..33) 300.0 else 2400.0, 900.0, if (it in 30..33) 600.0 else 0.0) }, startClosed = false)
        assertTrue(r.requests.none { it.decision.action == Action.REQUEST_ON })
    }
    @Test fun heavyPumpNeverGetsTheGridCut() {
        val r = ShadowReplay.run(minutes(60) { base(it, 3000.0, 900.0, 0.0).copy(externalW = 1700.0) })
        assertTrue(r.requests.isEmpty())
        assertEquals("HEAVY_LOAD_ACTIVE", r.steps.last().decision.reasons.first())
    }
    @Test fun gridIsCutOnlyWithClearPumpEvidenceAndStableSun() {
        val r = ShadowReplay.run(minutes(60) { base(it, 3000.0, 900.0, 0.0) })
        val off = r.requests.first()
        assertEquals(Action.REQUEST_OFF, off.decision.action)
        assertTrue(((off.sample.tMs - t0) / 60_000L) >= 10)                          // stable-sun dwell
        val unconfirmed = ShadowReplay.run(minutes(60) { base(it, 3000.0, 900.0, 0.0).copy(pumpConfirmed = false) })
        assertTrue(unconfirmed.requests.isEmpty())
        assertEquals("PUMP_EVIDENCE_NOT_CONFIRMED", unconfirmed.steps.last().decision.reasons.first())
        val recent = ShadowReplay.run(minutes(60) { base(it, 3000.0, 900.0, 0.0).copy(minutesSincePumpEpisode = 4) })
        assertTrue(recent.requests.isEmpty())
    }
    @Test fun communicationFailureHoldsEverythingAndRecoversCleanly() {
        val samples = minutes(60) { i ->
            val out = i in 20..39
            base(i, 3000.0, 900.0, 0.0).copy(inverterAgeSec = if (out) 900 else 20, breakerAgeSec = if (i in 25..34) null else 20)
        }
        val r = ShadowReplay.run(samples)
        for (i in 20..39) assertEquals(Action.HOLD, r.steps[i].decision.action)
        assertTrue(r.steps.slice(25..34).all { it.decision.reasons.first() == "BREAKER_STATE_UNKNOWN" })
        assertTrue(r.steps.slice(20..24).all { it.decision.reasons.first() == "DATA_STALE" })
        assertEquals(null, r.steps[30].breakerClosed)
        assertTrue(r.requests.none { it.sample.tMs - t0 in 20 * 60_000L..39 * 60_000L })
    }
    @Test fun missingReserveNeverCutsTheGridAndAsksForItWhenDrainingOff() {
        assertTrue(ShadowReplay.run(minutes(60) { base(it, 3000.0, 900.0, 0.0, reserve = null) }).requests.isEmpty())
        val r = ShadowReplay.run(minutes(30) { base(it, 600.0, 1600.0, 900.0, reserve = null) }, startClosed = false)
        assertEquals("RESERVE_UNKNOWN_DISCHARGING", r.requests.first().decision.reasons.first())
    }
    @Test fun gridRestorationDoesNotFlapTheBreaker() {
        // Solar collapses at dusk, the grid is requested, then solar returns and the batteries recover: limits keep it to few changes.
        val r = ShadowReplay.run(minutes(240) { i ->
            val solar = when { i < 60 -> 3000.0; i < 120 -> 100.0; else -> 3000.0 }
            base(i, solar, 900.0, if (i in 60..119) 800.0 else 0.0, reserve = if (i in 60..119) 50.0 else 85.0)
        })
        assertTrue(r.requests.size <= 4)
        val times = r.requests.map { it.sample.tMs }
        assertTrue(times.zipWithNext().all { (a, b) -> b - a >= 10 * 60_000L })      // dwell respected
        assertTrue(r.steps.last().breakerClosed == false)                              // eventually back on solar
    }
    @Test fun stepsAreDeterministic() {
        val s = minutes(100) { base(it, if (it % 20 < 10) 2800.0 else 200.0, 900.0, if (it % 20 < 10) 0.0 else 400.0) }
        assertEquals(ShadowReplay.run(s).steps.map { it.decision }, ShadowReplay.run(s).steps.map { it.decision })
    }

    @Test fun missingOrExpiredPumpLearningNeverCutsTheGrid() {
        for (t in listOf(TrainingState.MISSING, TrainingState.EXPIRED)) {
            val r = ShadowReplay.run(minutes(60) { base(it, 3000.0, 900.0, 0.0).copy(pumpTraining = t, pumpPattern = null) })
            assertTrue("$t", r.requests.isEmpty())
        }
    }
    @Test fun manualKeepOffIsAlsoInhibitedByPumpEvidence() {
        val r = ShadowReplay.run(minutes(10) { base(it, 3000.0, 900.0, 0.0).copy(pumpTraining = TrainingState.MISSING, pumpPattern = null) }, intent = Intent.KEEP_OFF)
        assertTrue(r.requests.isEmpty()); assertEquals("PUMP_EVIDENCE_TRAINING_MISSING", r.steps.last().decision.reasons[1])
    }
}
