package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** Uncalibrated planning reference only. No site coordinates, battery state,
 * actual harvest or command parameters cross this wire contract. */
data class SharedSolarDay(val date:LocalDate,val referenceKwh:Double?,val minC:Double?,val maxC:Double?,
    val rainMm:Double?,val windKmh:Double?,val sunshineHours:Double?,val code:Int?)
data class SharedSolarOutlook(val issuedAt:Long,val weatherAt:Long,val days:List<SharedSolarDay>)
data class SharedSolarEnvelope(val by:String,val generation:Long,val receivedAt:Long,val ageMs:Long,
    val weatherAgeMs:Long,val outlook:SharedSolarOutlook)
data class SharedSolarRead(val snapshot:SharedSolarEnvelope?)

object SharedSolarCodec{
    const val HOLD_MS=120_000L
    private val dayKeys=setOf("date","referenceKwh","minC","maxC","rainMm","windKmh","sunshineHours","code")
    private fun exact(j:JSONObject,keys:Set<String>){require(j.keys().asSequence().toSet()==keys)}
    private fun long(j:JSONObject,k:String,lo:Long,hi:Long):Long{
        val v=j.get(k);require(v is Number && v.toDouble().isFinite() && v.toDouble()==v.toLong().toDouble())
        return v.toLong().also{require(it in lo..hi)}
    }
    private fun number(j:JSONObject,k:String,lo:Double,hi:Double):Double?=
        if(j.isNull(k))null else (j.get(k) as? Number ?:error("Invalid forecast field")).toDouble().also{
            require(it.isFinite() && it in lo..hi)
        }
    fun decode(j:JSONObject):SharedSolarOutlook{
        exact(j,setOf("schema","issuedAt","weatherAt","days"))
        require(long(j,"schema",1,1)==1L)
        val issued=long(j,"issuedAt",1,4_000_000_000_000L)
        val weather=long(j,"weatherAt",1,issued)
        require(WeatherPolicy.fresh(weather,issued))
        val a=j.getJSONArray("days");require(a.length()==6)
        val dates=WeatherPolicy.dates(MeterAccounting.date(issued))
        val days=(0 until a.length()).map{i->
            val d=a.getJSONObject(i);exact(d,dayKeys)
            require(d.get("date")==dates[i].toString())
            val min=number(d,"minC",-80.0,65.0);val max=number(d,"maxC",-80.0,65.0)
            require(min==null || max==null || min<=max)
            SharedSolarDay(dates[i],number(d,"referenceKwh",0.0,1500.0),min,max,
                number(d,"rainMm",0.0,2000.0),number(d,"windKmh",0.0,500.0),
                number(d,"sunshineHours",0.0,24.0),if(d.isNull("code"))null else long(d,"code",0,99).toInt())
        }
        return SharedSolarOutlook(issued,weather,days)
    }
    fun encode(o:SharedSolarOutlook):JSONObject{
        val j=JSONObject().put("schema",1).put("issuedAt",o.issuedAt).put("weatherAt",o.weatherAt)
            .put("days",JSONArray(o.days.map{d->
                JSONObject().put("date",d.date.toString()).put("referenceKwh",d.referenceKwh ?:JSONObject.NULL)
                    .put("minC",d.minC ?:JSONObject.NULL).put("maxC",d.maxC ?:JSONObject.NULL)
                    .put("rainMm",d.rainMm ?:JSONObject.NULL).put("windKmh",d.windKmh ?:JSONObject.NULL)
                    .put("sunshineHours",d.sunshineHours ?:JSONObject.NULL).put("code",d.code ?:JSONObject.NULL)
            }))
        decode(j)
        return j
    }
    fun read(j:JSONObject):SharedSolarRead{
        exact(j,setOf("ok","snapshot"));require(j.get("ok")==true)
        if(j.isNull("snapshot"))return SharedSolarRead(null)
        val s=j.getJSONObject("snapshot")
        exact(s,setOf("by","generation","receivedAt","ageMs","weatherAgeMs","outlook"))
        val by=s.get("by") as? String ?:error("Invalid publisher")
        require(by.matches(Regex("[A-Za-z0-9_-]{8,64}")))
        val o=decode(s.getJSONObject("outlook"))
        val at=long(s,"receivedAt",o.issuedAt,4_000_000_000_000L)
        require(at-o.issuedAt<=HOLD_MS && MeterAccounting.date(at)==MeterAccounting.date(o.issuedAt))
        val age=long(s,"ageMs",0,HOLD_MS-1)
        val weatherAge=long(s,"weatherAgeMs",0,WeatherPolicy.FRESH_AGE_MS)
        require(weatherAge>=at-o.weatherAt+age)
        return SharedSolarRead(SharedSolarEnvelope(by,long(s,"generation",1,9_007_199_254_740_991L),at,age,weatherAge,o))
    }
    fun current(s:SharedSolarEnvelope,a:AuthorityState?,elapsed:Long,now:Long):SharedSolarOutlook?=
        s.outlook.takeIf{a!=null && a.state=="active" && a.controllerHealthy && a.controllerId==s.by &&
            a.generation==s.generation && elapsed in 0 until HOLD_MS &&
            s.ageMs+elapsed<HOLD_MS && s.weatherAgeMs+elapsed<=WeatherPolicy.FRESH_AGE_MS &&
            MeterAccounting.date(now)==MeterAccounting.date(it.issuedAt)}

    /** Only the pre-existing reference calculation is published. The learned
     * fields cannot be transferred until equipment-scoped training is proven. */
    fun fromPredictions(predictions:List<SolarPrediction>,weatherAt:Long,now:Long):SharedSolarOutlook?=runCatching{
        require(WeatherPolicy.fresh(weatherAt,now))
        fun bounded(v:Double?,lo:Double,hi:Double)=v?.takeIf{it.isFinite() && it in lo..hi}
        val rows=predictions.map{p->
            val w=p.weather
            require(w.date==p.date)
            val min=bounded(w.minC,-80.0,65.0);val max=bounded(w.maxC,-80.0,65.0)
            SharedSolarDay(p.date,bounded(p.referenceKwh,0.0,1500.0),
                min.takeIf{min==null || max==null || min<=max},max.takeIf{min==null || max==null || min<=max},
                bounded(w.rainMm,0.0,2000.0),bounded(w.windKmh,0.0,500.0),bounded(w.sunshineHours,0.0,24.0),
                w.code?.takeIf{it in 0..99})
        }
        decode(encode(SharedSolarOutlook(now,weatherAt,rows)))
    }.getOrNull()
}
