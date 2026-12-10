package pk.nisar.solarmaster

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate
import java.time.YearMonth

class BillingEvidenceCodecTest{
    private val stream="a".repeat(32);private val account="b".repeat(32);private val source="c".repeat(32)
    private val stamp=1_800_000_000_000L
    private val start=LocalDate.of(2026,11,28);private val end=start.plusDays(30)
    private val period=BillingChange.Period(0,account,source,YearMonth.of(2026,12),start,end,1,null,null,
        BillingScenarioClass.PROTECTED,"test-catalog")
    private fun snapshot():JSONObject{
        val b=JSONObject().put("accountEpoch",account).put("sourceEpoch",source).put("confirmedAt",stamp).put("rev",1)
        val p=JSONObject().put("change",BillingEvidenceCodec.encodeChange(period)).put("confirmedAt",stamp).put("rev",2).put("usable",true)
        return JSONObject().put("ok",true).put("schema",1).put("streamId",stream).put("rev",2)
            .put("meters",JSONArray().put(JSONObject().put("meter",0).put("binding",b).put("period",p).put("months",JSONArray()))
                .put(JSONObject().put("meter",1).put("binding",JSONObject.NULL).put("period",JSONObject.NULL).put("months",JSONArray())))
    }
    @Test fun strictRoundTripDoesNotInferUnknownSupply(){
        val j=BillingEvidenceCodec.encodeChange(period)
        assertTrue(j.isNull("sanctionedLoadHundredthsKw"));assertTrue(j.isNull("singlePhase"))
        assertEquals(period,BillingEvidenceCodec.decodeChange(j))
        val s=BillingEvidenceCodec.read(snapshot(),stream)
        assertEquals(period,s.meters[0].period!!.change)
        assertNull(s.meters[1].binding)
    }
    @Test fun malformedDatesBooleansAndSecretFieldsAreRejected(){
        val good=BillingEvidenceCodec.encodeChange(period)
        for(bad in listOf(JSONObject(good.toString()).put("meter","0"),
            JSONObject(good.toString()).put("normalMonthlyTreatmentConfirmed",false),
            JSONObject(good.toString()).put("reading","2026-12-32"),
            JSONObject(good.toString()).put("a1NonTouPostpaidConfirmed","true"),
            JSONObject(good.toString()).put("consumerId","synthetic"),
            JSONObject(good.toString()).put("singlePhase",1)))
            assertTrue(runCatching{BillingEvidenceCodec.decodeChange(bad)}.isFailure)
    }
    @Test fun scopeAndCurrentAccountAndRevisionCannotBeMixed(){
        assertTrue(runCatching{BillingEvidenceCodec.read(snapshot(),"f".repeat(32))}.isFailure)
        val j=snapshot()
        j.getJSONArray("meters").getJSONObject(0).getJSONObject("period").getJSONObject("change")
            .put("accountEpoch","d".repeat(32))
        assertTrue(runCatching{BillingEvidenceCodec.read(j)}.isFailure)
        val bad=snapshot()
        bad.getJSONArray("meters").getJSONObject(0).getJSONObject("period").put("rev",1)
        assertTrue(runCatching{BillingEvidenceCodec.read(bad)}.isFailure)
    }
    @Test fun ackMustMatchTheExpectedRevisionAndStableOperation(){
        val bind=BillingChange.Bind(0,account,source)
        val req=BillingEvidenceCodec.request(stream,4,1,"billing-op-01",bind)
        assertEquals(bind,BillingEvidenceCodec.decodeChange(req.getJSONObject("change")))
        val a=JSONObject().put("ok",true).put("rev",2).put("duplicate",true)
        assertEquals(BillingWriteAck(2,true),BillingEvidenceCodec.ack(a,1))
        assertTrue(runCatching{BillingEvidenceCodec.ack(a,0)}.isFailure)
    }

    // ---- CP1-07
    @Test fun accountIdentityChangesRoundTripAndRejectMalformedDigests(){
        val digest="1".repeat(64)
        for(c in listOf<BillingChange>(BillingChange.Bind(0,account,source,digest),BillingChange.Identify(1,account,digest),
                BillingChange.Replace(0,"e".repeat(32),account,source,digest),BillingChange.Bind(0,account,source)))
            assertEquals(c,BillingEvidenceCodec.decodeChange(BillingEvidenceCodec.encodeChange(c)))
        assertTrue(runCatching{BillingEvidenceCodec.encodeChange(BillingChange.Identify(0,account,"x"))}.isFailure)
        val bad=BillingEvidenceCodec.encodeChange(BillingChange.Identify(0,account,digest)).put("accountDigest","Z".repeat(64))
        assertTrue(runCatching{BillingEvidenceCodec.decodeChange(bad)}.isFailure)
        val extra=BillingEvidenceCodec.encodeChange(BillingChange.Identify(0,account,digest)).put("sourceEpoch",source)
        assertTrue("exact keys only",runCatching{BillingEvidenceCodec.decodeChange(extra)}.isFailure)
    }

    @Test fun theAccountDigestIsStableSaltedAndNeverTheIdentifiers(){
        val key=BillIdentity.key(mapOf(BillIdentity.CONSUMER to "1234567890",BillIdentity.REFERENCE to "12345678901234",BillIdentity.SERIAL to "AB 123456"))!!
        val d=BillAccountDigest.of(stream,key)!!
        assertTrue(BillAccountDigest.valid(d))
        assertEquals("the same on every phone",d,BillAccountDigest.of(stream,key))
        assertNotEquals("salted per installation",d,BillAccountDigest.of("f".repeat(32),key))
        assertFalse(d.contains("1234567890"))
        val other=BillIdentity.key(mapOf(BillIdentity.CONSUMER to "1234567891",BillIdentity.REFERENCE to "12345678901234",BillIdentity.SERIAL to "AB 123456"))!!
        assertNotEquals(d,BillAccountDigest.of(stream,other))
        assertNull(BillAccountDigest.of("short",key))
    }
}
