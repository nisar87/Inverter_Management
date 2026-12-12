package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.PvStringEstimate

class PvStringEstimateTest {
    @Test fun tenPanelsInOneStringCanPassTheLimitOnAColdMorning() {
        // Typical 525 W panel figures (about 49.5 V Voc, -0.27 %/°C): near 495 V at 25 °C, over 500 V at 0 °C.
        val warm = PvStringEstimate.vocAt(10, 49.5, -0.27, 25.0)!!
        val cold = PvStringEstimate.vocAt(10, 49.5, -0.27, 0.0)!!
        assertEquals(495.0, warm, 0.01)
        assertTrue(cold > 500.0)
        assertEquals(PvStringEstimate.Level.OVER, PvStringEstimate.level(cold, 500.0))
        assertEquals(PvStringEstimate.Level.CLOSE, PvStringEstimate.level(warm, 500.0))
    }
    @Test fun missingOrOddInputsGiveNoEstimateNotAGuess() {
        assertNull(PvStringEstimate.vocAt(0, 49.5, -0.27, 0.0))
        assertNull(PvStringEstimate.vocAt(10, 0.0, -0.27, 0.0))
        assertNull(PvStringEstimate.vocAt(10, 49.5, 0.3, 0.0))
        assertEquals(PvStringEstimate.Level.UNKNOWN, PvStringEstimate.level(null, 500.0))
    }
}
