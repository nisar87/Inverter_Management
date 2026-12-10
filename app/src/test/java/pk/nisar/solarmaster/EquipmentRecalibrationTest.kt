package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** LAI-05 acceptance at the policy level: capacity and chemistry changes, no scaled currents, progressive validation, household continuity. */
class EquipmentRecalibrationTest {
    private val old = BatterySpec("Tubular flooded", 24.0, 230.0, 23.0, true)

    @Test fun aLargerBankChangesThePlanImmediatelyButOnlyAtAProvisionalShare() {
        val bigger = BatterySpec("Tubular flooded", 48.0, 210.0, null, false)   // about 10 kWh nominal instead of 5.52
        val r = EquipmentRecalibration.assess(old, bigger)
        assertTrue(r.capacityChanged); assertFalse(r.chemistryChanged); assertEquals(0.8, r.provisionalUsableFraction, 0.0)
        fun ctx(bank: Double) = PlanningContext(1L, 1.8, 2.4, 3.0, 11.0, 8.0, 10.0, 0.0, 70.0, 8.0, bank, listOf(9_000L, 5_000L), 0, null, PumpEvidence.CLEAR, 600.0, Intent.AUTO, null)
        val before = IntelligenceEngine.requiredReserve(ctx(old.nominalWh)).first
        val after = IntelligenceEngine.requiredReserve(ctx(bigger.nominalWh * r.provisionalUsableFraction)).first
        assertTrue("a bigger bank needs a smaller share for the same night ($before -> $after)", after < before)
    }

    @Test fun aNewChemistryKeepsHouseholdKnowledgeButNeedsNewSafetyValidation() {
        val lfp = BatterySpec("LiFePO4", 51.2, 100.0, 50.0, true)
        val r = EquipmentRecalibration.assess(old, lfp)
        assertTrue(r.chemistryChanged); assertTrue(r.safetyValidationRequired); assertEquals(0.7, r.provisionalUsableFraction, 0.0)
        assertTrue("household" in r.transferable && "general" in r.transferable); assertFalse("battery" in r.transferable)
        assertNull("no charging advice from a new chemistry until validated", r.chargingLimitA(lfp))
    }

    @Test fun chargingCurrentsAreNeverScaledFromTheOldBank() {
        val unverified = BatterySpec("Tubular flooded", 24.0, 460.0, null, false)
        assertNull(EquipmentRecalibration.assess(old, unverified).chargingLimitA(unverified))
        val verified = unverified.copy(makerMaxChargeA = 46.0, ownerVerified = true)
        assertEquals("only the new bank's own verified limit", 46.0, EquipmentRecalibration.assess(old, verified).chargingLimitA(verified)!!, 0.0)
    }

    /** LAI-FINAL-03: conservative predictions never raise the usable share; only physical measurement moves it. */
    @Test fun theShareMovesOnlyWithPhysicalMeasurementNeverWithSuccessfulPredictions() {
        val spec = old.copy(capacityAh = 300.0)
        assertEquals("no measurement: provisional, however many careful predictions there were", 0.8 to "PROVISIONAL",
            EquipmentRecalibration.usableFraction(JSONObject(), spec, emptyList(), 0, false))
        assertEquals("too few measurements", 0.8 to "PROVISIONAL", EquipmentRecalibration.usableFraction(JSONObject(), spec, List(9) { 0.95 }, 0, false))
        val ten = listOf(0.86, 0.88, 0.9, 0.91, 0.92, 0.93, 0.95, 0.96, 0.97, 0.99)
        val (v, st) = EquipmentRecalibration.usableFraction(JSONObject(), spec, ten, 0, false)
        assertEquals("MEASURED", st); assertEquals("the lower fifth, uncertainty kept", 0.88, v, 1e-9)
        assertEquals("never above the validated ceiling", 0.9, EquipmentRecalibration.usableFraction(JSONObject(), spec, List(12) { 0.99 }, 0, false).first, 1e-9)
        assertEquals("unverified specification never validates", 0.8 to "PROVISIONAL", EquipmentRecalibration.usableFraction(JSONObject(), spec.copy(ownerVerified = false), ten, 0, false))
        assertEquals("a contradicting night reverts", 0.8 to "PROVISIONAL", EquipmentRecalibration.usableFraction(JSONObject(), spec, ten, 1, false))
        val low = EquipmentRecalibration.usableFraction(JSONObject(), spec, listOf(0.6, 0.62, 0.65), 0, false)
        assertEquals("a lower measurement lowers it at once", "MEASURED_LOWER", low.second); assertEquals(0.6, low.first, 1e-9)
    }

    @Test fun householdEvidenceSurvivesAnInverterReplacementWhileEquipmentLearningDoesNot() {
        val oldSrc = HistorySource("live-old", "inverter", SourceOrigin.LIVE, 1, Continuity.VERIFIED, null)
        val newSrc = HistorySource("live-new", "inverter", SourceOrigin.LIVE, 2, Continuity.VERIFIED, null)
        val all = listOf(oldSrc, newSrc)
        assertEquals(listOf("live-new"), HistoryIdentity.trusted(all, "inverter", "live-new", 2))
        assertEquals(setOf("live-old", "live-new"), HistoryIdentity.household(all, "inverter", "live-new", 2).toSet())
        val unverifiedOld = oldSrc.copy(continuity = Continuity.UNVERIFIED)
        assertEquals("unverified readings never count", listOf("live-new"), HistoryIdentity.household(listOf(unverifiedOld, newSrc), "inverter", "live-new", 2))
    }

    /** Final acceptance item 4: maker-confirmed voltages make battery analysis verified; without them it is provisional and never raises the share. */
    @Test fun withoutTheMakersConfirmedVoltagesTheAnalysisIsProvisionalAndNeverRaisesCapacity() {
        val provisional = BatteryThresholds.of("Tubular flooded", 24.0, 0.0, 0.0, 0.0, 0.0, true)
        assertFalse(provisional.verified); assertEquals("PROVISIONAL", provisional.label)
        assertEquals(23.6, provisional.knee, 1e-9); assertTrue("end-of-discharge" in provisional.missing)
        val maker = BatteryThresholds.of("Tubular flooded", 24.0, 28.8, 27.0, 31.0, 21.6, true)
        assertTrue(maker.verified); assertEquals(21.6, maker.knee, 1e-9); assertEquals(27.0 * 0.97, maker.fullReference, 1e-9)
        assertEquals(28.8 * 0.99, maker.absorption, 1e-9); assertEquals(31.0 * 1.01, maker.exposure, 1e-9)
        assertFalse("entered but not confirmed by the owner", BatteryThresholds.of("Tubular flooded", 24.0, 28.8, 27.0, 31.0, 21.6, false).verified)
        val spec = old.copy(capacityAh = 300.0)
        val ten = List(10) { 0.95 }
        assertEquals("measured against defaults: never raised", 0.8 to "PROVISIONAL_THRESHOLDS",
            EquipmentRecalibration.usableFraction(JSONObject(), spec, ten, 0, false, thresholdsVerified = false))
        assertEquals("but a lower measurement still lowers it (the cautious direction)", "MEASURED_LOWER",
            EquipmentRecalibration.usableFraction(JSONObject(), spec, List(5) { 0.6 }, 0, false, thresholdsVerified = false).second)
        assertEquals("MEASURED", EquipmentRecalibration.usableFraction(JSONObject(), spec, ten, 0, false, thresholdsVerified = true).second)
    }
}
