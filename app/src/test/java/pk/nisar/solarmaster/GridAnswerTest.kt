package pk.nisar.solarmaster

import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.core.GridRequests

class GridAnswerTest {
    @Test fun refusalIsShownInPlainWords() {
        val t = GridRequests.describe(GridRequests.Answer("REJECTED", "not_commissioned"), true)
        assertTrue(t, t.startsWith("Refused:") && t.contains("not enabled"))
    }
    @Test fun confirmedSaysWhichWay() {
        assertTrue(GridRequests.describe(GridRequests.Answer("CONFIRMED", null), true).contains("grid is ON"))
        assertTrue(GridRequests.describe(GridRequests.Answer("CONFIRMED", null), false).contains("grid is OFF"))
    }
    @Test fun unconfirmedTellsOwnerToCheck() {
        assertTrue(GridRequests.describe(GridRequests.Answer("UNCONFIRMED", "readback_timeout"), false).contains("Check the breaker"))
    }
    @Test fun noAnswerIsNeverDone() {
        val t = GridRequests.describe(null, true)
        assertTrue(t, !t.startsWith("Done") && t.contains("check the breaker"))
    }
}
