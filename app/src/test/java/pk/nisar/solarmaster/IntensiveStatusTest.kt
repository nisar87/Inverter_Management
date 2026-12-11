package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class IntensiveStatusTest {
    private val start=1_800_000_000_000L
    private val id="12345678-1234-1234-1234-123456789abc"
    private fun active()=JSONObject().put("state","active").put("provider","anthropic").put("normalAllowed",false)
        .put("campaignId",id).put("startedAt",start).put("plannedEndAt",start+25*86_400_000L)
        .put("creditExpiresAt",start+3*86_400_000L).put("day",1).put("phase","household_discovery")
        .put("observedSlots",1).put("possibleSlots",1).put("allowanceMicroUsd",100_000_000)
        .put("consumedMicroUsd",500).put("reservedMicroUsd",0).put("remainingMicroUsd",98_999_500)
        .put("usableResponses",1).put("heldResponses",0).put("model","claude-sonnet-5-5")
    @Test fun slotsFollowStartAndCreditExpiry(){
        val s=IntensiveStatus.parse(active())
        assertNull(s.slot(start-1));assertEquals(0L,s.slot(start));assertEquals(0L,s.slot(start+1_799_999))
        assertEquals(1L,s.slot(start+1_800_000));assertNull(s.slot(start+3*86_400_000L))
        assertEquals("house|il|"+id+"|1",s.attemptKey("house",start+1_800_000))
    }
    @Test fun malformedActiveStatusCannotBeTreatedAsNormal(){
        for(j in listOf(active().put("provider","openai"),active().put("campaignId","invalid"),
            active().put("observedSlots",2),active().put("creditExpiresAt",start),active().put("day","1"))){
            assertTrue(runCatching{IntensiveStatus.parse(j)}.isFailure)
        }
    }
    @Test fun terminalCampaignCannotCreateIntensiveSlots(){
        val s=IntensiveStatus.parse(active().put("state","complete").put("provider","openai").put("normalAllowed",true).put("model",JSONObject.NULL))
        assertNull(s.slot(start));assertTrue(s.normalAllowed)
    }

    @Test fun postReturnFollowUpUsesItsOwnBoundedOpportunityLifetime(){
        val event=JSONObject().put("type","GRID_RETURN_CONTINUED_DISCHARGE").put("key","il:"+"a".repeat(56)).put("atMs",start)
        val e=IntensiveStatus.parse(active().put("eventOpportunity",event)).eventOpportunity!!
        assertFalse(e.fresh(start-1));assertTrue(e.fresh(start+1_800_000L));assertFalse(e.fresh(start+1_800_001L))
        val normal=IntensiveEvent.parse(JSONObject(event.toString()).put("type","GRID_RETURN"))
        assertFalse(normal.fresh(start+300_001L))
    }

    @Test fun terminalAccountingHoldIsExplicitAndCannotCoexistWithPaidPermission(){
        val j=active().put("state","complete").put("provider","local").put("model",JSONObject.NULL)
            .put("transitionBlockReason","unreconciled_spending").put("reservedMicroUsd",4000000)
        val s=IntensiveStatus.parse(j)
        assertFalse(s.normalAllowed);assertNull(s.slot(start));assertEquals("unreconciled_spending",s.transitionBlockReason)
        assertTrue(runCatching{IntensiveStatus.parse(JSONObject(j.toString()).put("provider","openai").put("normalAllowed",true))}.isFailure)
        assertTrue(runCatching{IntensiveStatus.parse(JSONObject(j.toString()).put("transitionBlockReason","unknown"))}.isFailure)
    }

    @Test fun qualifiedDailyReviewDayIsServerOwnedAndBoundToCurrentCampaignDay(){
        val day2=active().put("day",2).put("observedSlots",1).put("possibleSlots",49)
        val now=start+86_400_000L
        val withheld=IntensiveStatus.parse(JSONObject(day2.toString()).put("reviewOpportunityDay",0))
        assertNull(withheld.reviewDay(now))
        val ready=IntensiveStatus.parse(JSONObject(day2.toString()).put("reviewOpportunityDay",1))
        assertEquals(1,ready.reviewDay(now))
        assertNull(ready.reviewDay(start));assertNull(ready.reviewDay(now+86_400_000L))
        assertEquals(1,IntensiveStatus.parse(day2).reviewDay(now))
        assertTrue(runCatching{IntensiveStatus.parse(JSONObject(day2.toString()).put("reviewOpportunityDay",2))}.isFailure)
        assertTrue(runCatching{IntensiveStatus.parse(JSONObject(day2.toString()).put("reviewOpportunityDay","1"))}.isFailure)
    }
}
