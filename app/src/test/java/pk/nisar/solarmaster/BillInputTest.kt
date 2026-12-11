package pk.nisar.solarmaster

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.BillInput

class BillInputTest {
    @Test fun exactDecimalAndUnknownComponentsArePreserved() {
        val input = BillInput.extract("Reading date: 2024-02-29\nUnits consumed: 85.03\nBill amount: PKR 1,234.56\nFPA: -10.50\nAccount: fixture")
        val bill=BillInput.review(input,"Protected",LocalDate.of(2024,3,1))
        assertEquals(8503L,bill.units)
        assertEquals(123456L,bill.amount)
        assertEquals(-1050L,bill.fpa!!)
        assertNull(bill.taxes)
        assertFalse(input.containsKey("Account"))
    }

    @Test fun ambiguousOrMalformedFieldsRequireOwnerEntry() {
        assertTrue(BillInput.extract("Total units: 12\nBilled units: 13\nBill amount: 1,23").isEmpty())
        assertNull(BillInput.hundredths("1e5"))
        assertNull(BillInput.hundredths("12.999"))
    }
}
