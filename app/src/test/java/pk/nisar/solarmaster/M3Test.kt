package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.core.Advisor
import pk.nisar.solarmaster.core.AdviceInput
import pk.nisar.solarmaster.core.SystemProfile
import pk.nisar.solarmaster.core.Change
import pk.nisar.solarmaster.core.ChangeLog
import pk.nisar.solarmaster.core.PinGuard
import pk.nisar.solarmaster.core.Profile
import pk.nisar.solarmaster.core.Profiles
import pk.nisar.solarmaster.data.Setting

class M3Test {
    @Test fun changeLogRoundTrip() {
        val l = listOf(Change(5L, "buzzer", "Buzzer", "Enable", "Disable", true), Change(4L, "k", "Label with space", "a", "b", false))
        assertEquals(l, ChangeLog.decode(ChangeLog.encode(l)))
        assertEquals(emptyList<Change>(), ChangeLog.decode(""))
    }

    @Test fun undoOnlyWhenVerifiedAndStillCurrent() {
        val c = Change(1, "k", "K", "A", "B", true)
        assertTrue(ChangeLog.canUndo(c, "B"))
        assertFalse(ChangeLog.canUndo(c, "C"))
        assertFalse(ChangeLog.canUndo(c.copy(verified = false), "B"))
    }

    @Test fun profileRoundTripAndDiff() {
        val p = Profile("Summer", mapOf("output_source_priority" to "Solar", "buzzer" to "Disable"))
        assertEquals(listOf(p), Profiles.decode(Profiles.encode(listOf(p))))
        val cur = listOf(
            Setting("output_source_priority", "Output priority", "Utility", listOf("Utility", "Solar", "SBU")),
            Setting("buzzer", "Buzzer", "Disable", listOf("Enable", "Disable")))
        val d = Profiles.diff(cur, p)
        assertEquals(1, d.size)
        assertEquals("Solar", d[0].second)
    }

    @Test fun profileIgnoresValuesNotInOptions() {
        val p = Profile("X", mapOf("buzzer" to "Maybe"))
        val cur = listOf(Setting("buzzer", "Buzzer", "Enable", listOf("Enable", "Disable")))
        assertTrue(Profiles.diff(cur, p).isEmpty())
    }

    @Test fun pinLockoutGrows() {
        assertEquals(0L, PinGuard.lockMillis(4))
        assertEquals(60_000L, PinGuard.lockMillis(5))
        assertEquals(300_000L, PinGuard.lockMillis(6))
        assertEquals(900_000L, PinGuard.lockMillis(9))
        assertEquals(30_000L, PinGuard.waitLeft(5, 1000L, 31_000L))
        assertEquals(0L, PinGuard.waitLeft(5, 1000L, 100_000L))
        assertEquals(0L, PinGuard.waitLeft(2, 1000L, 1001L))
    }

    @Test fun advisorSuggestsOverloadBypassWithoutHighPeak() {
        val s = listOf(Setting("overload_bypass", "Overload bypass", "Disable", listOf("Enable", "Disable")))
        val a = Advisor.advise(AdviceInput(s, SystemProfile(), emptyList(), emptyList(), "2026-12-08"))
        assertTrue(a.any { it.key == "overload_bypass" && it.advised == "Enable" })
    }

    @Test fun profilesLeaveChargingVoltagesOutUnlessAsked() {
        val cur = listOf(
            Setting("bulk_charging_volt", "Bulk", "28.2", listOf("28.2")),
            Setting("float_charging_volt", "Float", "27.0", listOf("27.0")),
            Setting("buzzer", "Buzzer", "Enable", listOf("Enable", "Disable")))
        assertEquals(setOf("buzzer"), Profiles.fromSettings("A", cur).values.keys)
        assertEquals(3, Profiles.fromSettings("A", cur, true).values.size)
        assertTrue(Profiles.isChargingVoltage("bulk_charging_volt"))
        assertFalse(Profiles.isChargingVoltage("back_to_grid_volt"))
    }
}
