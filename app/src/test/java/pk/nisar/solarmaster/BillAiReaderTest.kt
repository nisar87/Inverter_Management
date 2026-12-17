package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.data.BillAiReader

class BillAiReaderTest {
    private val good = mapOf("readingDate" to "2026-12-10", "billedUnits" to "412", "billAmount" to "18250.50", "previousReading" to "1000",
        "currentReading" to "1412", "consumerId" to "1234567890", "referenceNumber" to "12345678901234", "meterNumber" to "AB123456", "classification" to "Protected")

    @Test fun fullAnswerBecomesTheSameDraftAsTheOcrReader() {
        val d = BillAiReader.draft(good)!!
        assertEquals("412", d.fields["Billed units"]); assertEquals("2026-12-10", d.fields["Reading date"])
        assertEquals(3, d.identity.size); assertEquals("Protected", d.classification)
        assertTrue(d.recognizedIesco); assertTrue(d.warnings.first().startsWith("Read by AI"))
    }

    @Test fun badValuesAreDroppedNotFixedAndTooFewFieldsMeansFallBack() {
        assertNull(BillAiReader.draft(mapOf("billedUnits" to "412")))
        val d = BillAiReader.draft(good + mapOf("billAmount" to "1,8250", "consumerId" to "12"))!!
        assertFalse(d.fields.containsKey("Bill amount")); assertFalse(d.identity.containsKey("Consumer ID"))
        assertTrue(d.warnings.any { it.contains("account identifiers") })
    }

    @Test fun readingsThatDoNotAddUpAreFlagged() {
        val d = BillAiReader.draft(good + mapOf("currentReading" to "1500"))!!
        assertTrue(d.warnings.any { it.contains("differ") })
    }
}
