package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.LedgerEvent
import pk.nisar.solarmaster.core.MeterLedger
import java.time.LocalDate

class MeterLedgerTest {
    private val d = LocalDate.of(2026, 12, 1)
    private fun e(c: Long, m: Int, day: Int = 1) = LedgerEvent(c, m, d.plusDays(day - 1L))

    @Test fun stepsGoToTheMeterInUse() {
        val u = MeterLedger.usage(listOf(e(1000, 0), e(1250, 0), e(1300, 0, 2), e(1500, 1, 3), e(1700, 1, 4)), d, d.plusDays(30))
        assertEquals(300L, u.getValue(0).usedHundredths)      // 250 + 50
        assertEquals(200L, u.getValue(1).usedHundredths)      // 1500 -> 1700 on meter B
        assertEquals(200L, u.getValue(0).unassignedHundredths) // 1300 -> 1500 spans the change: not guessed
    }

    @Test fun counterResetIsNotNegativeUsage() {
        val u = MeterLedger.usage(listOf(e(5000, 0), e(100, 0), e(150, 0)), d, d.plusDays(30))
        assertEquals(50L, u.getValue(0).usedHundredths)
    }

    @Test fun secondMeterAlreadyUsedStartsWithLessThan170() {
        // B had 40 kWh before tracking began: it has 130 left, not a fresh 170.
        assertEquals(13_000L, MeterLedger.remaining(0, 0, 4_000, 0))
    }

    @Test fun planningAndPhysicalWindowsBothApply() {
        assertEquals(1_000L, MeterLedger.remaining(planningUsed = 16_000, physicalUsed = 0, physicalStartUsed = 0, unassignedOnThis = 0))
        assertEquals(1_500L, MeterLedger.remaining(planningUsed = 5_000, physicalUsed = 8_500, physicalStartUsed = 7_000, unassignedOnThis = 0))
    }

    @Test fun neverNegativeAndUnassignedIsCharged() {
        assertEquals(0L, MeterLedger.remaining(20_000, 0, 0, 0))
        assertEquals(16_000L, MeterLedger.remaining(0, 0, 0, 1_000))
    }

    @Test fun repeatedSwitchingCreatesNoAllowance() {
        val ev = listOf(e(0, 0), e(1000, 0), e(1000, 1), e(1000, 0), e(2000, 0, 2))
        val u = MeterLedger.usage(ev, d, d.plusDays(30))
        assertEquals(2_000L, u.getValue(0).usedHundredths + u.getValue(0).unassignedHundredths + u.getValue(1).usedHundredths)
    }

    @Test fun unknownBaselineBlocksReconnect() {
        assertFalse(MeterLedger.reconnectAllowed(15_000, false))
        assertFalse(MeterLedger.reconnectAllowed(0, true))
        assertTrue(MeterLedger.reconnectAllowed(1, true))
    }
}
