package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.core.MeterMath

class MeterMathTest {
    @Test fun budgetSpreadsRemainingUnits() {
        assertEquals(5.0, MeterMath.dailyBudget(150.0, 100.0, 10.0), 0.001)
        assertEquals(0.0, MeterMath.dailyBudget(150.0, 160.0, 10.0), 0.001)
        assertEquals(0.0, MeterMath.dailyBudget(150.0, 100.0, 0.0), 0.001)
    }

    @Test fun pumpCalibrationMovesTowardRealReading() {
        assertEquals(48.0, MeterMath.calibratedPump(18.0, 100.0, 110.0, 10.0), 0.001)
        assertEquals(60.0, MeterMath.calibratedPump(18.0, 0.0, 500.0, 10.0), 0.001)
        assertEquals(0.0, MeterMath.calibratedPump(18.0, 500.0, 0.0, 10.0), 0.001)
    }

    @Test fun totalWarningNeedsMoreThanTwiceLimit() {
        assertTrue(MeterMath.totalOnCourse(160.0, 150.0, 150.0))
        assertFalse(MeterMath.totalOnCourse(140.0, 150.0, 150.0))
        assertTrue(MeterMath.willPass(150.0, 150.0))
    }

    @Test fun budgetUsesOnlyDaysThisMeterIsInUse() {
        // meter 0 is assigned today (60% left) and 2 more days, meter 1 the other 3 days
        val sched = listOf(0, 0, 0, 1, 1, 1)
        assertEquals(2.6, MeterMath.assignedDays(sched, 0, 0.6), 0.001)
        assertEquals(3.0, MeterMath.assignedDays(sched, 1, 0.6), 0.001)
        assertEquals(0.0, MeterMath.assignedDays(listOf(1, 1), 0, 0.5), 0.001)
        // 40 units left over 2.6 days is much more than over all 6 days
        assertTrue(MeterMath.dailyBudget(150.0, 110.0, 2.6) > MeterMath.dailyBudget(150.0, 110.0, 6.0))
    }

    @Test fun pumpCalibrationDividesByDaysInUse() {
        // 10 extra units over 5 days in use = 2 a day = 60 a month more
        assertEquals(60.0, MeterMath.calibratedPump(18.0, 100.0, 110.0, 5.0), 0.001)
    }
}
