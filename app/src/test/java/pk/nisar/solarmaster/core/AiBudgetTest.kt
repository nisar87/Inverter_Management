package pk.nisar.solarmaster.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.data.Setting
import java.time.LocalDate

class AiBudgetTest {
    private val inPhase = LocalDate.of(2026, 12, 20)
    private val after = LocalDate.of(2027, 1, 6)

    @Test fun learningStopsAfterTheEndDate() {
        assertTrue(AiBudget.learningPhase(LocalDate.of(2027, 1, 5)))
        assertTrue(!AiBudget.learningPhase(after))
        assertNotNull(AiBudget.refusal(after, true, 0, 0, 0, 1))
    }

    @Test fun dailyAndTotalCapsHold() {
        assertNull(AiBudget.refusal(inPhase, true, 0, 0, 0, 1_000_000))
        assertNotNull(AiBudget.refusal(inPhase, true, 0, 4_500_000, 0, 1_000_000))
        assertNotNull(AiBudget.refusal(inPhase, true, 99_500_000, 0, 0, 1_000_000))
    }

    @Test fun questionsAfterLearningUseTheMonthlyCap() {
        assertNull(AiBudget.refusal(after, false, 50_000_000, 0, 1_000_000, 500_000))
        assertNotNull(AiBudget.refusal(after, false, 50_000_000, 0, 2_800_000, 500_000))
    }

    @Test fun costIsNeverBelowRealisticPrice() {
        assertEquals(5_000L * 5 + 1_000L * 25, AiBudget.cost(5_000, 1_000))
        assertTrue(AiBudget.worstCase(9_000, 1_000) >= AiBudget.cost(3_000, 1_000))
    }

    @Test fun suggestionsKeepOnlyOfferedChanges() {
        val settings = listOf(Setting("a", "Mode", "x", listOf("x", "y")), Setting("b", "Free text", "1", emptyList()))
        val reply = """Here you go {"suggestions":[
            {"key":"a","value":"y","why":"better"},
            {"key":"a","value":"z","why":"not offered"},
            {"key":"b","value":"2","why":"no list"},
            {"key":"c","value":"1","why":"unknown"},
            {"key":"a","value":"x","why":"same"}]}"""
        val r = AiSuggestions.parse(reply, settings)
        assertEquals(1, r.size)
        assertEquals("y", r[0].to)
        assertTrue(AiSuggestions.parse("no json", settings).isEmpty())
    }
}
