package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.core.MeterMath

class MeterMathTest {
    @Test fun budgetSpreadsRemainingUnits() {
        assertEquals(5.0, MeterMath.dailyBudget(150.0, 100.0, 10), 0.001)
        assertEquals(0.0, MeterMath.dailyBudget(150.0, 160.0, 10), 0.001)
        assertEquals(0.0, MeterMath.dailyBudget(150.0, 100.0, 0), 0.001)
    }

    @Test fun pumpCalibrationMovesTowardRealReading() {
        assertEquals(48.0, MeterMath.calibratedPump(18.0, 100.0, 110.0, 10), 0.001)
        assertEquals(60.0, MeterMath.calibratedPump(18.0, 0.0, 500.0, 10), 0.001)
        assertEquals(0.0, MeterMath.calibratedPump(18.0, 500.0, 0.0, 10), 0.001)
    }

    @Test fun totalWarningNeedsMoreThanTwiceLimit() {
        assertTrue(MeterMath.totalOnCourse(160.0, 150.0, 150.0))
        assertFalse(MeterMath.totalOnCourse(140.0, 150.0, 150.0))
        assertTrue(MeterMath.willPass(150.0, 150.0))
    }
}
