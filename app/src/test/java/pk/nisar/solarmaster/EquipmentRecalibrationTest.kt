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

    @Test fun theShareIsValidatedOnlyByEnoughConservativeNightsAndRevertsOnContradiction() {
        val spec = old.copy(capacityAh = 300.0)
        assertEquals(0.8 to "PROVISIONAL", EquipmentRecalibration.usableFraction(JSONObject(), spec, 9, 0, false))
        assertEquals(0.9 to "VALIDATED", EquipmentRecalibration.usableFraction(JSONObject(), spec, 10, 0, false))
        assertEquals(0.8 to "PROVISIONAL", EquipmentRecalibration.usableFraction(JSONObject(), spec, 12, 1, false))
        assertEquals("unverified specification never validates", 0.8 to "PROVISIONAL", EquipmentRecalibration.usableFraction(JSONObject(), spec.copy(ownerVerified = false), 30, 0, false))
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
}
