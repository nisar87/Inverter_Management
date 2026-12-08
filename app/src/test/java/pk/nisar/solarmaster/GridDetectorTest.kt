package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Test
import pk.nisar.solarmaster.core.GridDetector

class GridDetectorTest {
    @Test fun upsDropsBelow170AndReturnsAt180() {
        assertEquals(true, GridDetector.isOn(230.0, wasOn = false, appliance = false))
        assertEquals(false, GridDetector.isOn(169.0, wasOn = true, appliance = false))
        // between 170 and 180 the previous state is kept
        assertEquals(true, GridDetector.isOn(175.0, wasOn = true, appliance = false))
        assertEquals(false, GridDetector.isOn(175.0, wasOn = false, appliance = false))
        assertEquals(true, GridDetector.isOn(180.0, wasOn = false, appliance = false))
    }

    @Test fun applianceUsesLowerLimits() {
        assertEquals(false, GridDetector.isOn(89.0, wasOn = true, appliance = true))
        assertEquals(true, GridDetector.isOn(150.0, wasOn = false, appliance = true))
        assertEquals(true, GridDetector.isOn(95.0, wasOn = true, appliance = true))
        assertEquals(false, GridDetector.isOn(95.0, wasOn = false, appliance = true))
    }

    @Test fun highVoltageDropsAbove280AndReturnsAt270() {
        assertEquals(false, GridDetector.isOn(281.0, wasOn = true, appliance = false))
        assertEquals(false, GridDetector.isOn(275.0, wasOn = false, appliance = false))
        assertEquals(true, GridDetector.isOn(275.0, wasOn = true, appliance = false))
        assertEquals(true, GridDetector.isOn(270.0, wasOn = false, appliance = false))
    }

    @Test fun noGridShowsAsOff() {
        assertEquals(false, GridDetector.isOn(0.0, wasOn = true, appliance = false))
        assertEquals(false, GridDetector.isOn(0.0, wasOn = true, appliance = true))
    }
}
