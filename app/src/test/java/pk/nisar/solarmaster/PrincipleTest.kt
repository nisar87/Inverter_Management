package pk.nisar.solarmaster

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

/** LAI-FINAL-01/02/03: principles beyond night demand — bounds, effect on the real planner, own tests, transfer, drift, triggers. */
class PrincipleTest {
    private fun ctx(adjust: PlanAdjustments = PlanAdjustments(), recovering: Boolean = false, harvestLow: Double = 9.0, remaining: Long? = null) =
        PlanningContext(1L, 2.0, 2.6, 3.2, 11.0, harvestLow, 12.0, 2.0, 80.0, 5.0, 9600.0, listOf(remaining, null), if (remaining != null) 0 else null, null,
            PumpEvidence.CLEAR, 600.0, Intent.AUTO, if (recovering) RecoveryAdvice(true, null, "TEST", null) else null, Policy(), 1.0, adjust)

    @Test fun everyParameterIsBoundedAndNeutralChangesNothing() {
        for (k in PrincipleKind.values()) {
            assertTrue(Principle.neutral(k).neutral)
            for (p in k.params) {
                val above = k.params.associate { it.name to it.neutral } + (p.name to p.max + 0.01)
                assertNull("${k.name}.${p.name} above its bound", runCatching { Principle(k, above) }.getOrNull())
            }
        }
        assertEquals(IntelligenceEngine.plan(ctx()), IntelligenceEngine.plan(ctx(PlanAdjustments.of(PrincipleKind.values().map { Principle.neutral(it) }))))
    }

    @Test fun cautiousPrinciplesOnlyEverRaiseTheReserveAndNeverMakeAnUnsafeOptionEligible() {
        val base = IntelligenceEngine.plan(ctx())
        val lessSolar = IntelligenceEngine.plan(ctx(PlanAdjustments(harvestFactor = 0.5), harvestLow = 4.0))
        assertTrue(lessSolar.requiredReservePct >= IntelligenceEngine.plan(ctx(harvestLow = 4.0)).requiredReservePct)
        val smallerBank = IntelligenceEngine.plan(ctx(PlanAdjustments(capacityFactor = 0.6)))
        assertTrue(smallerBank.requiredReservePct > base.requiredReservePct)
        val recovering = IntelligenceEngine.plan(ctx(PlanAdjustments(recoveryReservePct = 10.0), recovering = true))
        assertTrue("RECOVERY_LEARNED" in recovering.reserveReasons)
        assertEquals("not recovering: no effect", base.requiredReservePct, IntelligenceEngine.plan(ctx(PlanAdjustments(recoveryReservePct = 10.0))).requiredReservePct, 1e-9)
        // Out-of-range values passed by mistake are clamped, never trusted.
        assertEquals(IntelligenceEngine.plan(ctx(PlanAdjustments(capacityFactor = 0.6))).requiredReservePct,
            IntelligenceEngine.plan(ctx(PlanAdjustments(capacityFactor = 0.1))).requiredReservePct, 1e-9)
        assertEquals(base.requiredReservePct, IntelligenceEngine.plan(ctx(PlanAdjustments(capacityFactor = 3.0))).requiredReservePct, 1e-9)
        // Ranking principles never change which options are feasible.
        val ranked = IntelligenceEngine.plan(ctx(PlanAdjustments(budgetHeadroomPct = 30.0, costToleranceKwh = 1.0), remaining = 400))
        assertEquals(IntelligenceEngine.plan(ctx(remaining = 400)).outcomes.map { it.feasible }, ranked.outcomes.map { it.feasible })
    }

    private val start = LocalDate.of(2026, 9, 1)
    private fun days(n: Int, dusk: (Int) -> Double = { 85.0 }, night: (Int) -> Double = { 2.5 + (it % 5) * 0.2 }) =
        (0 until n).map { ReplayDay(start.plusDays(it.toLong()), night(it), 12.0, dusk(it)) }

    @Test fun eachKindHasItsOwnDeterministicTest() {
        val ev = ValidationEvidence(days(40), 9600.0, Policy())
        assertEquals(KnowledgeStatus.SIMULATION_TESTED, PrincipleValidation.evaluate(Principle(PrincipleKind.NIGHT_DEMAND, mapOf("demandMarginFactor" to 1.1, "extraReservePct" to 0.0)), ev).first)
        assertEquals("no recovering nights: not yet testable", KnowledgeStatus.HYPOTHESIS,
            PrincipleValidation.evaluate(Principle(PrincipleKind.CHARGE_RECOVERY, mapOf("recoveryReservePct" to 5.0)), ev).first)
        val withRecovery = ValidationEvidence(days(40, dusk = { if (it % 6 == 0) 50.0 else 85.0 }), 9600.0, Policy())
        assertNotEquals(KnowledgeStatus.HYPOTHESIS, PrincipleValidation.evaluate(Principle(PrincipleKind.CHARGE_RECOVERY, mapOf("recoveryReservePct" to 5.0)), withRecovery).first)
        assertEquals(KnowledgeStatus.SIMULATION_TESTED, PrincipleValidation.evaluate(Principle(PrincipleKind.GRID_BUDGET, mapOf("budgetHeadroomPct" to 20.0)), ev).first)
        // Solar: tested against issued forecasts and measured harvest.
        val over = (0 until 20).map { (if (it % 3 == 0) 10.0 else 8.0) to 9.0 }            // the low forecast was too high on 7 of 20 days
        val solar = Principle(PrincipleKind.SOLAR_RELIANCE, mapOf("harvestFactor" to 0.85))
        assertEquals(KnowledgeStatus.SIMULATION_TESTED, PrincipleValidation.evaluate(solar, ev.copy(forecasts = over)).first)
        assertEquals("never too high: discounting only costs", KnowledgeStatus.REJECTED,
            PrincipleValidation.evaluate(solar, ev.copy(forecasts = List(20) { 8.0 to 9.0 })).first)
        assertEquals(KnowledgeStatus.HYPOTHESIS, PrincipleValidation.evaluate(solar, ev.copy(forecasts = over.take(5))).first)
        assertEquals(KnowledgeStatus.HYPOTHESIS, PrincipleValidation.evaluate(solar.copy(), ValidationEvidence(null, 9600.0, Policy())).first)
    }

    @Test fun knowledgeTransfersByPhysicsNotByCopying() {
        val night = Principle(PrincipleKind.NIGHT_DEMAND, mapOf("demandMarginFactor" to 1.2, "extraReservePct" to 10.0))
        val bigger = EquipmentChange("battery", "flooded-lead-acid", "flooded-lead-acid", 5520.0, 10000.0)
        val t = PrincipleTransfer.transfer(night, bigger)
        assertEquals(1.2, t.principle!!["demandMarginFactor"], 1e-9)
        assertEquals("the same energy of margin on the larger bank", 10.0 * 5520 / 10000, t.principle!!["extraReservePct"], 1e-9)
        assertFalse(t.revalidate)
        val rec = Principle(PrincipleKind.CHARGE_RECOVERY, mapOf("recoveryReservePct" to 8.0))
        assertTrue(PrincipleTransfer.transfer(rec, bigger).let { it.principle != null && it.revalidate })
        assertNull("another chemistry: learned again", PrincipleTransfer.transfer(rec, bigger.copy(newChemistryFamily = "lithium")).principle)
        val cap = Principle(PrincipleKind.USABLE_CAPACITY, mapOf("capacityFactor" to 0.8))
        assertNull("the old bank's capacity is never the new bank's", PrincipleTransfer.transfer(cap, bigger).principle)
        val solar = Principle(PrincipleKind.SOLAR_RELIANCE, mapOf("harvestFactor" to 0.8))
        assertEquals("a battery change leaves the array's knowledge", solar, PrincipleTransfer.transfer(solar, bigger).principle)
        assertNull("a new array is learned again", PrincipleTransfer.transfer(solar, EquipmentChange("array", null, null, null, null)).principle)
        val grid = Principle(PrincipleKind.GRID_BUDGET, mapOf("budgetHeadroomPct" to 15.0))
        assertEquals(grid, PrincipleTransfer.transfer(grid, EquipmentChange("array", null, null, null, null)).principle)
    }

    @Test fun driftNeedsAClearlyWorseRecentRecord() {
        assertFalse(KnowledgeDrift.assess(List(20) { it % 5 != 0 }).drifted)
        assertTrue(KnowledgeDrift.assess(List(20) { true } + listOf(false, true, false, false, true, false, false, true)).drifted)
        assertFalse("too few recent outcomes", KnowledgeDrift.assess(listOf(false, false, false)).drifted)
        assertFalse("as bad as always: not drift", KnowledgeDrift.assess(List(20) { it % 2 == 0 } + List(8) { it % 2 == 0 }).drifted)
    }

    @Test fun daytimeTriggersNeedEnoughFinishedDays() {
        assertNull(DaytimeSignals.solarShortfall(List(4) { 10.0 to 6.0 }))
        val s = DaytimeSignals.solarShortfall(List(7) { 10.0 to if (it < 5) 7.0 else 10.0 })!!
        assertEquals(5, s.shortfall); assertTrue(s.ratio < 0.9)
        assertNull("a normal week", DaytimeSignals.solarShortfall(List(7) { 10.0 to 10.5 }))
        val r = PlanReplay.run(days(45, dusk = { 95.0 }, night = { 1.0 }), 9600.0, Policy(reservePct = 60.0))
        assertEquals(r.cautiousNights >= r.evaluated * 0.3 && r.unsafeNights == 0 && r.evaluated >= 14, DaytimeSignals.opportunity(r) != null)
    }

    @Test fun consult2RepliesAreValidatedOnThePhoneToo() {
        fun reply(props: JSONArray) = JSONObject().put("schema", "consult-2").put("interpretation", "x").put("missingInformation", JSONArray()).put("proposals", props)
            .put("conditions", JSONArray()).put("benefits", JSONArray()).put("drawbacks", JSONArray()).put("assumptions", JSONArray()).put("principles", JSONArray())
            .put("measurements", JSONArray()).put("confidence", "low")
        fun prop(k: String, v: JSONObject) = JSONObject().put("principle", k).put("values", v).put("appliesWhen", "always")
        val ok = ConsultCodec.parse(reply(JSONArray().put(prop("SOLAR_RELIANCE", JSONObject().put("harvestFactor", 0.8)))
            .put(prop("NIGHT_DEMAND", JSONObject().put("demandMarginFactor", 1.1).put("extraReservePct", 2.0)))), ConsultCodec.SCHEMA2)!!
        assertEquals(2, ok.proposals.size); assertEquals(1.1, ok.hypothesis!!.demandMarginFactor, 1e-9)
        assertNull(ConsultCodec.parse(reply(JSONArray().put(prop("USABLE_CAPACITY", JSONObject().put("capacityFactor", 1.1)))), ConsultCodec.SCHEMA2))
        assertNull(ConsultCodec.parse(reply(JSONArray().put(prop("CHARGE_CURRENT", JSONObject().put("amps", 30)))), ConsultCodec.SCHEMA2))
        assertNull(ConsultCodec.parse(reply(JSONArray().put(prop("SOLAR_RELIANCE", JSONObject().put("harvestFactor", 0.8).put("x", 1)))), ConsultCodec.SCHEMA2))
        assertNull("a consult-1 reply to a consult-2 request", ConsultCodec.parse(reply(JSONArray()).put("schema", "consult-1"), ConsultCodec.SCHEMA2))
    }
}
