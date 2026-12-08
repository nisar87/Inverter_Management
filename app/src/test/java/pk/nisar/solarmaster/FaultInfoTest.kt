package pk.nisar.solarmaster

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.core.FaultInfo

class FaultInfoTest {
    @Test fun code59ExistsAndCode56IsGone() {
        val codes = FaultInfo.all.map { it.first }
        assertTrue("59" in codes)
        assertFalse("56" in codes)
    }

    @Test fun explainsCodeInBrackets() {
        assertTrue(FaultInfo.explain("Error (04): Battery Low").startsWith("Battery low"))
        assertTrue(FaultInfo.explain("Something else").contains("inverter display"))
    }

    @Test fun warningTableHasOverloadAndDerating() {
        val w = FaultInfo.warnings.toMap()
        assertTrue(w.containsKey("07")); assertTrue(w.containsKey("10")); assertTrue(w.containsKey("E9"))
    }
}
