package pk.nisar.solarmaster

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.BillIdentity
import pk.nisar.solarmaster.core.BillScanDraft
import pk.nisar.solarmaster.core.IescoBillQr

class IescoBillQrTest {
    // Made-up numbers and ids. Never put a real bill here.
    private val sample = """----- CONSUMER DETAILS -----
REF NO: 12345678901234
DIVISION NAME:TEST
CONSUMER ID: 1234567890
SAN LOAD: 2
----- ENERGY DETAILS = 1544.00 -----
UNITS: 100
VARIABLE CHRG: 1054.00
FIXED CHRG: 400
----- TAXES = 296.00 -----
ED: 16.00
GST: 280
-----  FPA DETAILS = 400.50 -----
FPA_ENERGY :340.89
 10.5400 X 100"""

    @Test fun readsUnitsAmountAndIds() {
        val d = IescoBillQr.parse(sample)!!
        assertEquals("100", d.fields["Billed units"])
        assertEquals("2240.50", d.fields["Bill amount"])
        assertEquals("1234567890", d.identity[BillIdentity.CONSUMER])
        assertEquals("12345678901234", d.identity[BillIdentity.REFERENCE])
        assertTrue(d.needsReview.contains("Bill amount")); assertTrue(d.needsReview.contains("Reading date"))
    }

    @Test fun otherTextIsNotABill() {
        assertNull(IescoBillQr.parse("https://example.com/pay?id=1"))
        assertNull(IescoBillQr.parse(sample.replace("UNITS: 100", "UNITS: abc")))
        assertNull(IescoBillQr.parse(sample.replace("CONSUMER ID: 1234567890", "CONSUMER ID: 12")))
        assertNull(IescoBillQr.parse(sample.replace("ENERGY DETAILS = 1544.00", "ENERGY DETAILS")))
    }

    @Test fun decodesARealQrImage() {
        val m = QRCodeWriter().encode(sample, BarcodeFormat.QR_CODE, 420, 420)
        val px = IntArray(420 * 420) { if (m.get(it % 420, it / 420)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        assertEquals(sample, IescoBillQr.decode(px, 420, 420))
        assertNull(IescoBillQr.decode(IntArray(100 * 100) { 0xFFFFFFFF.toInt() }, 100, 100))
    }

    @Test fun qrWinsAndPhotoAddsDatesAndReadings() {
        val qr = IescoBillQr.parse(sample)!!
        val photo = BillScanDraft(mapOf("Reading date" to "2026-12-10", "Billed units" to "101", "Previous reading" to "900", "Current reading" to "1000"),
            "Protected", setOf("Billed units"), listOf("Read by AI from your photo. Check every figure against the paper bill."), true, emptyMap())
        val d = IescoBillQr.merge(qr, photo)
        assertEquals("100", d.fields["Billed units"]); assertEquals("2026-12-10", d.fields["Reading date"]); assertEquals("1000", d.fields["Current reading"])
        assertEquals("2240.50", d.fields["Bill amount"]); assertEquals("Protected", d.classification)
        assertTrue(d.warnings.any { it.contains("differs from the QR") })
        assertSame(qr, IescoBillQr.merge(qr, null))
    }
}
