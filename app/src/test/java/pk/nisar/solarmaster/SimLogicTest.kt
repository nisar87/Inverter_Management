package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class SimLogicTest {
    @Test fun everyEngineReasonHasPlainText() {
        // Every reason the engine can return, found by running it over many inputs.
        val seen = mutableSetOf<String>()
        val modes = listOf(true, false, null)
        for (closed in modes) for (inv in listOf(30L, 900L, null)) for (solar in listOf(0.0, 450.0, 900.0, null)) for (res in listOf(10.0, 90.0, null))
            for (ext in listOf(0.0, 2700.0, null)) for (rem in listOf(0L, 9000L, null)) for (fault in listOf(true, false)) for (sust in listOf(2, 20))
                for (since in listOf(1, 60)) for (hr in listOf(0, 3)) for (intent in Intent.values()) for (pre in listOf(true, false))
                for (cause in OpenCause.values()) {
                    val s = Snapshot(inv, 30, closed, solar, 650.0, res, ext, rem, rem != null, fault, pre, sust, since, hr, Commissioning.SIMULATION,
                        openCause = cause)
                    seen.addAll(EnergyDecisionEngine.evaluate(s, intent).reasons)
                }
        val missing = seen.filter { it !in Reasons.text }
        assertTrue("No text for $missing", missing.isEmpty())
        assertTrue(seen.size >= 15)
    }

    @Test fun solarBandCountsMinutesAndResets() {
        val b = SolarBand(500.0)
        assertEquals(0, b.update(0, 600.0)); assertEquals(2, b.update(2 * 60_000L, 700.0))
        assertEquals(0, b.update(3 * 60_000L, 300.0)); assertEquals(0, b.update(4 * 60_000L, null))
        assertEquals(0, b.update(5 * 60_000L, 600.0)); assertEquals(2, b.update(7 * 60_000L, 600.0))
        assertEquals(0, b.update(20 * 60_000L, 600.0)); assertEquals(0, b.update(21 * 60_000L, Double.NaN))
    }

    @Test fun ledgerLogSkipsUnchangedAndSurvivesStorage() {
        val d = LocalDate.of(2026, 12, 8)
        var t = LedgerLog.append("", LedgerEvent(100, 0, d), 1000, 0)
        t = LedgerLog.append(t, LedgerEvent(100, 0, d), 2000, 1000)               // same counter within the hour: skipped
        assertEquals(1, LedgerLog.parse(t).size)
        t = LedgerLog.append(t, LedgerEvent(105, 0, d), 3000, 2000)
        t = LedgerLog.append(t, LedgerEvent(105, 0, d), 3_700_000, 3000)          // an hour later: kept
        assertEquals(3, LedgerLog.parse(t).size)
        assertNull(LedgerLog.decode("junk"))
    }

    @Test fun unknownBaselineGivesNoAllowance() {
        val v = LedgerView.meter(0, emptyList(), null, null, LocalDate.of(2026, 12, 8))
        assertFalse(v.baselineKnown); assertNull(v.remainingHundredths)
    }

    @Test fun enteredStartingReadingAndTrackedUsageCombine() {
        val day = LocalDate.of(2026, 12, 8)
        val ev = listOf(LedgerEvent(1000, 1, day), LedgerEvent(1500, 1, day))      // 5.00 kWh on meter B since tracking began
        val v = LedgerView.meter(1, ev, 4_000L, day, day)                          // B had 40 kWh used when tracking started
        assertTrue(v.baselineKnown)
        assertEquals(4_500L, v.usedHundredths)
        assertEquals(17_000L - 4_000L - 500L, v.remainingHundredths)
    }

    @Test fun conditionBandCountsMinutesAndRestartsOnGapsAndUnknowns() {
        val b = ConditionBand()
        assertEquals(0, b.update(0, true))
        assertEquals(1, b.update(60_000, true))
        assertEquals(2, b.update(120_000, true))
        assertEquals(0, b.update(180_000, null))          // an unknown reading restarts the count
        assertEquals(0, b.update(240_000, true))
        assertEquals(2, b.update(360_000, true))
        assertEquals(0, b.update(360_000 + 200_000, true)) // a long gap is not "sustained"
        assertEquals(0, b.update(100_000, true))          // the clock moved backwards
        assertEquals(0, b.update(160_000, false))
    }
}
