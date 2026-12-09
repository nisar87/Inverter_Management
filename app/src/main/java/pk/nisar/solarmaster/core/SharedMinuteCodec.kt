package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.data.Status
import java.time.ZoneId

/** Nullable fields mean unobserved. This is measured inverter evidence, never
 * whole-house meter usage or a synthetic forecast. */
data class SharedMinuteSample(
    val minute:Long,val acV:Double?=null,val acHz:Double?=null,val outV:Double?=null,
    val loadVA:Double?=null,val loadW:Double?=null,val loadPct:Double?=null,
    val battV:Double?=null,val chargeA:Double?=null,val dischargeA:Double?=null,
    val reportedSoc:Double?=null,val pvV:Double?=null,val pvW:Double?=null,
    val temps:List<Double>?=null,val mode:String?=null,val faultCode:String?=null
)
data class SharedMinuteRecord(val rev:Long,val by:String,val generation:Long,val receivedAt:Long,val sample:SharedMinuteSample)
data class SharedMinutePage(val streamId:String,val rev:Long,val upTo:Long,val more:Boolean,val rows:List<SharedMinuteRecord>)
data class SharedMinuteAck(val streamId:String,val accepted:Int,val duplicates:Int,val rev:Long)

object SharedMinuteCodec {
    const val MAX_BATCH=60
    const val MAX_PAGE=120
    private val stream=Regex("[0-9a-f]{32}")
    private val device=Regex("[A-Za-z0-9_-]{8,64}")
    private val ranges=linkedMapOf(
        "acV" to (0.0..5000.0),"acHz" to (0.0..200.0),"outV" to (0.0..5000.0),
        "loadVA" to (0.0..150000.0),"loadW" to (0.0..150000.0),"loadPct" to (0.0..100.0),
        "battV" to (0.000001..500.0),"chargeA" to (0.0..500.0),"dischargeA" to (0.0..500.0),
        "reportedSoc" to (0.0..100.0),"pvV" to (0.0..5000.0),"pvW" to (0.0..150000.0))
    private val keys=ranges.keys+setOf("minute","temps","mode","faultCode")
    fun streamValid(s:String)=stream.matches(s)
    private fun exact(j:JSONObject,keys:Set<String>){require(j.keys().asSequence().toSet()==keys)}
    private fun long(j:JSONObject,k:String,min:Long,max:Long):Long{
        val v=j.get(k);require(v is Number && v.toDouble().isFinite() && v.toDouble()==v.toLong().toDouble())
        return v.toLong().also{require(it in min..max)}
    }
    private fun text(j:JSONObject,k:String):String?{
        require(j.has(k))
        if(j.isNull(k))return null
        return (j.get(k) as? String ?:error("Invalid text")).also{
            require(it.length<=100 && it.none{c->c.isISOControl()})
        }
    }
    fun decode(j:JSONObject):SharedMinuteSample{
        exact(j,keys)
        val minute=long(j,"minute",1,66_666_666)
        val values=ranges.mapValues{(k,r)->
            if(j.isNull(k))null else (j.get(k) as? Number ?:error("Invalid measurement")).toDouble()
                .also{require(it.isFinite() && it in r)}
        }
        val temps=if(j.isNull("temps"))null else j.getJSONArray("temps").let{a->
            require(a.length() in 1..8)
            (0 until a.length()).map{i->
                (a.get(i) as? Number ?:error("Invalid temperature")).toDouble()
                    .also{require(it.isFinite() && it in -40.0..125.0)}
            }
        }
        require(values.values.any{it!=null} || temps!=null)
        fun v(k:String)=values[k]
        return SharedMinuteSample(minute,v("acV"),v("acHz"),v("outV"),v("loadVA"),v("loadW"),v("loadPct"),
            v("battV"),v("chargeA"),v("dischargeA"),v("reportedSoc"),v("pvV"),v("pvW"),temps,text(j,"mode"),text(j,"faultCode"))
    }
    fun encode(s:SharedMinuteSample):JSONObject{
        val values=listOf(s.acV,s.acHz,s.outV,s.loadVA,s.loadW,s.loadPct,s.battV,s.chargeA,s.dischargeA,s.reportedSoc,s.pvV,s.pvW)
        val j=JSONObject().put("minute",s.minute)
        ranges.keys.zip(values).forEach{(k,v)->j.put(k,v ?:JSONObject.NULL)}
        j.put("temps",s.temps?.let{JSONArray(it)} ?:JSONObject.NULL)
        j.put("mode",s.mode ?:JSONObject.NULL);j.put("faultCode",s.faultCode ?:JSONObject.NULL)
        decode(j) // validate outgoing data with the same rules
        return j
    }

    /** Only newly observed eligible source minutes. No legacy scalar fallback,
     * no upload of old imported history, and no guessed fault or temperature. */
    fun fromStatus(s:Status,zone:ZoneId):SharedMinuteSample?=runCatching{
        val at=VendorObservation.timestampMs(s.lastUpdate,zone) ?:return null
        require(at>0 && at<=s.fetchedAt && s.fetchedAt-at<300_000L && !s.stale)
        fun raw(k:String,v:Double):Double?=v.takeIf{s.alertMissing?.let{k !in it}==true}
        fun txt(k:String,v:String):String?=v.takeIf{s.alertMissing?.let{k !in it}==true}
        val row=SharedMinuteSample(at/60_000L,
            if(s.acKnown)raw("AC_Volt",s.acVolt)else null,raw("AC_Freq",s.acFreq),raw("Output_Volt",s.outVolt),
            raw("Output_Load_VA",s.loadVA),s.observedLoadW,raw("Output_Load_P",s.loadPct),
            s.observedBattV,s.observedChargeA,s.observedDischargeA,s.observedSoc,
            raw("PV_Volt",s.pvVolt),s.observedPvW,s.observedTempsC.takeIf{it.isNotEmpty()},
            txt("In_Mode",s.mode),txt("Dev_Error",s.error))
        decode(encode(row))
    }.getOrNull()

    fun page(j:JSONObject,expectedStream:String?,after:Long,limit:Int):SharedMinutePage{
        exact(j,setOf("ok","schema","streamId","rev","upTo","more","rows"))
        require(j.get("ok")==true && long(j,"schema",1,1)==1L && after>=0 && limit in 1..MAX_PAGE)
        val id=j.get("streamId") as? String ?:error("Missing stream")
        require(streamValid(id) && (expectedStream==null || expectedStream==id))
        val rev=long(j,"rev",0,200_000);val up=long(j,"upTo",after,rev)
        val more=j.get("more") as? Boolean ?:error("Invalid continuation")
        val a=j.getJSONArray("rows")
        require(a.length()<=limit && up-after==a.length().toLong() && more==(up<rev) && (!more || a.length()>0))
        val rows=(0 until a.length()).map{i->
            val r=a.getJSONObject(i)
            exact(r,setOf("rev","by","generation","receivedAt","sample"))
            val n=long(r,"rev",after+i+1,after+i+1)
            val by=r.get("by") as? String ?:error("Invalid recorder")
            require(device.matches(by))
            val received=long(r,"receivedAt",1,4_000_000_000_000L)
            val s=decode(r.getJSONObject("sample"))
            require(s.minute<=received/60_000L)
            SharedMinuteRecord(n,by,long(r,"generation",1,9_007_199_254_740_991L),received,s)
        }
        require(rows.map{it.sample.minute}.distinct().size==rows.size)
        return SharedMinutePage(id,rev,up,more,rows)
    }
    fun batch(streamId:String,generation:Long,rows:List<SharedMinuteSample>):JSONObject{
        require(streamValid(streamId) && generation in 1..9_007_199_254_740_991L &&
            rows.size in 1..MAX_BATCH && rows.zipWithNext().all{(a,b)->a.minute<b.minute})
        return JSONObject().put("streamId",streamId).put("generation",generation)
            .put("samples",JSONArray(rows.map(::encode)))
    }
    fun ack(j:JSONObject,streamId:String,count:Int):SharedMinuteAck{
        exact(j,setOf("ok","streamId","accepted","duplicates","rev"))
        require(j.get("ok")==true && j.get("streamId")==streamId && count in 1..MAX_BATCH)
        val added=long(j,"accepted",0,count.toLong()).toInt()
        val duplicates=long(j,"duplicates",0,count.toLong()).toInt()
        require(added+duplicates==count)
        return SharedMinuteAck(streamId,added,duplicates,long(j,"rev",count.toLong(),200_000))
    }
}
