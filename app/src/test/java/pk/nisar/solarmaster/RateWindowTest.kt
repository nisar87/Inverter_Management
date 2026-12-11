package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Test
import pk.nisar.solarmaster.core.RateWindow

class RateWindowTest {
    @Test fun restartKeepsOnlyTheLastMinute() {
        val now = 1_000_000L
        val saved = RateWindow.encode(listOf(now - 90_000, now - 59_000, now - 1_000))
        assertEquals(listOf(now - 59_000, now - 1_000), RateWindow.parse(saved, now))
        assertEquals(emptyList<Long>(), RateWindow.parse("junk,,", now))
        assertEquals(emptyList<Long>(), RateWindow.parse(RateWindow.encode(listOf(now + 5_000)), now))   // a time in the future is ignored
    }
}
