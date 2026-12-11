package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.ChargeCounter
import pk.nisar.solarmaster.core.TelemetryImport
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TelemetryImportTest {
    private val hdr = "S.No.\tDate\tTime\tAc Volt\tAc Hz\tOutput Volt\tOutput Hz\tOutput Load Va\tOutput Load W\tOutput Load P\tBattery Volt\tBattery Charging\tBattery Discharging\tBattery Status\tPv Amp\tPv Volt\tPv Watt\tInv Temp\tIn Mode\tIn Fault\t"
    private fun row(n: Int, date: String, time: String, ac: String, batt: String, chg: String, dis: String, soc: String, mode: String, fault: String, w: String = "2669") =
        "$n\t$date\t$time\t$ac\t50\t$ac\t50\t2700\t$w\t80\t$batt\t$chg\t$dis\t$soc\t0\t0\t0\t40,38\t$mode\t$fault"

    // The two minutes from spec section 5 (AC lost, then grid back with the reported percentage jumping 0 to 42).
    private val fixture = hdr + "\n" +
        row(1, "29-11-2026", "17:00", "0", "21.1", "0", "139", "0", "B", "04") + "\n" +
        row(2, "29-11-2026", "17:01", "232.4", "24.7", "0", "0", "42", "L", "0", "2767") + "\n"

    @Test fun readsTabTextAndKeepsCodes() {
        val (s, r) = TelemetryImport.parse(listOf(fixture))
        assertEquals(2, r.rows); assertEquals(0, r.invalidRows); assertEquals(0, r.missingMinutes)
        assertEquals("04", s[0].faultCode); assertEquals("B", s[0].mode); assertEquals(21.1, s[0].battV!!, 1e-9)
        assertEquals(LocalDateTime.of(2026, 11, 29, 17, 0), s[0].time)
    }

    @Test fun blankIsNullNotZero() {
        val bad = hdr + "\n" + row(1, "01-11-2026", "00:00", "", "27", "0", "0", "100", "L", "0")
        val s = TelemetryImport.parse(listOf(bad)).first.single()
        assertNull(s.acV); assertEquals(27.0, s.battV!!, 1e-9)
    }

    @Test fun reportsDuplicatesGapsAndBadRows() {
        val text = hdr + "\n" + row(1, "01-11-2026", "00:00", "240", "27", "0", "0", "100", "L", "0") + "\n" +
            row(2, "01-11-2026", "00:00", "240", "27", "0", "0", "100", "L", "0") + "\n" +
            row(3, "01-11-2026", "00:04", "240", "27", "0", "0", "100", "L", "0") + "\n" + "garbage line\n"
        val r = TelemetryImport.parse(listOf(text)).second
        assertEquals(3, r.rows); assertEquals(1, r.invalidRows); assertEquals(1, r.duplicates)
        assertEquals(3, r.missingMinutes); assertEquals(3, r.longestGapMin)
    }

    @Test fun wrongColumnsAreRejected() {
        val r = TelemetryImport.parse(listOf("a\tb\tc\n1\t2\t3")).second
        assertEquals(0, r.rows); assertTrue(r.problems.isNotEmpty())
    }

    @Test fun reportedPercentageJumpIsNeverCountedAsCharge() {
        val (s, _) = TelemetryImport.parse(listOf(fixture))
        // 42 points of reported rise, but measured current is 139 A out then 0 A: the counter sees only discharge.
        val ah = ChargeCounter.netAh(s[0], s[1])!!
        assertTrue(ah < 0)
        assertEquals(-139.0 / 2 / 60.0, ah, 1e-9)
    }

    @Test fun longGapGivesNoEstimate() {
        val a = TelemetryImport.parseRow(row(1, "01-11-2026", "00:00", "240", "27", "5", "0", "100", "L", "0"))!!
        val b = TelemetryImport.parseRow(row(2, "01-11-2026", "00:30", "240", "27", "5", "0", "100", "L", "0"))!!
        assertNull(ChargeCounter.netAh(a, b))
    }

    @Test fun zipIsReadWithoutPaths() {
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo).use { z -> z.putNextEntry(ZipEntry("../../evil.xls")); z.write(fixture.toByteArray()); z.closeEntry() }
        val texts = TelemetryImport.readZip(bo.toByteArray().inputStream())
        assertEquals(1, texts.size); assertEquals(2, TelemetryImport.parse(texts).second.rows)
    }
}
