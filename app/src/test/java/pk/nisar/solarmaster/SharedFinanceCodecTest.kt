package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate
import java.time.YearMonth

class SharedFinanceCodecTest{
    private val day=LocalDate.of(2026,12,9)
    private val now=MeterAccounting.startOf(day)+3600_000
    private val f=FinanceFence(0,"sel-"+"a".repeat(32),now-90_000,now-1_000,now-120_000,
        day.minusDays(10),1,now-120_000,now-60_000,now-60_000,day.withDayOfMonth(1),20,21,22,
        "b".repeat(32),3,"c".repeat(32),"d".repeat(32),1,2,day.plusDays(20),YearMonth.from(day),
        "catalog-test",BillingScenarioClass.PROTECTED,"e".repeat(32))
    private fun cost(u:Long)=FinanceScenario(u,u*10,20_000,null,u*10+20_000)
    private val p=SharedFinanceProjection(1000,7,cost(1500),cost(1600),cost(1700))
    private fun snapshot(age:Long=0)=JSONObject().put("ok",true).put("snapshot",JSONObject()
        .put("schema",1).put("generation",7).put("issuedAt",now).put("ageMs",age)
        .put("model","CONDITIONAL_BASE_ONLY").put("currency","PKR")
        .put("fence",SharedFinanceCodec.encodeFence(f)).put("projection",SharedFinanceCodec.encodeProjection(p)))
    private val authority=AuthorityState("phone-master",7,"active",0,true,"AUTO",1,null,"phone-viewer",false)

    @Test fun strictWireRoundTripAndExplicitUnavailable(){
        assertEquals(f,SharedFinanceCodec.decodeFence(SharedFinanceCodec.encodeFence(f)))
        assertEquals(22L,f.requiredCursor)
        assertEquals(p,SharedFinanceCodec.decodeProjection(SharedFinanceCodec.encodeProjection(p)))
        assertEquals(SharedFinanceEnvelope(7,now,0,f,p),SharedFinanceCodec.read(snapshot()).snapshot)
        val empty=JSONObject().put("ok",true).put("snapshot",JSONObject.NULL)
        assertNull(SharedFinanceCodec.read(empty).snapshot)
        assertNull(SharedFinanceCodec.fenceRead(JSONObject().put("ok",true).put("generation",7)
            .put("fence",JSONObject.NULL)).fence)
        val unknown=p.copy(low=p.low.copy(fixedChargePaisa=null,modelledBasePaisa=null),
            typical=p.typical.copy(fixedChargePaisa=null,modelledBasePaisa=null),
            high=p.high.copy(fixedChargePaisa=null,modelledBasePaisa=null))
        assertEquals(unknown,SharedFinanceCodec.decodeProjection(SharedFinanceCodec.encodeProjection(unknown)))
    }
    @Test fun strictSchemaRejectsInventedFieldsMalformedEpochsAndNumericStrings(){
        val bad=listOf(
            SharedFinanceCodec.encodeFence(f).put("meter","0"),
            SharedFinanceCodec.encodeFence(f).put("billRevision",1.5),
            SharedFinanceCodec.encodeFence(f).put("authorityEpoch","invalid"),
            SharedFinanceCodec.encodeFence(f).put("periodRev",4),
            SharedFinanceCodec.encodeFence(f).put("counterFingerprint","private"),
            SharedFinanceCodec.encodeFence(f).put("billingAnchorAt",f.observedAt+1))
        bad.forEach{assertTrue(runCatching{SharedFinanceCodec.decodeFence(it)}.isFailure)}
        val amount=SharedFinanceCodec.encodeProjection(p)
        amount.getJSONObject("high").put("totalPayable",123)
        assertTrue(runCatching{SharedFinanceCodec.decodeProjection(amount)}.isFailure)
        assertTrue(runCatching{SharedFinanceCodec.encodeProjection(p.copy(qualifiedDays=15))}.isFailure)
        assertTrue(runCatching{SharedFinanceCodec.encodeProjection(p.copy(high=cost(1400)))}.isFailure)
        assertTrue(runCatching{SharedFinanceCodec.encodeProjection(p.copy(low=p.low.copy(modelledBasePaisa=1)))}.isFailure)
        val malformed=snapshot();malformed.getJSONObject("snapshot").put("currency","USD")
        assertTrue(runCatching{SharedFinanceCodec.read(malformed)}.isFailure)
    }
    @Test fun currentRequiresHealthyMatchingAuthorityAndBoundedReceiptAge(){
        val s=SharedFinanceCodec.read(snapshot(20_000)).snapshot!!
        assertTrue(SharedFinanceCodec.current(s,authority,1000,now+21_000))
        assertFalse(SharedFinanceCodec.current(s,authority.copy(generation=8),1000,now+21_000))
        assertFalse(SharedFinanceCodec.current(s,authority.copy(controllerHealthy=false),1000,now+21_000))
        assertFalse(SharedFinanceCodec.current(s,authority.copy(state="transferring"),1000,now+21_000))
        assertFalse(SharedFinanceCodec.current(s,null,1000,now+21_000))
        assertFalse(SharedFinanceCodec.current(s,authority,-1,now))
        assertFalse(SharedFinanceCodec.current(s,authority,100_000,now+120_000))
        assertFalse(SharedFinanceCodec.current(s,authority,1000,now+86_400_000))
        val nearStale=s.copy(fence=f.copy(observedAt=now-170_000,selectedAt=now-175_000,
            sourceAt=now-180_000,billSavedAt=now-180_000,billingAnchorAt=now-175_000,calendarAnchorAt=now-175_000),
            ageMs=9_000)
        assertTrue(SharedFinanceCodec.current(nearStale,authority,1000,now+10_000))
        assertFalse(SharedFinanceCodec.current(nearStale,authority,1001,now+10_001))
    }
    @Test fun transportUsesExactEndpointsAndDoesNotSendInvalidPublication(){
        var calls=0
        val transport=object:Transport{
            override fun call(method:String,path:String,deviceToken:String?,jsonBody:String?):HttpReply{
                calls++;assertEquals("token-test",deviceToken)
                return when(path){
                    "/api/device/finance/projection/fence"->{
                        assertEquals("GET",method);assertNull(jsonBody)
                        HttpReply(200,JSONObject().put("ok",true).put("generation",7)
                            .put("fence",SharedFinanceCodec.encodeFence(f)).toString())
                    }
                    "/api/device/finance/projection"->if(method=="GET"){
                        assertNull(jsonBody);HttpReply(200,snapshot().toString())
                    }else{
                        assertEquals("POST",method)
                        val j=JSONObject(jsonBody!!)
                        assertEquals(7L,j.getLong("generation"))
                        if(!j.isNull("fence"))assertEquals(f,SharedFinanceCodec.decodeFence(j.getJSONObject("fence")))
                        else assertTrue(j.isNull("projection"))
                        HttpReply(200,JSONObject().put("ok",true).put("duplicate",false).toString())
                    }
                    else->error("Unexpected path")
                }
            }
        }
        val link=DeviceLink(transport,{"token-test"})
        assertEquals(f,link.financeFence().value!!.fence)
        assertEquals(p,link.financeProjection().value!!.snapshot!!.projection)
        assertTrue(link.publishFinanceProjection(7,now,f,p).ok)
        assertFalse(link.publishFinanceProjection(7,now,null,p).ok)
        assertTrue(link.publishFinanceProjection(7,now,null,null).ok)
        assertEquals(4,calls)
    }
}
