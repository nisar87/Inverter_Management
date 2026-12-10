package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.data.BillAuthority

/** CP1-07: a bill is uploaded only under the authority that confirmed it. */
class BillAuthorityTest {
    @Test fun onlyTheExactAuthorityInForceMayUploadABill() {
        assertTrue(BillAuthority.uploadable("i-abc|7", "i-abc|7"))
        assertFalse("an earlier controller generation", BillAuthority.uploadable("i-abc|6", "i-abc|7"))
        assertFalse("another installation", BillAuthority.uploadable("i-def|7", "i-abc|7"))
        assertFalse("confirmed while standalone", BillAuthority.uploadable("standalone", "standalone"))
        assertFalse("recorded before authority was kept", BillAuthority.uploadable("", "i-abc|7"))
        assertFalse("no authority now", BillAuthority.uploadable("i-abc|7", null))
    }
}
