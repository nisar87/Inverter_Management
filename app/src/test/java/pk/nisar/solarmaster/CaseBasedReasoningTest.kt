package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** LAI-02 acceptance: familiar situations reuse validated experience; unfamiliar or conflicting ones are recognised as such. */
class CaseBasedReasoningTest {
    private val bat = "b".repeat(32)
    private fun f(night: Double = 3.0, usable: Double = 5.7, harvest: Double = 2.7, season: String = "winter", battery: String? = bat) =
        CaseFeatures(night / usable, harvest, 30.0, 8.0, season, night, usable, 9600.0, battery)
    private fun case(i: Int, ratio: Double?, feat: CaseFeatures = f()) = PastCase("k$i", feat, ratio, true, i.toLong())

    @Test fun aFamiliarSituationReusesWhatSimilarNightsShowed() {
        val a = CaseBasedReasoning.assess(f(), (1..6).map { case(it, 1.1 + it * 0.01) })
        assertEquals(Familiarity.FAMILIAR, a.familiarity)
        assertTrue(a.demandCorrection > 1.1 && a.demandCorrection <= 1.17)
        assertEquals(6, a.knowledgeUsed.size)
    }

    @Test fun theCorrectionOnlyEverMakesThePlanMoreCautiousAndIsBounded() {
        assertEquals(1.0, CaseBasedReasoning.assess(f(), (1..6).map { case(it, 0.6) }).demandCorrection, 0.0)
        assertEquals(1.5, CaseBasedReasoning.assess(f(), (1..6).map { case(it, 3.0) }).demandCorrection, 0.0)
        val pc = PlanningContext(1L, 1.8, 2.4, 3.0, 11.0, 8.0, 10.0, 0.0, 85.0, 8.0, 9600.0, listOf(9_000L, 5_000L), 0, null, PumpEvidence.CLEAR, 600.0, Intent.AUTO, null)
        assertTrue(IntelligenceEngine.requiredReserve(pc.copy(demandCorrection = 1.3)).first > IntelligenceEngine.requiredReserve(pc).first)
        assertEquals(IntelligenceEngine.requiredReserve(pc).first, IntelligenceEngine.requiredReserve(pc.copy(demandCorrection = 0.5)).first, 0.0)
    }

    @Test fun anotherBatteryOrADifferentScaleIsNotApplicableEvenWhenRatiosMatch() {
        val other = (1..6).map { case(it, 1.3, f(battery = "c".repeat(32))) }
        assertEquals(Familiarity.UNFAMILIAR, CaseBasedReasoning.assess(f(), other).familiarity)
        val bigger = (1..6).map { case(it, 1.3, f(night = 6.0, usable = 11.4, harvest = 2.7)) }   // same ratios, twice the energy
        assertEquals(Familiarity.UNFAMILIAR, CaseBasedReasoning.assess(f(), bigger).familiarity)
        assertEquals(listOf("NO_EXPERIENCE_YET"), CaseBasedReasoning.assess(f(), emptyList()).reasons)
    }

    @Test fun similarCasesThatDisagreeAreFlaggedNotAveraged() {
        val a = CaseBasedReasoning.assess(f(), listOf(case(1, 0.5), case(2, 0.55), case(3, 1.3), case(4, 1.35)))
        assertTrue(a.conflicting); assertEquals(Familiarity.PARTIAL, a.familiarity); assertTrue("SIMILAR_CASES_DISAGREE" in a.reasons)
        assertTrue(a.demandCorrection >= 1.0)
    }

    @Test fun aDifferentSeasonLowersSimilarity() {
        assertTrue(CaseBasedReasoning.similarity(f(), f()) > CaseBasedReasoning.similarity(f(), f(season = "summer")))
    }
}
