package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.LocalReport
import pk.nisar.solarmaster.core.ReportRequest

/** AUD-11: the no-cost summary states the evidence and nothing else. */
class LocalReportTest {
    @Test fun theSummaryStatesOnlyTheEvidenceItWasGiven() {
        val r = ReportRequest("weekly", "2026-W49")
        val s = LocalReport.summary(r, mapOf("pvKwh" to 61.24, "inverterGridKwh" to 12.0, "peakDemandW" to 2140.0, "dataCoveragePct" to 86.0))!!
        assertTrue(s.startsWith("Weekly 2026-W49:"))
        assertTrue(s.contains("61.2 kWh") && s.contains("12.0 kWh") && s.contains("2140 W") && s.contains("86 %"))
        assertFalse("no whole-house figure that was not in the evidence", s.contains("meter counted"))
        assertNull(LocalReport.summary(r, null)); assertNull(LocalReport.summary(r, mapOf("unrelated" to 1)))
    }
}
