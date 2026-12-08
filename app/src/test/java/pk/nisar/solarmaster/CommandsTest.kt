package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Status

class CommandsTest {
    private fun status(stale: Boolean, fetched: Long): Status = Status(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
        0.0, 0.0, 0.0, 0.0, "", "", "", "", if (stale) 30 else 1, fetched)

    @Test fun automaticWritesNeedFreshData() {
        val now = 1_000_000_000L
        assertNotNull(Commands.gate(Source.AUTOMATION, null, now))
        assertNotNull(Commands.gate(Source.TUNER, status(true, now), now))
        assertNotNull(Commands.gate(Source.AUTOMATION, status(false, now - 11 * 60_000L), now))
        assertNotNull(Commands.gate(Source.AUTOMATION, status(false, now - 60_000L), now))
    }

    @Test fun allManualWritesNeedKnownFreshData() {
        assertNotNull(Commands.gate(Source.MANUAL, null, 1L, "output_source_priority", "SBU First"))
        assertNotNull(Commands.gate(Source.MANUAL, null, 1L, "battery_cut-off_volt", "21.0"))
        assertNotNull(Commands.gate(Source.MANUAL, status(true, 1L), 1L, "ac_charging_current", "10"))
        assertNull(Commands.gate(Source.MANUAL, status(false, 1L), 1L, "ac_charging_current", "10"))
    }

    @Test fun manualValueMustBeOfferedAndInsideTheProfile() {
        assertNotNull(Commands.gate(Source.MANUAL, null, 1L, "x", "9", listOf("1", "2")))
        assertNull(Commands.gate(Source.MANUAL, status(false, 1L), 1L, "x", "2", listOf("1", "2")))
        val p = SystemProfile()
        assertNotNull(Commands.gate(Source.MANUAL, status(false, 1L), 1L, "ac_charging_current", (p.maxChgA + 10).toString(), emptyList(), p))
    }

    @Test fun unreadableReportTimeIsStaleAndMissingFieldsBlockAutomation() {
        val unknownAge = Status(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0, "", "", "", "", -1, 1L)
        assertTrue(unknownAge.stale)
        assertNotNull(Commands.gate(Source.AUTOMATION, unknownAge, 1L))
        val missing = status(false, 1L).copy(missing = listOf("PV_Watt"))
        assertNotNull(Commands.gate(Source.TUNER, missing, 1L))
    }

    @Test fun unattendedWritesBlockedEvenWithFreshValidData() {
        val now = 1_000_000_000L
        val fresh = status(false, now)
        for (source in listOf(Source.AUTOMATION, Source.TUNER)) {
            assertEquals("Automatic inverter setting changes are disabled during commissioning",
                Commands.gate(source, fresh, now, "ac_charging_current", "10", listOf("10")))
        }
        assertNull(Commands.gate(Source.MANUAL, fresh, now, "ac_charging_current", "10", listOf("10")))
    }

    @Test fun cachedAndFutureFetchTimesAreBlocked() {
        val now = 1_000_000_000L
        val old = status(false, now - 4 * 60_000L)
        assertNotNull(Commands.gate(Source.MANUAL, old, now))
        assertNotNull(Commands.gate(Source.RESTORE, null, now))
        assertNotNull(Commands.gate(Source.RESTORE, status(false, now + 1), now))
        assertNull(Commands.gate(Source.RESTORE, status(false, now - 30_000L), now))
    }

    @Test fun journalLineSurvivesStorage() {
        val c = Cmd(5, 6, Source.TUNER, "k", "a b", "c", 2, CmdState.ACCEPTED, "note\nwith newline")
        val back = Commands.decode(Commands.encode(c))!!
        assertEquals("note with newline", back.note); assertEquals(Source.TUNER, back.source)
        assertNull(Commands.decode("junk"))
    }

    @Test fun resultMarksOnlyTheNewestAcceptedEntry() {
        val l = listOf(Cmd(2, 2, Source.MANUAL, "k", "1", "2", 0, CmdState.ACCEPTED, ""), Cmd(1, 1, Source.MANUAL, "k", "0", "1", 0, CmdState.ACCEPTED, ""))
        val r = Commands.withResult(l, "k", true)
        assertEquals(CmdState.CONFIRMED, r[0].state); assertEquals(CmdState.ACCEPTED, r[1].state)
        assertEquals(l, Commands.withResult(l, "other", true))
    }
}
