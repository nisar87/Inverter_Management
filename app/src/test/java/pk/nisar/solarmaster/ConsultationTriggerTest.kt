package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.AiConsultant

/** LAI-03: every automatic consultation reason comes from measured evidence, with the safety-relevant ones first. */
class ConsultationTriggerTest {
    private fun case(i: Int, ratio: Double?, conservative: Boolean?, season: String = "winter") =
        PastCase("k$i", CaseFeatures(0.5, 1.0, 1.0, 10.0, season, 8.0, 9.0, 9600.0, "b"), ratio, conservative, 1_000L - i)
    private val familiar = CaseBasedReasoning.assess(CaseFeatures(0.5, 1.0, 1.0, 10.0, "winter", 8.0, 9.0, 9600.0, "b"),
        (0 until 10).map { case(it, 1.0, true) })
    private val normal = ExperienceModel.Confidence.HIGH

    @Test fun nothingUnusualMeansNoConsultation() {
        val s = AiConsultant.signals((0 until 10).map { case(it, 1.0, true) }, null, "winter")
        assertEquals(AiConsultant.Signals(), s)
        assertNull(AiConsultant.trigger(familiar, false, false, normal, s))
    }

    @Test fun eachMeasuredSignalHasItsOwnReason() {
        val ineffective = AiConsultant.signals((0 until 5).map { case(it, 1.0, it == 1) }, null, "winter")
        assertTrue(ineffective.repeatedlyIneffective)
        assertEquals("REPEATEDLY_INEFFECTIVE", AiConsultant.trigger(familiar, true, false, normal, ineffective))

        val demand = AiConsultant.signals(listOf(case(0, 1.4, true), case(1, 1.3, true), case(2, 1.0, true)), null, "winter")
        assertTrue(demand.abnormalDemand)
        assertEquals("ABNORMAL_DEMAND", AiConsultant.trigger(familiar, false, false, normal, demand))

        val declining = BatteryTrendReport("200-400", BackupTrend.DECLINING, 80.0, 60.0, 5, 5)
        assertEquals("BATTERY_BEHAVIOUR", AiConsultant.trigger(familiar, false, false, normal, AiConsultant.signals(emptyList(), declining, "winter")))

        val season = AiConsultant.signals((0 until 8).map { case(it, 1.0, true, "autumn") }, null, "winter")
        assertTrue(season.seasonChanged)
        assertEquals("SEASON_CHANGE", AiConsultant.trigger(familiar, false, false, normal, season))
        assertFalse("too little history to call it a season change", AiConsultant.signals((0 until 3).map { case(it, 1.0, true, "autumn") }, null, "winter").seasonChanged)
    }

    @Test fun newEquipmentComesFirst() {
        assertEquals("NEW_EQUIPMENT", AiConsultant.trigger(familiar, true, true, normal, AiConsultant.Signals(true, true, true, true)))
    }
}
