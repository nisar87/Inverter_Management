package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** LAI-01/02: episode evidence keeps normalised and absolute features; missing evidence stays missing; confidence follows evidence. */
class ExperienceModelTest {
    private fun ctx(night: Double? = 3.0, harvest: Double? = 8.0, bank: Double? = 9600.0) = PlanningContext(1L, night?.let { it * 0.6 }, night?.let { it * 0.8 }, night, 11.0,
        harvest, harvest, 0.0, 80.0, 8.0, bank, listOf(9_000L, 5_000L), 0, null, PumpEvidence.CLEAR, 600.0, Intent.AUTO, null)

    @Test fun featuresAreNormalisedWithTheAbsoluteLimitsBesideThem() {
        val f = ExperienceModel.features(ctx(), 12)
        val usable = (80.0 - 20.0) * 9600.0 / 100_000.0
        assertEquals(3.0 / usable, f.getDouble("nightOverUsable"), 1e-9)
        assertEquals(8.0 / 3.0, f.getDouble("harvestOverNight"), 1e-9)
        assertEquals(90.0 / 3.0, f.getDouble("headroomOverNight"), 1e-9)
        assertEquals("winter", f.getString("season"))
        assertEquals(9600.0, f.getJSONObject("abs").getDouble("bankWh"), 0.0)
        // The same ratios at twice the scale are a different situation in absolute terms.
        val big = ExperienceModel.features(ctx(night = 6.0, harvest = 16.0, bank = 19200.0), 12)
        assertEquals(f.getDouble("nightOverUsable"), big.getDouble("nightOverUsable"), 1e-9)
        assertNotEquals(f.getJSONObject("abs").getDouble("nightHighKwh"), big.getJSONObject("abs").getDouble("nightHighKwh"), 0.0)
    }

    @Test fun missingEvidenceIsNullNeverZero() {
        val f = ExperienceModel.features(ctx(night = null, harvest = null), 6)
        assertTrue(f.isNull("nightOverUsable")); assertTrue(f.isNull("harvestOverNight")); assertTrue(f.getJSONObject("abs").isNull("nightHighKwh"))
    }

    @Test fun confidenceFollowsTheEvidenceAndEveryStrategyIsKeptWithItsReasons() {
        assertEquals(ExperienceModel.Confidence.LOW, ExperienceModel.confidence(IntelligenceEngine.plan(ctx(night = null))))
        assertEquals(ExperienceModel.Confidence.MEDIUM, ExperienceModel.confidence(IntelligenceEngine.plan(ctx(harvest = null))))
        assertEquals(ExperienceModel.Confidence.HIGH, ExperienceModel.confidence(IntelligenceEngine.plan(ctx())))
        val s = ExperienceModel.strategies(IntelligenceEngine.plan(ctx(night = null)))
        assertEquals(3, s.length())
        assertTrue((0 until 3).map { s.getJSONObject(it) }.filter { it.getString("strategy") != "GRID_ON" }.all { it.getJSONArray("rejectedBecause").length() > 0 })
    }
}
