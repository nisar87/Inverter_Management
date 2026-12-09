package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class HistoricalAutomationReplayTest {
    private val day = LocalDate.of(2026, 11, 15)
    private val first = MeterAccounting.startOf(day) / 60_000
    private fun row(i: Int, solar: Double? = 2500.0, load: Double? = 600.0, discharge: Double? = 0.0) =
        ReplayMinute(first + i, solar, load, 24.0, 0.0, discharge)
    private fun analyze(rows: List<ReplayMinute>) =
        HistoricalAutomationReplay.analyze(rows, day, day, day.plusDays(1), 5000.0, 5000.0, 24.0)!!

    @Test fun legacyEvidenceNeverRequestsRealSwitches() {
        val r = analyze((0 until 120).map { row(it) })
        assertEquals(1440, r.expectedMinutes)
        assertEquals(720, r.expectedChecks)
        assertEquals(120, r.pairedMinutes)
        assertEquals(60, r.observedChecks)
        assertEquals(r.observedChecks, r.evidenceHolds)
        assertEquals(1, r.scenarioOff)
        assertEquals(0, r.scenarioOn)
        assertEquals(10L, r.recentScenarioRequests.first().minute - first)
        assertEquals(Action.REQUEST_OFF, r.recentScenarioRequests.first().action)
    }

    @Test fun sustainedMeasuredDischargeReturnsHypotheticalGrid() {
        val r = analyze((0 until 90).map { i ->
            if (i < 40) row(i) else row(i, 100.0, 900.0, 25.0)
        })
        assertEquals(1, r.scenarioOff)
        assertEquals(1, r.scenarioOn)
        assertTrue(r.recentScenarioRequests.last().minute - first >= 46)
        assertTrue(r.sustainedDeficitChecks > 0)
    }

    @Test fun shortCloudDoesNotTriggerReturn() {
        val r = analyze((0 until 90).map { i ->
            if (i in 40..43) row(i, 200.0, 900.0, 25.0) else row(i)
        })
        assertEquals(1, r.scenarioOff)
        assertEquals(0, r.scenarioOn)
    }

    @Test fun missingInterveningMinuteBreaksContinuityAndDoesNotInventDuration() {
        val r = analyze((0..8).map { row(it) } + (10..18).map { row(it) })
        assertEquals(2, r.scenarioSegments)
        assertEquals(0, r.scenarioOff)
        assertEquals(18, r.pairedMinutes)
        assertEquals(10, r.observedChecks)
    }

    @Test fun duplicatesInvalidAndMissingAreNotZeroOrReused() {
        val r = analyze(listOf(row(0), row(0), row(1, Double.NaN), row(2, 0.0, 0.0),
            row(3, 99999.0), row(4, load = -1.0), row(5, discharge = null)))
        assertEquals(2, r.pairedMinutes)
        assertEquals(1, r.dischargeMinutes)
        assertEquals(1, r.observedChecks)
        assertEquals(1, r.evidenceHolds)
        assertEquals(1434, r.largestMissingRun)
        assertEquals(0, r.scenarioOn + r.scenarioOff)
    }

    @Test fun invalidBatteryChannelsDoNotBecomeMeasuredDischarge() {
        val r = analyze(listOf(row(0).copy(batteryV = 0.0), row(1).copy(chargeA = 5.0, dischargeA = 5.0),
            row(2, discharge = Double.POSITIVE_INFINITY), row(3, discharge = null), row(4)))
        assertEquals(5, r.pairedMinutes)
        assertEquals(1, r.dischargeMinutes)
    }

    @Test fun deterministicOrderAndDateBounds() {
        val rows = (0 until 60).map { row(it) }
        assertEquals(analyze(rows), analyze(rows.reversed() + row(1440)))
        assertNull(HistoricalAutomationReplay.analyze(rows, day, day, day, 5000.0, 5000.0, 24.0))
        assertNull(HistoricalAutomationReplay.analyze(rows, day.minusDays(30), day, day.plusDays(1), 5000.0, 5000.0, 24.0))
        assertNull(HistoricalAutomationReplay.analyze(rows, day, day, day.plusDays(1), Double.NaN, 5000.0, 24.0))
    }

    @Test fun noHistoryHasNoScenarioOrEvidenceClaims() {
        val r = analyze(emptyList())
        assertEquals(0, r.observedChecks)
        assertEquals(0, r.scenarioSegments)
        assertEquals(0, r.scenarioOn + r.scenarioOff)
        assertEquals(1440, r.largestMissingRun)
        assertEquals(0.0, r.coveragePct, 0.0)
    }
}
