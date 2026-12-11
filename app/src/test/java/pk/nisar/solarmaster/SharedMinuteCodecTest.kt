package pk.nisar.solarmaster

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class SharedMinuteCodecTest {
    private val minute=29_000_000L
    private val id="b".repeat(32)
    @Test fun nullAndMeasuredZeroRemainDistinct(){
        val row=SharedMinuteSample(minute,pvW=0.0,loadW=700.0,temps=listOf(39.0))
        val encoded=SharedMinuteCodec.encode(row)
        assertTrue(encoded.isNull("dischargeA"));assertEquals(0.0,encoded.getDouble("pvW"),0.0)
        assertEquals(row,SharedMinuteCodec.decode(JSONObject(encoded.toString())))
    }
    @Test fun invalidWireFieldsAndEmptyRowsAreRejected(){
        val good=SharedMinuteCodec.encode(SharedMinuteSample(minute,pvW=0.0))
        for(bad in listOf(JSONObject(good.toString()).put("pvW","0"),
            JSONObject(good.toString()).put("secret","synthetic"),
            JSONObject(good.toString()).apply{remove("battV")},
            JSONObject(good.toString()).put("battV",-1),
            JSONObject(good.toString()).put("temps",JSONArray().put("40"))))
            assertTrue(runCatching{SharedMinuteCodec.decode(bad)}.isFailure)
        assertTrue(runCatching{SharedMinuteCodec.encode(SharedMinuteSample(minute))}.isFailure)
    }
    @Test fun revisionAndStreamCannotBeCoercedOrSkipped(){
        val r=JSONObject().put("rev",1).put("by","phone-master").put("generation",1)
            .put("receivedAt",minute*60000).put("sample",SharedMinuteCodec.encode(SharedMinuteSample(minute,pvW=0.0)))
        val j=JSONObject().put("ok",true).put("schema",1).put("streamId",id)
            .put("rev",1).put("upTo",1).put("more",false).put("rows",JSONArray().put(r))
        assertEquals(1L,SharedMinuteCodec.page(j,id,0,1).upTo)
        assertTrue(runCatching{SharedMinuteCodec.page(j,"a".repeat(32),0,1)}.isFailure)
        assertTrue(runCatching{SharedMinuteCodec.page(JSONObject(j.toString()).put("upTo","1"),id,0,1)}.isFailure)
        assertTrue(runCatching{SharedMinuteCodec.page(JSONObject(j.toString()).put("more",true),id,0,1)}.isFailure)
    }
    @Test fun rawDiagnosticFallbacksDoNotBecomeHistoricalMeasurements(){
        val zone=java.time.ZoneId.of("Asia/Karachi")
        val at=VendorObservation.timestampMs("12:00 9-Dec-26",zone)!!
        val s=pk.nisar.solarmaster.data.Status(0.0,0.0,0.0,0.0,0.0,0.0,0.0,0.0,0.0,0.0,
            0.0,0.0,0.0,600.0,0.0,0.0,0.0,24.0,0.0,0.0,0.0,0.0,0.0,
            "","","","12:00 9-Dec-26",0,at+30_000,false,emptyList(),
            observedBattV=24.0,observedLoadW=600.0,observedPvW=0.0,
            alertMissing=listOf("AC_Volt","AC_Freq","Output_Volt","Output_Load_VA","Output_Load_P","PV_Volt","Dev_Error","In_Mode"))
        val row=SharedMinuteCodec.fromStatus(s,zone)!!
        assertEquals(0.0,row.pvW!!,0.0);assertEquals(600.0,row.loadW!!,0.0)
        assertNull(row.acV);assertNull(row.acHz);assertNull(row.outV);assertNull(row.loadVA)
        assertNull(row.loadPct);assertNull(row.pvV);assertNull(row.faultCode);assertNull(row.mode)
        assertNull(SharedMinuteCodec.fromStatus(s.copy(fetchedAt=at-1),zone))
        assertNull(SharedMinuteCodec.fromStatus(s.copy(updateAgeMin=5),zone))
    }

    @Test fun batchesAndAcknowledgementsRequireExactCounts(){
        val a=SharedMinuteSample(minute,pvW=0.0)
        assertTrue(runCatching{SharedMinuteCodec.batch(id,1,listOf(a,a))}.isFailure)
        assertTrue(runCatching{SharedMinuteCodec.batch(id,1,List(61){a.copy(minute=minute+it)})}.isFailure)
        val j=JSONObject().put("ok",true).put("streamId",id).put("accepted",1).put("duplicates",1).put("rev",2)
        assertEquals(1,SharedMinuteCodec.ack(j,id,2).duplicates)
        assertTrue(runCatching{SharedMinuteCodec.ack(j,id,3)}.isFailure)
    }
}
