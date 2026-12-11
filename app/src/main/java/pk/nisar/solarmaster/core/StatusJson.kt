package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.data.Status

/**
 * The master phone's full inverter reading as a flat set of numbers, so another phone can show live values without holding
 * any inverter key. Missing readings stay missing (never zero), and the age is carried forward so a phone cannot make an old
 * reading look fresh.
 */
object StatusJson {
    fun toJson(s: Status): JSONObject = JSONObject().apply {
        put("acVolt", s.acVolt); put("acFreq", s.acFreq); put("acWatt", s.acWatt); put("acAmp", s.acAmp)
        put("outVolt", s.outVolt); put("outFreq", s.outFreq)
        put("pvVolt", s.pvVolt); put("pvWatt", s.pvWatt); put("pvAmp", s.pvAmp); put("pvEff", s.pvEff)
        put("temp1", s.temp1); put("temp2", s.temp2); put("fan", s.fan)
        put("loadW", s.loadW); put("loadVA", s.loadVA); put("loadPct", s.loadPct); put("loadA", s.loadA)
        put("battVolt", s.battVolt); put("battPct", s.battPct)
        put("chgA", s.chgA); put("chgW", s.chgW); put("disA", s.disA); put("disW", s.disW)
        put("mode", s.mode.take(100)); put("error", s.error.take(100)); put("chargeMode", s.chargeMode.take(100)); put("lastUpdate", s.lastUpdate.take(100))
        put("updateAgeMin", s.updateAgeMin); put("fetchedAt", s.fetchedAt); put("acKnown", s.acKnown)
        put("missing", JSONArray(s.missing))
        s.alertMissing?.let { put("alertMissing",JSONArray(it)) }
        s.observedChargeA?.let { put("oChgA", it) }; s.observedDischargeA?.let { put("oDisA", it) }; s.observedBattV?.let { put("oBattV", it) }
        s.observedSoc?.let { put("oSoc", it) }; s.observedPvW?.let { put("oPvW", it) }; s.observedLoadW?.let { put("oLoadW", it) }; s.observedAcW?.let { put("oAcW", it) }
        put("oTemps", JSONArray(s.observedTempsC))
    }

    private fun JSONObject.number(k:String,lo:Double,hi:Double):Double{
        val v=get(k) as? Number ?:error("Invalid numeric field $k")
        return v.toDouble().also{require(it.isFinite() && it in lo..hi)}
    }
    private fun JSONObject.optional(k:String,lo:Double,hi:Double):Double? =
        if(!has(k) || isNull(k))null else number(k,lo,hi)
    private fun JSONObject.integer(k:String,lo:Long,hi:Long):Long{
        val v=get(k)
        require(v is Number && v.toDouble().isFinite() && v.toDouble()==v.toLong().toDouble())
        return v.toLong().also{require(it in lo..hi)}
    }
    private fun JSONObject.strings(k:String,max:Int):List<String>{
        val a=getJSONArray(k);require(a.length()<=max)
        return (0 until a.length()).map{(a.get(it) as? String ?:error("Invalid field list")).also{v->
            require(v.isNotBlank() && v.length<=100)
        }}.also{require(it.distinct().size==it.size)}
    }
    private fun JSONObject.text(k:String):String=(get(k) as? String ?:error("Invalid text field $k"))
        .also{require(it.length<=100)}
    private fun JSONObject.bool(k:String):Boolean=get(k) as? Boolean ?:error("Invalid boolean $k")

    /** No absent or malformed scalar silently becomes a measured zero.
     * Compatibility scalars remain distinct from nullable measured evidence. */
    fun fromJson(j:JSONObject,masterAtMs:Long,nowMs:Long):Status{
        require(masterAtMs>0 && nowMs>0)
        val base=j.integer("updateAgeMin",-1,100_000_000)
        val extra=if(nowMs<masterAtMs)null else (nowMs-masterAtMs)/60_000L
        val missing=j.strings("missing",16)
        val alertMissing=if(j.has("alertMissing") && !j.isNull("alertMissing"))j.strings("alertMissing",32) else null
        val temps=j.getJSONArray("oTemps").let{a->
            require(a.length()<=8)
            (0 until a.length()).map{i->
                (a.get(i) as? Number ?:error("Invalid temperature")).toDouble()
                    .also{require(it.isFinite() && it in -40.0..125.0)}
            }
        }
        fun n(k:String,hi:Double=150000.0,lo:Double=0.0)=j.number(k,lo,hi)
        fun o(k:String,hi:Double=150000.0,lo:Double=0.0)=j.optional(k,lo,hi)
        j.integer("fetchedAt",1,4_000_000_000_000L)
        return Status(
            n("acVolt",5000.0),n("acFreq",200.0),n("acWatt"),n("acAmp",500.0),
            n("outVolt",5000.0),n("outFreq",200.0),
            n("pvVolt",5000.0),n("pvWatt"),n("pvAmp",500.0),n("pvEff",100.0),
            n("temp1",125.0,-40.0),n("temp2",125.0,-40.0),n("fan",100.0),
            n("loadW"),n("loadVA"),n("loadPct",100.0),n("loadA",500.0),
            n("battVolt",500.0),n("battPct",100.0),n("chgA",500.0),n("chgW"),
            n("disA",500.0),n("disW"),j.text("mode"),j.text("error"),j.text("chargeMode"),j.text("lastUpdate"),
            if(base<0 || extra==null)-1 else base+extra,masterAtMs,j.bool("acKnown"),missing,
            o("oChgA",500.0),o("oDisA",500.0),o("oBattV",500.0,0.000001),o("oSoc",100.0),
            o("oPvW"),o("oLoadW"),temps,o("oAcW"),alertMissing)
    }

    /** Temporary bridge for old display code that cannot show partial evidence. */
    fun legacyDisplayEligible(s:Status):Boolean =
        !s.stale && s.acKnown && s.missing.isEmpty() && s.alertMissing?.isEmpty()==true &&
            s.observedPvW==s.pvWatt && s.observedLoadW==s.loadW &&
            s.observedBattV==s.battVolt && s.observedSoc==s.battPct &&
            s.observedAcW==s.acWatt && s.observedChargeA==s.chgA &&
            s.observedDischargeA==s.disA && s.observedTempsC.isNotEmpty()

    /** The whole snapshot the host accepts: headline numbers plus the status. Never contains a key, credential or identifier of this phone. */
    fun snapshot(s: Status, atMs: Long, breaker: JSONObject? = null): JSONObject =
        JSONObject().put("atMs",atMs).put("status",toJson(s)).apply{
            s.observedPvW?.let{put("pvW",it)};s.observedLoadW?.let{put("loadW",it)}
            s.observedBattV?.let{put("battV",it)}
            if(s.observedChargeA!=null && s.observedDischargeA!=null)
                put("battA",s.observedChargeA-s.observedDischargeA)
            breaker?.let{put("breaker",it)}
        }

    /** What the master's own breaker reading says, for phones that cannot reach the breaker. [closed] null = unknown. */
    fun breakerJson(closed: Boolean?, fresh: Boolean, readAtMs: Long, watts: Double? = null): JSONObject = JSONObject().put("fresh", fresh).put("readAtMs", readAtMs)
        .apply { closed?.let { put("closed", it) }; watts?.let { put("watts", it) } }
}
