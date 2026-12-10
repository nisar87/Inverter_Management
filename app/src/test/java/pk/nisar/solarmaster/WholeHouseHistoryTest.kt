package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

/** T03 / FINAL-07: whole-house history import and the AI reply codec. */
class WholeHouseHistoryTest {
    private val today = LocalDate.of(2026, 12, 10)

    @Test fun parsesDaysAndMonthsAndReportsEveryBadLine() {
        val (ok, bad) = WholeHouseHistory.parse("Date,Energy\n2026-12-01,12.4\n2026/12/02;13 kWh\n2026-11,380\n2026-12-11,5\n2026-12-03,9999\nnot a line\n", today)
        assertEquals(listOf(Triple("2026-12-01", true, 12.4), Triple("2026-12-02", true, 13.0), Triple("2026-11", false, 380.0)), ok)
        assertEquals(3, bad.size)       // a future day, an implausible value and a line without a value
    }

    @Test fun duplicatesAreSkippedConflictsAreNotAppliedAndCorrectionsKeepHistory() {
        val first = WholeHouseHistory.merge(emptyList(), listOf(Triple("2026-12-01", true, 12.4)), "tuya-file", "ab", 1L)
        assertEquals(1, first.accepted.size)
        val again = WholeHouseHistory.merge(first.accepted, listOf(Triple("2026-12-01", true, 12.4), Triple("2026-12-01", true, 12.4)), "tuya-file", "ab", 2L)
        assertTrue(again.accepted.isEmpty()); assertEquals(2, again.duplicates)
        val other = WholeHouseHistory.merge(first.accepted, listOf(Triple("2026-12-01", true, 15.0)), "tuya-file", "cd", 3L)
        assertTrue(other.accepted.isEmpty()); assertEquals(listOf("2026-12-01" to 15.0), other.conflicts)
        val corrected = WholeHouseHistory.correct(first.accepted, "2026-12-01", 15.0, 4L, today)!!
        assertEquals(2, corrected.size); assertTrue(corrected[0].superseded); assertEquals(15.0, corrected.single { !it.superseded }.kwh, 0.0)
        assertEquals(2, corrected.single { !it.superseded }.revision)
        assertNull(WholeHouseHistory.correct(first.accepted, "2026-12-10", 1.0, 5L, today))          // today is not finished
        assertEquals(corrected, WholeHouseHistory.decode(WholeHouseHistory.encode(corrected)))
    }

    @Test fun coverageCountsDaysAndWholeMonthsAndListsWhatIsUnavailable() {
        val e = listOf(WholeHouseEntry("2026-11", false, 380.0, "tuya-file", null, 1, 1), WholeHouseEntry("2026-12-01", true, 12.0, "manual", null, 1, 1))
        val c = WholeHouseHistory.coverage(e, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 12, 3))
        assertEquals(31, c.daysCovered); assertEquals(33, c.daysInRange)
        assertEquals(listOf(LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 3)), c.missing)
    }

    @Test fun aiRepliesAreValidatedAndRefusalsExplained() {
        val ans = JSONObject().put("status", "ok").put("answer", JSONObject().put("question", "How much reserve?").put("answer", "Keep about 54 %.")
            .put("basis", listOf("requiredReservePct")).put("confidence", "medium").put("generatedAt", "2026-12-10T06:00:00Z"))
        val t = AiCodec.answer(ans)!!
        assertEquals("Keep about 54 %.", t.text); assertFalse(t.cached)
        assertNull(AiCodec.answer(JSONObject().put("status", "over_cap")))
        assertTrue(AiCodec.reason("over_cap").contains("budget"))
        val st = AiCodec.status(JSONObject().put("enabled", true).put("capMicroUsd", 500_000).put("spentMicroUsd", 1200).put("remainingMicroUsd", 498_800).put("suspended", JSONObject.NULL))
        assertEquals(500_000L, st.capMicroUsd); assertFalse(st.suspended)
    }
}
