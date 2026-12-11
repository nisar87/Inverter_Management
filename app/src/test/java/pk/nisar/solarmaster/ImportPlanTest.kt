package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.ImportPlan

/** CP1-05: imports are idempotent, overlapping imports do not duplicate minutes, and conflicts are never resolved arbitrarily. */
class ImportPlanTest {
    private data class R(val minute: Long, val v: String)
    private fun plan(incoming: List<R>, existing: Map<Long, String> = emptyMap()) = ImportPlan.plan(incoming, existing, { it.minute }, { it.v })

    @Test fun theSameReadingsAlwaysHaveTheSameIdentityWhateverTheirOrderOrRepetition() {
        val a = listOf(1L to "x", 2L to "y", 3L to "z")
        val id = ImportPlan.identity("inverter", 1, a)
        assertEquals(id, ImportPlan.identity("inverter", 1, a.reversed()))
        assertEquals(id, ImportPlan.identity("inverter", 1, a + a))
        assertNotEquals("another equipment epoch is another import", id, ImportPlan.identity("inverter", 2, a))
        assertNotEquals(id, ImportPlan.identity("inverter", 1, listOf(1L to "x", 2L to "y", 3L to "Z")))
        assertTrue(id.startsWith("import-") && id.length == 31)
    }

    @Test fun importingTheSameFileTwiceAddsNothingTheSecondTime() {
        val file = (1L..100L).map { R(it, "v$it") }
        val first = plan(file); assertEquals(100, first.insert.size)
        val stored = first.insert.associate { it.minute to it.v }
        val again = plan(file, stored)
        assertEquals(0, again.insert.size); assertEquals(100, again.duplicates); assertEquals(0, again.conflicts)
    }

    @Test fun anOverlappingExportAddsOnlyTheMinutesNotAlreadyImported() {
        val stored = (1L..60L).associateWith { "v$it" }
        val next = plan((31L..90L).map { R(it, "v$it") }, stored)
        assertEquals((61L..90L).toList(), next.insert.map { it.minute }); assertEquals(30, next.duplicates)
    }

    @Test fun differentReadingsForAnImportedMinuteAreAConflictNotAReplacement() {
        val next = plan(listOf(R(5, "other"), R(6, "v6")), mapOf(5L to "v5"))
        assertEquals(listOf(6L), next.insert.map { it.minute }); assertEquals(listOf(5L), next.conflictMinutes)
    }

    @Test fun aMinuteRepeatedInsideTheFileWithDifferentValuesIsStoredFromNeitherCopy() {
        val p = plan(listOf(R(7, "a"), R(7, "b"), R(8, "c"), R(8, "c")))
        assertEquals(listOf(8L), p.insert.map { it.minute }); assertEquals(1, p.duplicates); assertEquals(listOf(7L), p.conflictMinutes)
    }

    @Test fun anInterruptedImportCompletesWhenTheSameFileIsImportedAgain() {
        val file = (1L..10L).map { R(it, "v$it") }
        val half = plan(file).insert.take(4).associate { it.minute to it.v }   // the first chunks were committed, then the app stopped
        val resume = plan(file, half)
        assertEquals((5L..10L).toList(), resume.insert.map { it.minute }); assertEquals(4, resume.duplicates)
        assertEquals(ImportPlan.identity("inverter", 1, file.map { it.minute to it.v }), ImportPlan.identity("inverter", 1, file.map { it.minute to it.v }))
    }
}
