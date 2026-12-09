package pk.nisar.solarmaster.data

import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

/** A bounded source/configuration-bound local issuance ledger, stored in one preference.
 * The current grid forecast reader already has qualified actual days. No new query,
 * network, control use or shared-write path. Shared durable issuance remains an integration gate. */
internal object GridForecastAuditRepository {
    private const val PREF="grid_forecast_issued_v1"
    private fun identity(site:SolarSite,source:String,epoch:Long,configuration:String)=
        ProductAnalysis.fingerprint(listOf(WeatherRepository.key(site),source,epoch,configuration,
            Store.s("weather_training_from","")).joinToString("|"))

    private fun readBand(a:JSONArray)=GridUseBand(a.getDouble(0),a.getDouble(1),a.getDouble(2))
    private fun band(b:GridUseBand)=JSONArray().put(b.lowKwh).put(b.typicalKwh).put(b.highKwh)
    private fun decode(raw:String,key:String):List<IssuedGridForecast>{
        if(raw.isBlank())return emptyList()
        require(raw.length<=300_000)
        val o=JSONObject(raw)
        require(o.getInt("version")==1)
        if(o.getString("identity")!=key)return emptyList()
        val rows=o.getJSONArray("rows")
        require(rows.length()<=GridForecastAudit.MAX_RECORDS)
        return (0 until rows.length()).map{i->
            val a=rows.getJSONArray(i)
            IssuedGridForecast(LocalDate.parse(a.getString(0)),a.getLong(1),a.getInt(2),
                readBand(a.getJSONArray(3)),if(a.isNull(4))null else readBand(a.getJSONArray(4)),
                if(a.isNull(5))null else a.getLong(5))
        }.also{
            require(it.all(GridForecastAudit::valid) && it.map{r->r.date to r.lead}.distinct().size==it.size)
        }
    }
    private fun encode(key:String,rows:List<IssuedGridForecast>):String{
        val a=JSONArray()
        rows.forEach{r->
            a.put(JSONArray().put(r.date.toString()).put(r.issuedAt).put(r.lead).put(band(r.baseline))
                .put(r.weather?.let(::band) ?:JSONObject.NULL).put(r.weatherAt ?:JSONObject.NULL))
        }
        return JSONObject().put("version",1).put("identity",key).put("rows",a).toString()
    }
    @Synchronized fun clear(){if(Store.ready)Store.quiet(PREF,"")}
    @Synchronized fun update(site:SolarSite,source:String,epoch:Long,configuration:String,
        forecast:GridUseForecast?,actual:List<GridUseDay>,issuedAt:Long,weatherAt:Long?):GridAuditSummary?{
        fun allowed()=ProductAnalysis.allowed() && WeatherRepository.site()==site &&
            Store.tuyaId.isNotBlank() && ProductAnalysis.fingerprint(Store.tuyaId)==source &&
            Store.loadGeneration()==configuration && epoch in 1..issuedAt
        if(!allowed())return null
        val key=identity(site,source,epoch,configuration)
        val existing=decode(Store.s(PREF,""),key)
        if(existing.any{it.issuedAt>issuedAt})return null
        val records=GridForecastAudit.record(existing,forecast,issuedAt,weatherAt)
        val summary=GridForecastAudit.score(records,actual,MeterAccounting.date(issuedAt))
        if(!allowed() || identity(site,source,epoch,configuration)!=key)return null
        if(records!=existing)Store.quiet(PREF,encode(key,records))
        return summary
    }
}
