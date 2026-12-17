package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.BillIdentity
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
}
