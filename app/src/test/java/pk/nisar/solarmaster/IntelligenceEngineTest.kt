package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** FINAL-01: the unified intelligence, including adverse scenarios. Safety, manual intent and battery protection dominate. */
class IntelligenceEngineTest {
    private fun ctx(nightHigh: Double? = 3.0, harvestLow: Double? = 8.0, harvest: Double? = 10.0, reserve: Double? = 85.0, bank: Double? = 4800.0 * 2,
                    remaining: Long? = 9_000, pump: PumpEvidence = PumpEvidence.CLEAR, intent: Intent = Intent.AUTO, price: Long? = null, todayLeft: Double? = 0.0) =
        PlanningContext(1L, nightHigh?.let { it * 0.6 }, nightHigh?.let { it * 0.8 }, nightHigh, 11.0, harvestLow, harvest, todayLeft, reserve, 10.0, bank,
            listOf(remaining, 5_000L), 0, price, pump, 600.0, intent, null)

    @Test fun theRequirementUsesTheHighLearnedNightDemandAndAddsMarginsForWhatIsNotKnown() {
        val (known, r1) = IntelligenceEngine.requiredReserve(ctx())
        assertTrue("NIGHT_DEMAND_HIGH" in r1)
        assertEquals(20.0 + 3.0 * 1000 / 9600 * 100, known, 0.01)
        val (unq, r2) = IntelligenceEngine.requiredReserve(ctx(nightHigh = null))
        assertTrue("NIGHT_DEMAND_UNQUALIFIED" in r2); assertTrue(unq > Policy().reservePct)
        val (noHarvest, r3) = IntelligenceEngine.requiredReserve(ctx(harvestLow = null, harvest = null))
        assertTrue("HARVEST_NOT_LEARNED" in r3); assertTrue(noHarvest > known)
        val (weak, r4) = IntelligenceEngine.requiredReserve(ctx(harvestLow = 1.0))
        assertTrue("WEAK_HARVEST_TOMORROW" in r4); assertTrue(weak > known)
    }

    @Test fun manualIntentDominatesAndUnsafeKeepOffFallsBackToTheGridWithReasons() {
        assertEquals(Strategy.GRID_ON, IntelligenceEngine.plan(ctx(intent = Intent.KEEP_ON)).chosen)
        val ok = IntelligenceEngine.plan(ctx(intent = Intent.KEEP_OFF))
        assertNotEquals(Strategy.GRID_ON, ok.chosen)
        val unsafe = IntelligenceEngine.plan(ctx(intent = Intent.KEEP_OFF, reserve = 25.0))
        assertEquals(Strategy.GRID_ON, unsafe.chosen); assertTrue(unsafe.why.startsWith("Keep OFF is not safe"))
    }

    @Test fun pumpEvidenceOrUnknownBatteryBlocksEveryBatteryStrategy() {
        for (c in listOf(ctx(pump = PumpEvidence.PUMP_ACTIVE), ctx(reserve = null), ctx(nightHigh = null))) {
            val p = IntelligenceEngine.plan(c)
            assertEquals(Strategy.GRID_ON, p.chosen)
            assertTrue(p.outcomes.filter { it.strategy != Strategy.GRID_ON }.none { it.feasible })
        }
    }

    @Test fun aHighDemandNightThatWouldDrainTheBankIsNotRunOnBattery() {
        val p = IntelligenceEngine.plan(ctx(nightHigh = 7.0, reserve = 80.0))
        val through = p.outcomes.first { it.strategy == Strategy.SOLAR_BATTERY_THROUGH_NIGHT }
        assertFalse(through.feasible); assertTrue("DAWN_BELOW_FLOOR" in through.blockedBy || "BELOW_REQUIRED_RESERVE" in through.blockedBy)
    }

    @Test fun withoutAVerifiedPriceThePlanStaysDeterministicAndInventsNoCost() {
        val a = IntelligenceEngine.plan(ctx()); val b = IntelligenceEngine.plan(ctx())
        assertEquals(a, b); assertTrue(a.outcomes.all { it.costPaisa == null })
        assertTrue(a.why.contains("cost not verified"))
        val priced = IntelligenceEngine.plan(ctx(price = 4_000))
        assertNotNull(priced.outcomes.first { it.strategy == Strategy.GRID_ON }.costPaisa)
    }

    @Test fun aTightMeterBudgetPrefersTheLeastGridEnergyTheBatterySafelyAllows() {
        val p = IntelligenceEngine.plan(ctx(remaining = 200))
        assertTrue(p.why.contains("meter allowance is tight"))
        assertEquals(p.outcomes.filter { it.feasible && it.strategy != Strategy.GRID_ON }.minOf { it.gridKwhHigh ?: 99.0 },
            p.outcomes.first { it.strategy == p.chosen }.gridKwhHigh ?: 99.0, 0.0)
    }

    @Test fun plansAreScoredAgainstWhatActuallyHappened() {
        val pred = PlanPrediction(0L, Strategy.SOLAR_BATTERY_THROUGH_NIGHT, 40.0, 3.0)
        assertEquals(true, PlanScoring.score(pred, 45.0, 2.8).conservative); assertEquals(true, PlanScoring.score(pred, 45.0, 2.8).demandWithinBand)
        assertEquals(false, PlanScoring.score(pred, 30.0, 4.0).conservative); assertEquals(false, PlanScoring.score(pred, 30.0, 4.0).demandWithinBand)
        assertNull(PlanScoring.score(pred, null, null).conservative)
    }

    @Test fun theVerifiedMarginalPriceIsTheSlopeBetweenTypicalAndHighAndNothingOtherwise() {
        fun sc(u: Long, c: Long) = pk.nisar.solarmaster.core.FinanceScenario(u, c, null, null, null)
        val p = pk.nisar.solarmaster.core.SharedFinanceProjection(10_000, 10, sc(15_000, 400_000), sc(18_000, 500_000), sc(20_000, 580_000))
        assertEquals(4_000L, pk.nisar.solarmaster.data.VerifiedCost.slope(p))        // 80 000 paisa over 20 kWh
        assertNull(pk.nisar.solarmaster.data.VerifiedCost.slope(p.copy(high = sc(18_000, 500_000))))
        pk.nisar.solarmaster.data.VerifiedCost.clear()
        assertNull(pk.nisar.solarmaster.data.VerifiedCost.marginalPaisaPerKwh(0))
        pk.nisar.solarmaster.data.VerifiedCost.offer(0, p)
        assertNull("not until the server accepted it", pk.nisar.solarmaster.data.VerifiedCost.marginalPaisaPerKwh(0))
        pk.nisar.solarmaster.data.VerifiedCost.confirm(0)
        assertEquals(4_000L, pk.nisar.solarmaster.data.VerifiedCost.marginalPaisaPerKwh(0))
        assertNull("other meter", pk.nisar.solarmaster.data.VerifiedCost.marginalPaisaPerKwh(1))
        pk.nisar.solarmaster.data.VerifiedCost.clear()
    }
}
