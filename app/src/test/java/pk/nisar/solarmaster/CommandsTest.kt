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
        assertNull(Commands.gate(Source.AUTOMATION, status(false, now - 60_000L), now))
    }

    @Test fun manualWritesAreNotBlockedByData() {
        assertNull(Commands.gate(Source.MANUAL, null, 1L))
        assertNull(Commands.gate(Source.RESTORE, null, 1L))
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
