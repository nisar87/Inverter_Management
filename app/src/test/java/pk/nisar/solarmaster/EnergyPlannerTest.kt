package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class EnergyPlannerTest {
    // ---- pump evidence ----
    private fun pump(ext: Double? = 20.0, tol: Double? = 50.0, age: Long? = 30, confirmed: Boolean = true, since: Int? = null,
                     training: TrainingState = TrainingState.VALID, pattern: Boolean? = false) =
        PumpProtection.evaluate(ext, tol, age, confirmed, since, training, pattern)

    @Test fun clearOnlyWithEveryPieceOfEvidence() = assertEquals(PumpEvidence.CLEAR, pump())
    @Test fun unconfirmedInstallationIsNeverClear() = assertEquals(PumpEvidence.NOT_CONFIRMED, pump(confirmed = false))
    @Test fun missingReadingOrToleranceIsUnknown() {
        assertEquals(PumpEvidence.UNKNOWN, pump(ext = null)); assertEquals(PumpEvidence.UNKNOWN, pump(tol = null))
        assertEquals(PumpEvidence.UNKNOWN, pump(ext = Double.NaN)); assertEquals(PumpEvidence.UNKNOWN, pump(ext = -5.0))
        assertEquals(PumpEvidence.UNKNOWN, pump(tol = 900.0))                 // an estimate that vague is not evidence
    }
    @Test fun oldEvidenceIsStale() { assertEquals(PumpEvidence.STALE, pump(age = 400)); assertEquals(PumpEvidence.STALE, pump(age = null)); assertEquals(PumpEvidence.STALE, pump(age = -1)) }
    @Test fun aRecentEpisodeOfAnyLengthBlocks() {
        assertEquals(PumpEvidence.PUMP_RECENT, pump(since = 0)); assertEquals(PumpEvidence.PUMP_RECENT, pump(since = 3)); assertEquals(PumpEvidence.CLEAR, pump(since = 30))
    }

    // A running pump of any realistic size is never "clear", with or without learning.
    @Test fun runningPumpsOf700And1100And1400WattsAreNeverClear() {
        for (w in listOf(700.0, 1100.0, 1400.0)) {
            assertEquals("$w W learned", PumpEvidence.PUMP_ACTIVE, pump(ext = w, pattern = true))
            assertEquals("$w W untrained", PumpEvidence.PUMP_ACTIVE, pump(ext = w, training = TrainingState.MISSING, pattern = null))
            assertEquals("$w W expired", PumpEvidence.PUMP_ACTIVE, pump(ext = w, training = TrainingState.EXPIRED, pattern = true))
        }
    }
    @Test fun aSmallLoadWithoutLearningIsNotClear() {
        assertEquals(PumpEvidence.TRAINING_MISSING, pump(ext = 10.0, training = TrainingState.MISSING, pattern = null))
        assertEquals(PumpEvidence.TRAINING_MISSING, pump(ext = 10.0, training = TrainingState.MISSING, pattern = false))
    }
    @Test fun expiredLearningIsNotClear() = assertEquals(PumpEvidence.TRAINING_EXPIRED, pump(training = TrainingState.EXPIRED))
    @Test fun aReadingBetweenTheLearnedLevelsIsAmbiguous() = assertEquals(PumpEvidence.AMBIGUOUS, pump(pattern = null))
    @Test fun conflictingMeasurementsInhibit() {
        assertEquals(PumpEvidence.CONFLICT, pump(ext = 10.0, pattern = true))      // "pump running" with no load at all
        assertEquals(PumpEvidence.CONFLICT, pump(ext = 900.0, pattern = false))    // "pump off" with a large load
    }
    @Test fun aNewlyStartedPumpIsCaughtByItsEpisodeBeforeTheLevelRises() {
        assertEquals(PumpEvidence.PUMP_RECENT, pump(ext = 40.0, since = 0))
    }
    @Test fun trainingExpiresAfterNinetyDays() {
        val day = 86_400_000L; val now = 200 * day
        assertEquals(TrainingState.VALID, PumpProtection.trainingState(true, now - 10 * day, now))
        assertEquals(TrainingState.EXPIRED, PumpProtection.trainingState(true, now - 91 * day, now))
        assertEquals(TrainingState.MISSING, PumpProtection.trainingState(false, now - day, now))
        assertEquals(TrainingState.MISSING, PumpProtection.trainingState(true, null, now))
        assertEquals(TrainingState.EXPIRED, PumpProtection.trainingState(true, now + day, now))   // a future time is not evidence
    }

    // ---- shortfall classification ----
    private fun cls(solar: Double?, load: Double?, dis: Double?, peak: Double? = null, min: Int = 10) = ShortfallClassifier.classify(solar, load, dis, peak, min)
    @Test fun passingCloud() = assertEquals(Shortfall.PASSING_CLOUD, cls(500.0, 1200.0, 600.0, peak = 2500.0, min = 2))
    @Test fun sustainedLowSolarIsInsufficientSolar() = assertEquals(Shortfall.INSUFFICIENT_SOLAR, cls(300.0, 1200.0, 800.0, peak = 2500.0, min = 20))
    @Test fun healthySolarThatCannotCarryTheHouseIsExcessiveLoad() = assertEquals(Shortfall.EXCESSIVE_LOAD, cls(1800.0, 3200.0, 1300.0, peak = 2000.0, min = 12))
    @Test fun lowSolarWithLoadCoveredAndNoDrainIsCurtailed() = assertEquals(Shortfall.CURTAILED, cls(300.0, 320.0, 0.0, peak = 2500.0))
    @Test fun noDrainAndNormalSolarIsNone() = assertEquals(Shortfall.NONE, cls(1500.0, 900.0, 0.0, peak = 1600.0))
    @Test fun missingInputsAreUnknown() { assertEquals(Shortfall.UNKNOWN, cls(null, 500.0, 0.0)); assertEquals(Shortfall.UNKNOWN, cls(300.0, null, 0.0)); assertEquals(Shortfall.UNKNOWN, cls(300.0, 900.0, null)) }
    @Test fun unmeasuredDischargeWithSolarAheadOfLoadIsNone() = assertEquals(Shortfall.NONE, cls(1500.0, 900.0, null))

    // ---- dynamic reserve ----
    private fun req(base: Double = 45.0, toSunset: Int? = 120, toSunrise: Int? = 800, night: Double? = 500.0, bank: Double = 5520.0,
                    tomorrow: Double? = 12.0, typical: Double? = 14.0, lowV: Int = 0) =
        DynamicReserve.required(base, toSunset, toSunrise, night, bank, tomorrow, typical, lowV)

    @Test fun afternoonRequirementCoversTheNight() {
        val r = req()                           // 500 W for 13.3 h on a 5.52 kWh bank = 120 %: capped
        assertEquals(DynamicReserve.MAX_PCT, r.pct, 0.001); assertTrue("NIGHT_DEMAND" in r.reasons)
        val small = req(night = 150.0, toSunrise = 600)   // 150 W x 10 h = 1.5 kWh = 27 % + floor 30 = 57
        assertEquals(57.2, small.pct, 0.5)
    }
    @Test fun middayDoesNotDemandTheNightYet() = assertEquals(45.0, req(toSunset = 600).pct, 0.001)
    @Test fun neverBelowTheOwnersLevel() = assertEquals(45.0, req(toSunset = 600, night = 0.0).pct, 0.001)
    @Test fun unknownInputsAddMargin() {
        assertEquals(55.0, req(night = null).pct, 0.001); assertEquals(55.0, req(toSunset = null).pct, 0.001)
        assertTrue("INPUTS_UNKNOWN" in req(night = null).reasons)
        assertEquals(55.0, req(bank = 0.0, toSunset = 600).pct, 0.001)
    }
    @Test fun weakForecastAndStressedBatteryRaiseIt() {
        assertEquals(53.0, req(toSunset = 600, tomorrow = 4.0).pct, 0.001)
        assertEquals(50.0, req(toSunset = 600, lowV = 12).pct, 0.001)
        assertEquals(58.0, req(toSunset = 600, tomorrow = 4.0, lowV = 12).pct, 0.001)
    }
    @Test fun missingForecastIsNamedButAddsNoGuess() { val r = req(toSunset = 100, night = 100.0, toSunrise = 300, tomorrow = null); assertTrue("FORECAST_UNKNOWN" in r.reasons) }
    @Test fun highBaseIsKept() = assertEquals(92.0, req(base = 92.0, toSunset = 600).pct, 0.001)
}
