package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.core.AutoAction
import pk.nisar.solarmaster.core.AutoLogic
import pk.nisar.solarmaster.core.AutoState

class AutoLogicTest {
    private val t = AutoLogic.templates.first { it.id == "batt_grid" }
    private val opts = listOf("Utility first", "Solar first", "SBU")

    @Test fun lowBatteryWithGridSwitchesToUtilityAndRemembersPrevious() {
        val a = AutoLogic.decide(t, AutoState(20.0, true, 12), opts, "SBU", null)
        assertEquals(AutoAction.Apply("Utility first", "SBU"), a)
    }

    @Test fun doesNothingWithoutGridOrWhenAlreadySet() {
        assertNull(AutoLogic.decide(t, AutoState(20.0, false, 12), opts, "SBU", null))
        assertNull(AutoLogic.decide(t, AutoState(20.0, true, 12), opts, "Utility first", null))
        assertNull(AutoLogic.decide(t, AutoState(0.0, true, 12), opts, "SBU", null))
    }

    @Test fun restoresOnlyAfterBatteryRecovers() {
        assertNull(AutoLogic.decide(t, AutoState(40.0, true, 12), opts, "Utility first", "SBU"))
        assertEquals(AutoAction.Restore("SBU"), AutoLogic.decide(t, AutoState(65.0, true, 12), opts, "Utility first", "SBU"))
    }

    @Test fun neverRestoresToAValueTheInverterDoesNotOffer() {
        assertNull(AutoLogic.decide(t, AutoState(65.0, true, 12), opts, "Utility first", "Gone"))
    }

    @Test fun nightBuzzerWindow() {
        val b = AutoLogic.templates.first { it.id == "night_buzzer" }
        val o = listOf("Enable", "Disable")
        assertEquals(AutoAction.Apply("Disable", "Enable"), AutoLogic.decide(b, AutoState(50.0, true, 23), o, "Enable", null))
        assertEquals(AutoAction.Apply("Disable", "Enable"), AutoLogic.decide(b, AutoState(50.0, true, 3), o, "Enable", null))
        assertNull(AutoLogic.decide(b, AutoState(50.0, true, 12), o, "Enable", null))
        assertEquals(AutoAction.Restore("Enable"), AutoLogic.decide(b, AutoState(50.0, true, 7), o, "Disable", "Enable"))
    }

    @Test fun limitsStopTooManyOrTooFastChanges() {
        val min = 60_000L
        assertTrue(AutoLogic.allowed(100 * min, 0, 0, 4, 30))
        assertFalse(AutoLogic.allowed(100 * min, 4, 0, 4, 30))
        assertFalse(AutoLogic.allowed(100 * min, 1, 90 * min, 4, 30))
        assertTrue(AutoLogic.allowed(100 * min, 1, 60 * min, 4, 30))
    }

    @Test fun chargeVoltagesAreNeverAllowed() {
        for (k in listOf("bulk_charging_volt", "float_charging_volt", "battery_cut-off_volt", "back_to_grid_volt"))
            assertFalse(k in AutoLogic.allowedKeys)
        assertTrue(AutoLogic.templates.all { it.key in AutoLogic.allowedKeys })
    }
}
