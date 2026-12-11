package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.DayBinding
import pk.nisar.solarmaster.core.HistoryIdentity
import pk.nisar.solarmaster.core.RangeConfirm
import pk.nisar.solarmaster.core.SourceOrigin
import java.time.LocalDate

/** CP1-04: daily totals and readings bound to equipment, selective range confirmation, no arbitrary choice between equal readings. */
class DayBindingTest {
    private val eq1 = "a".repeat(32); private val eq2 = "b".repeat(32)
    private val d = { s: String -> LocalDate.parse(s) }

    @Test fun aBackFilledDayFromBeforeTheCurrentEquipmentIsNeverTaggedAsIts() {
        assertEquals(eq2, DayBinding.tagFor(d("2026-12-05"), eq2, d("2026-12-01")))
        assertNull("measured before the replacement", DayBinding.tagFor(d("2026-11-30"), eq2, d("2026-12-01")))
        assertNull("identity unknown", DayBinding.tagFor(d("2026-12-05"), null, d("2026-12-01")))
        assertNull("start unknown", DayBinding.tagFor(d("2026-12-05"), eq2, null))
    }

    @Test fun onlyTheCurrentEquipmentsDaysOrConfirmedUntaggedDaysAreTrusted() {
        val confirmed = listOf(DayBinding.Range(d("2026-11-01"), d("2026-11-15")))
        assertTrue(DayBinding.trusted(d("2026-12-05"), eq2, eq2, emptyList()))
        assertFalse("another inverter's day, even inside a confirmed range", DayBinding.trusted(d("2026-11-05"), eq1, eq2, confirmed))
        assertTrue("an untagged day the owner confirmed", DayBinding.trusted(d("2026-11-05"), null, eq2, confirmed))
        assertFalse("an untagged day outside the confirmed range", DayBinding.trusted(d("2026-11-20"), null, eq2, confirmed))
        assertFalse("nothing is trusted without an identity", DayBinding.trusted(d("2026-12-05"), eq2, null, confirmed))
    }

    @Test fun rangesParseStrictly() {
        assertEquals(DayBinding.Range(d("2026-11-01"), d("2026-11-15")), DayBinding.Range.parse("2026-11-01..2026-11-15"))
        assertNull("inverted", DayBinding.Range.parse("2026-11-15..2026-11-01"))
        assertNull(DayBinding.Range.parse("2026-11-01")); assertNull(DayBinding.Range.parse("x..y"))
        assertTrue(d("2026-11-15") in DayBinding.Range(d("2026-11-01"), d("2026-11-15")))
    }

    @Test fun aRangeConfirmationMovesAgreeingReadingsAndLeavesDisagreementsUnconfirmed() {
        data class R(val src: String, val m: Long, val v: String)
        val rows = listOf(R("legacy", 1, "x"), R("import-a", 1, "x"), R("legacy", 2, "y"), R("import-a", 2, "z"), R("import-a", 3, "w"))
        val plan = RangeConfirm.plan(rows, { it.m }, { it.v })
        assertEquals(listOf(1L, 3L), plan.move.map { it.m }); assertEquals(listOf(2L), plan.conflictMinutes)
        val r = DayBinding.Range(d("2026-11-01"), d("2026-11-15"))
        assertEquals("the same key on every phone", RangeConfirm.sourceKey("inverter", eq1, r), RangeConfirm.sourceKey("inverter", eq1, r))
        assertNotEquals(RangeConfirm.sourceKey("inverter", eq1, r), RangeConfirm.sourceKey("inverter", eq2, r))
        assertNotEquals(RangeConfirm.sourceKey("inverter", eq1, r), RangeConfirm.sourceKey("breaker", eq1, r))
    }

    @Test fun equalPriorityReadingsForOneInstantAreNeverChosenBetweenArbitrarily() {
        data class R(val t: Long, val o: SourceOrigin, val v: String)
        val rows = listOf(R(1, SourceOrigin.LIVE, "a"), R(1, SourceOrigin.LIVE, "b"), R(2, SourceOrigin.LIVE, "c"), R(2, SourceOrigin.LIVE, "c"),
            R(3, SourceOrigin.IMPORT, "d"), R(3, SourceOrigin.LIVE, "e"))
        val kept = HistoryIdentity.dedupe(rows, { it.t }, { it.o }, { it.v })
        assertEquals("1 conflicts and is left out; 2 agrees; 3 keeps the live reading", listOf(2L to "c", 3L to "e"), kept.map { it.t to it.v })
        assertEquals("without a way to compare, every tie is left out", listOf(3L), HistoryIdentity.dedupe(rows, { it.t }, { it.o }).map { it.t })
    }

    @Test fun changedValuesWithAnUnknownIdentityNeverKeepAnOlderTag() {
        assertNull("restored or unverified values replace a tagged day", DayBinding.nextTag(false, eq1, null))
        assertEquals("an identical re-read keeps its tag", eq1, DayBinding.nextTag(true, eq1, null))
        assertEquals(eq2, DayBinding.nextTag(false, eq1, eq2)); assertEquals(eq2, DayBinding.nextTag(true, eq1, eq2))
        assertNull(DayBinding.nextTag(true, null, null))
    }
}
