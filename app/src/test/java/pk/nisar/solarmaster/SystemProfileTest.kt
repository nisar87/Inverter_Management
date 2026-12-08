package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.core.GridDetector
import pk.nisar.solarmaster.core.GridLimits
import pk.nisar.solarmaster.core.SystemProfile

class SystemProfileTest {
    @Test fun ownersBankToday() {
        val p = SystemProfile()
        assertEquals(24.0, p.bankV, 0.001)
        assertEquals(5520.0, p.bankWh, 0.001)
        assertTrue(p.isFlooded)
        assertEquals(46.0, p.chargeCeilingA, 0.001)   // 20% of 230 Ah until the maker's value is entered
        assertEquals(23.0, p.chargeTargetA, 0.001)    // 10%
        assertEquals(485.0, p.pvAlertV, 0.001)
        assertEquals(495.0, p.pvCriticalV, 0.001)
    }

    @Test fun makersChargingCurrentLimitsTheTarget() {
        val p = SystemProfile(makerMaxChgA = 15.0)
        assertEquals(15.0, p.chargeCeilingA, 0.001)
        assertEquals(15.0, p.chargeTargetA, 0.001)
    }

    @Test fun newBatteryNeedsNewValuesNotNewCode() {
        val p = SystemProfile(battType = "Lithium", capAh = 100.0, battV = 24.0, series = 1)
        assertEquals(24.0, p.bankV, 0.001)
        assertEquals(2400.0, p.bankWh, 0.001)
        assertFalse(p.isFlooded)
        assertTrue(p.signature() != SystemProfile().signature())
    }

    @Test fun loadsEditedValuesAndDefaults() {
        val edited = mapOf("sp_cap_ah" to 200f, "sp_series" to 4f, "capacity_w" to 5000f, "sp_g_ups_low" to 160f)
        val p = SystemProfile.load({ k, d -> edited[k] ?: d }, { k, d -> if (k == "sp_batt_type") "AGM" else d })
        assertEquals(200.0, p.capAh, 0.001); assertEquals(4, p.series); assertEquals(5000.0, p.ratedW, 0.001)
        assertEquals("AGM", p.battType); assertEquals(160.0, p.grid.upsLow, 0.001); assertEquals(180.0, p.grid.upsBack, 0.001)
        assertEquals(0.0, p.makerBulk, 0.001)
    }

    @Test fun gridDetectorFollowsTheProfileLimits() {
        val g = GridLimits(upsLow = 150.0, upsBack = 160.0)
        assertTrue(GridDetector.isOn(155.0, wasOn = true, appliance = false, g = g))
        assertFalse(GridDetector.isOn(155.0, wasOn = false, appliance = false, g = g))
        assertFalse(GridDetector.isOn(149.0, wasOn = true, appliance = false, g = g))
        // default limits unchanged
        assertFalse(GridDetector.isOn(165.0, wasOn = true, appliance = false))
    }
}
