package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.VendorObservation

class ValidatedObservationTest {
    @Test fun malformedValuesAreUnknownNotZero() {
        assertEquals(24.7,VendorObservation.volts("24.7 V")!!,0.0)
        assertEquals(0.0,VendorObservation.watts("0 W")!!,0.0)
        assertEquals(42.0,VendorObservation.percent("42%")!!,0.0)
        assertNull(VendorObservation.volts("0"))
        assertNull(VendorObservation.percent("101"))
        for(v in listOf("","bad123","NaN","-1","12Wfoo","4.5kW")) assertNull(VendorObservation.watts(v))
        assertNull(VendorObservation.chargeAmps("invalid"))
    }
}
