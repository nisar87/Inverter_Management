package pk.nisar.solarmaster

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

/** LAI-03/12: AI replies are validated again on the phone; only simulation and outcomes promote knowledge; contradiction retires it. */
class KnowledgeTest {
    private fun reply(over: (JSONObject) -> Unit = {}) = JSONObject().put("schema", "consult-1").put("interpretation", "Demand ran high.")
        .put("missingInformation", JSONArray()).put("proposal", JSONObject().put("strategy", "SOLAR_BATTERY_THEN_GRID").put("demandMarginFactor", 1.2).put("extraReservePct", 5))
        .put("conditions", JSONArray()).put("benefits", JSONArray()).put("drawbacks", JSONArray()).put("assumptions", JSONArray())
        .put("principles", JSONArray().put(JSONObject().put("statement", "Plan from the upper end in winter.").put("appliesWhen", "Winter")))
        .put("measurements", JSONArray()).put("confidence", "medium").also(over)

    @Test fun aValidReplyBecomesABoundedHypothesisAndAnythingElseIsRefused() {
        val ok = ConsultCodec.parse(reply())!!
        assertEquals(PlanningHypothesis(1.2, 5.0), ok.hypothesis)
        assertNull(ConsultCodec.parse(reply { it.getJSONObject("proposal").put("demandMarginFactor", 0.9) }))
        assertNull(ConsultCodec.parse(reply { it.getJSONObject("proposal").put("extraReservePct", 30) }))
        assertNull(ConsultCodec.parse(reply { it.getJSONObject("proposal").put("strategy", "OPEN_BREAKER") }))
        assertNull(ConsultCodec.parse(reply { it.put("interpretation", "Run `adb shell` now") }))
        assertNull(ConsultCodec.parse(reply { it.put("extra", 1) }))
        assertTrue(runCatching { PlanningHypothesis(0.8, 0.0) }.isFailure)
    }

    @Test fun simulationMustNotAddUnsafeNightsNorMuchNeedlessCaution() {
        val start = LocalDate.of(2026, 9, 1)
        val days = (0 until 40).map { ReplayDay(start.plusDays(it.toLong()), if (it % 9 == 8) 5.2 else 2.6 + (it % 4) * 0.2, 12.0, 80.0) }
        val base = PlanReplay.run(days, 9600.0)
        val cautious = PlanReplay.run(days, 9600.0, Policy(), 1.3)
        val (ok, why) = KnowledgeValidation.simulate(base, cautious)
        assertTrue(why, cautious.unsafeNights <= base.unsafeNights)
        assertEquals(ok, cautious.cautiousNights <= base.cautiousNights + maxOf(2, cautious.evaluated / 5))
        assertFalse(KnowledgeValidation.simulate(base, PlanReplay.run(days.take(10), 9600.0)).first)
    }

    @Test fun outcomesPromoteAndContradictionRetires() {
        assertEquals(KnowledgeStatus.OBSERVED, KnowledgeValidation.afterOutcomes(KnowledgeStatus.SIMULATION_TESTED, 3, 0))
        assertEquals(KnowledgeStatus.ESTABLISHED, KnowledgeValidation.afterOutcomes(KnowledgeStatus.OBSERVED, 10, 1))
        assertEquals(KnowledgeStatus.CONTRADICTED, KnowledgeValidation.afterOutcomes(KnowledgeStatus.ESTABLISHED, 5, 3))
        assertEquals("an unvalidated suggestion is never promoted by outcomes", KnowledgeStatus.AI_SUGGESTION, KnowledgeValidation.afterOutcomes(KnowledgeStatus.AI_SUGGESTION, 50, 0))
        assertFalse(KnowledgeStatus.AI_SUGGESTION.usable); assertTrue(KnowledgeStatus.SIMULATION_TESTED.usable)
    }
}
