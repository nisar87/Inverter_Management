package pk.nisar.solarmaster.data

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.core.*

data class SunsetAuditSnapshot(val identity:String,val generatedAt:Long,val evidence:SunsetPathAudit)

/** Local first-issued current-path ledger; no shared write or extra data request.
 * BatteryRepository supplies verified v3 samples from its existing history query.
 * No reported SOC is used as a validation target. */
internal object SunsetPathAuditRepository {
    private const val PREF="sunset_path_issued_v1"
    private const val CACHE_MS=10*60_000L
    private data class Cache(val identity:String,val mono:Long,val snapshot:SunsetAuditSnapshot)
    private var cache:Cache?=null
    private fun identity(p:SystemProfile,site:SolarSite)=ProductAnalysis.fingerprint(listOf(
        BatteryRepository.profileKey(p),p.reservePct,p.bankV,p.capAh,WeatherRepository.key(site),
        Store.s("weather_training_from",""),Store.loadGeneration()).joinToString("|"))
    fun current(s:SunsetAuditSnapshot?,p:SystemProfile,now:Long):SunsetPathAudit?{
        if(s==null || !ProductAnalysis.allowed() || !p.isFlooded || now-s.generatedAt !in 0..15*60_000L)return null
        val site=WeatherRepository.site() ?:return null
        return s.evidence.takeIf{s.identity==identity(p,site)}
    }
    private fun band(a:JSONArray)=ThroughputBand(a.getDouble(0),a.getDouble(1),a.getDouble(2))
    private fun json(b:ThroughputBand)=JSONArray().put(b.lowAh).put(b.typicalAh).put(b.highAh)
    private fun decode(raw:String,key:String):List<IssuedSunsetPath>{
        if(raw.isBlank())return emptyList()
        require(raw.length<=100_000)
        val obj=JSONObject(raw)
        require(obj.getInt("version")==1)
        if(obj.getString("identity")!=key)return emptyList()
        val rows=obj.getJSONArray("rows")
        require(rows.length()<=SunsetPathAccuracy.MAX_RECORDS)
        return (0 until rows.length()).map{i->
            val a=rows.getJSONArray(i)
            IssuedSunsetPath(a.getLong(0),a.getLong(1),a.getLong(2),SunsetLead.valueOf(a.getString(3)),
                band(a.getJSONArray(4)),band(a.getJSONArray(5)),a.getInt(6))
        }.also{require(it.all(SunsetPathAccuracy::valid))}
    }
    private fun encode(key:String,rows:List<IssuedSunsetPath>):String{
        val a=JSONArray()
        rows.forEach{r->a.put(JSONArray().put(r.issuedAt).put(r.fromMinute).put(r.toMinute)
            .put(r.lead.name).put(json(r.charge)).put(json(r.discharge)).put(r.analogCount))}
        return JSONObject().put("version",1).put("identity",key).put("rows",a).toString()
    }
    @Synchronized fun clear(){if(Store.ready)Store.quiet(PREF,"");cache=null}
    @Synchronized fun update(p:SystemProfile,outlook:SunsetSnapshot?,verified:List<BatteryMinute>,now:Long):SunsetAuditSnapshot?{
        if(!ProductAnalysis.allowed() || !p.isFlooded || p.bankV !in 6.0..120.0 ||
            !BatteryIntelligence.validCapacity(p.capAh)){cache=null;return null}
        val site=WeatherRepository.site() ?:return null
        val key=identity(p,site)
        val mono=SystemClock.elapsedRealtime()
        val weather=WeatherRepository.state.value
        // A cached outlook must never create a new issuance with an invented time.
        val newlyIssued=outlook?.takeIf{it.generatedAt==now &&
            WeatherPolicy.fresh(weather.fetchedAt,now) && weather.siteKey==WeatherRepository.key(site)}?.readiness
        if(newlyIssued==null)cache?.let{
            if(it.identity==key && mono-it.mono in 0 until CACHE_MS &&
                now-it.snapshot.generatedAt in 0 until CACHE_MS)return it.snapshot
        }
        val existing=decode(Store.s(PREF,""),key)
        if(existing.any{it.issuedAt>now})return null
        val records=SunsetPathAccuracy.record(existing,newlyIssued,now)
        val summary=SunsetPathAccuracy.score(records,verified,p.bankV,now/60_000L)
        if(!ProductAnalysis.allowed() || WeatherRepository.site()!=site ||
            identity(SystemProfile.current(),site)!=key){cache=null;return null}
        if(records!=existing)Store.quiet(PREF,encode(key,records))
        val result=SunsetAuditSnapshot(key,now,summary)
        cache=Cache(key,mono,result)
        return result
    }
}
