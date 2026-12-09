package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class BillingReviewGateTest{
    private val at=1_800_000_000_000L
    private val context=BillingReviewContext("a".repeat(32),3,0,"b".repeat(32),"c".repeat(32),2,at,
        "d".repeat(64),"e".repeat(64),"f".repeat(64),"load-one","sel-"+"a".repeat(32))

    @Test fun aTicketCanOnlyBeConsumedOnce(){
        val gate=BillingReviewGate()
        val ticket=gate.issue(context,7,1000)!!
        assertTrue(gate.consume(ticket,7,1001,true))
        assertFalse(gate.consume(ticket,7,1002,true))
    }

    @Test fun expirationRollbackAndControllerChangeFailClosed(){
        val gate=BillingReviewGate()
        val start=1000L
        val expired=gate.issue(context,7,start)!!
        assertFalse(gate.consume(expired,7,start+BillingReviewGate.MAX_AGE_MS+1,true))
        val rollback=gate.issue(context,7,start)!!
        assertFalse(gate.consume(rollback,7,start-1,true))
        val transfer=gate.issue(context,7,start)!!
        assertFalse(gate.consume(transfer,8,start+1,true))
        assertFalse(gate.consume(transfer,7,start+2,true))
        assertFalse(expired.fresh(7,start+BillingReviewGate.MAX_AGE_MS+1))
        assertFalse(transfer.fresh(8,start+1))
    }

    @Test fun newReviewInvalidatesOldWithoutConsumingNew(){
        val gate=BillingReviewGate()
        val first=gate.issue(context,7,1000)!!
        val second=gate.issue(context,7,1000)!!
        assertNotEquals(first,second)
        gate.cancel(first)
        assertFalse(gate.consume(first,7,1001,true))
        assertFalse(gate.consume(second.copy(context=context.copy(registryRev=4)),7,1001,true))
        assertTrue(gate.consume(second,7,1001,true))
    }

    @Test fun declineCancelAndRestartRequireNewReview(){
        val gate=BillingReviewGate()
        val declined=gate.issue(context,7,1000)!!
        assertFalse(gate.consume(declined,7,1001,false))
        assertFalse(gate.consume(declined,7,1002,true))
        val cancelled=gate.issue(context,7,1000)!!
        gate.cancel(cancelled)
        assertFalse(gate.consume(cancelled,7,1002,true))
        val pending=gate.issue(context,7,1000)!!
        assertFalse(BillingReviewGate().consume(pending,7,1002,true))
        gate.invalidate()
        assertFalse(gate.consume(pending,7,1002,true))
    }

    @Test fun invalidContextOrGenerationCannotIssueTicket(){
        val gate=BillingReviewGate()
        val first=gate.issue(context,7,1000)!!
        assertNull(gate.issue(context.copy(meter=2),7,1001))
        assertFalse(gate.consume(first,7,1002,true))
        assertNull(gate.issue(context,0,1000))
        assertNull(gate.issue(context,7,-1))
    }
}
