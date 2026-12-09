package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class BillIdentityTest {
    private fun key(a:String="0001234567",b:String="01002000300004",c:String="S-P 123456") =
        BillIdentity.key(mapOf(BillIdentity.CONSUMER to a,BillIdentity.REFERENCE to b,BillIdentity.SERIAL to c))!!
    @Test fun exactIdentityAndLeadingZeros() {
        assertEquals(key(),key(b="01 00200 0300004",c="SP123456"))
        assertEquals("4567",key().consumerSuffix)
        assertNull(BillIdentity.normalize(BillIdentity.CONSUMER,"000I234567"))
        assertNull(BillIdentity.normalize(BillIdentity.REFERENCE,"1002000300004"))
        assertNull(BillIdentity.normalize(BillIdentity.SERIAL,"S-P 12O456"))
        assertNull(BillIdentity.key(mapOf(BillIdentity.CONSUMER to "0001234567")))
        assertNotEquals(key(),key(a="1001234567"))
    }
    @Test fun scanOrderDoesNotReassignRegisteredAccounts() {
        val first=key()
        val second=key("0002234567","01002000300005","S-P 654321")
        assertEquals(BillRoute(BillRouteStatus.REGISTER,0),BillRouting.resolve(first,emptyList(),emptySet()))
        val registered=listOf(RegisteredBillMeter(0,first))
        assertEquals(BillRoute(BillRouteStatus.REGISTER,1),BillRouting.resolve(second,registered,setOf(0)))
        val both=registered+RegisteredBillMeter(1,second)
        assertEquals(BillRoute(BillRouteStatus.MATCHED,1),BillRouting.resolve(second,both,setOf(0,1)))
        assertEquals(BillRoute(BillRouteStatus.MATCHED,0),BillRouting.resolve(first,both,setOf(0,1)))
    }
    @Test fun partialIdentityAndChangedMeterSerialAreHeld() {
        val old=listOf(RegisteredBillMeter(0,key()))
        assertEquals(BillRouteStatus.CONFLICT,BillRouting.resolve(key(c="S-P 111111"),old,emptySet()).status)
        assertEquals(BillRouteStatus.CONFLICT,BillRouting.resolve(key(a="0009999999"),old,emptySet()).status)
        assertEquals(BillRouteStatus.CONFLICT,BillRouting.resolve(key(b="01002000300006"),old,emptySet()).status)
    }
    @Test fun existingUnboundHistoryCannotBeAssignedSilently() {
        assertEquals(BillRouteStatus.NEEDS_ASSOCIATION,BillRouting.resolve(key(),emptyList(),setOf(1)).status)
        assertEquals(BillRoute(BillRouteStatus.REGISTER,1,true),BillRouting.resolve(key(),emptyList(),setOf(1),1))
        // An explicit association to the other free slot also requires physical verification.
        assertEquals(BillRoute(BillRouteStatus.REGISTER,0,true),BillRouting.resolve(key(),emptyList(),setOf(1),0))
    }
    @Test fun reviewedDigestRequiresExactlyRegisteredIdentity() {
        val a=RegisteredBillMeter(0,key())
        val b=RegisteredBillMeter(1,key("0002234567","01002000300005","SP654321"))
        val digest=BillRouting.reviewedDigest(0,listOf(a,b))!!
        assertTrue(digest.matches(Regex("[0-9a-f]{64}")))
        assertEquals(digest,BillRouting.reviewedDigest(0,listOf(b,a)))
        assertEquals(digest,BillRouting.reviewedDigest(0,listOf(a)))
        assertNotEquals(digest,BillRouting.reviewedDigest(1,listOf(b)))
        assertNull(BillRouting.reviewedDigest(1,listOf(a)))
        assertNull(BillRouting.reviewedDigest(2,listOf(a,b)))
        assertNull(BillRouting.reviewedDigest(0,listOf(a,a)))
        assertNull(BillRouting.reviewedDigest(0,listOf(a,b.copy(identity=a.identity))))
    }
    @Test fun accountOrPhysicalSlotChangesInvalidateDigest() {
        val old=key()
        val digest=BillRouting.reviewedDigest(0,listOf(RegisteredBillMeter(0,old)))
        val changed=listOf(key(a="0009999999"),key(b="01002000300006"),key(c="SP111111"))
        for(identity in changed){
            assertNotEquals(digest,BillRouting.reviewedDigest(0,listOf(RegisteredBillMeter(0,identity))))
        }
        assertNotEquals(digest,BillRouting.reviewedDigest(1,listOf(RegisteredBillMeter(1,old))))
        assertNull(BillRouting.reviewedDigest(0,listOf(RegisteredBillMeter(0,old.copy(serialHash="invalid")))))
    }
    @Test fun thirdAccountAndCorruptRegistryRefused() {
        val old=listOf(RegisteredBillMeter(0,key()),RegisteredBillMeter(1,key("0002234567","01002000300005","SP654321")))
        assertEquals(BillRouteStatus.FULL,BillRouting.resolve(key("0003333333","01002000300006","SP444444"),old,setOf(0,1)).status)
        assertEquals(BillRouteStatus.INVALID,BillRouting.resolve(key(),old+old.first(),emptySet()).status)
        assertEquals(BillRouteStatus.INVALID,BillRouting.resolve(null,old,emptySet()).status)
    }
}
