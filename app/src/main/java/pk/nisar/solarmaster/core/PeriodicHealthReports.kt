package pk.nisar.solarmaster.core

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import org.json.JSONArray
import org.json.JSONObject

enum class HealthReportKind { WEEKLY, MONTHLY }
data class HealthReportWindow(val kind:HealthReportKind,val from:LocalDate,val through:LocalDate){
    val key:String get()=kind.name+":"+from
    val days:Int get()=(ChronoUnit.DAYS.between(from,through)+1).toInt()
    val endsAt:Long get()=MeterAccounting.startOf(through.plusDays(1))
}
enum class ReportAttention { COVERAGE, HIGH_DEMAND, LOWER_SOLAR, LIMITED_COMPARISONS }
data class PeriodicHealthReport(val window:HealthReportWindow,val issuedAt:Long,val period:ReviewPeriod,
    val demandChecked:Int,val demandHigher:Int,val solarChecked:Int,val solarLower:Int,
    val solarThrough:LocalDate?){
    /** A coverage warning takes precedence over pattern cues. Never call an installation healthy. */
    val attention:List<ReportAttention> get()=buildList{
        if(period.solar.coveragePct<95.0 || period.output.coveragePct<95.0)add(ReportAttention.COVERAGE)
        if(demandHigher>=2)add(ReportAttention.HIGH_DEMAND)
        if(solarLower>=2)add(ReportAttention.LOWER_SOLAR)
        if(demandChecked<3 || solarChecked<3)add(ReportAttention.LIMITED_COMPARISONS)
    }
}
data class HealthReportLedger(val identity:String,val reports:List<PeriodicHealthReport>)

/** Calendar-aligned, immutable local digests. Generate only the latest ended week
 * (Monday–Sunday) and calendar month, after a 12-hour ingestion allowance.
 * The delay is a product policy, not proof that every reading has arrived.
 * Missed old periods are not fabricated or backdated. */
object PeriodicHealthReports {
    const val DELAY_MS=12L*3600_000
    const val MAX_REPORTS=10
    fun validWindow(w:HealthReportWindow):Boolean=when(w.kind){
        HealthReportKind.WEEKLY->w.from.dayOfWeek==DayOfWeek.MONDAY && w.through==w.from.plusDays(6)
        HealthReportKind.MONTHLY->w.from.dayOfMonth==1 && w.through==w.from.plusMonths(1).minusDays(1)
    }
    fun due(now:Long):List<HealthReportWindow>{
        if(now<=0)return emptyList()
        val today=MeterAccounting.date(now)
        val mon=today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val month=today.withDayOfMonth(1)
        return listOf(HealthReportWindow(HealthReportKind.WEEKLY,mon.minusDays(7),mon.minusDays(1)),
            HealthReportWindow(HealthReportKind.MONTHLY,month.minusMonths(1),month.minusDays(1)))
            .filter{now-it.endsAt>=DELAY_MS}
    }
    fun valid(r:PeriodicHealthReport):Boolean{
        val w=r.window
        if(!validWindow(w) || r.issuedAt<=0 || r.issuedAt-w.endsAt<DELAY_MS ||
            w !in due(r.issuedAt) || r.period.from!=w.from || r.period.through!=w.through)return false
        fun energy(v:ReviewEnergy):Boolean =
            v.expectedDays==w.days && v.expectedMinutes==w.days*1440 &&
                v.coveredMinutes in 0..v.expectedMinutes &&
                v.completeDays in 0..v.expectedDays &&
                v.completeDays*1440<=v.coveredMinutes &&
                v.coveredMinutes <= v.completeDays*1440+(v.expectedDays-v.completeDays)*1439 &&
                if(v.coveredMinutes==0) v.observedKwh==null else
                    v.observedKwh!=null && v.observedKwh in 0.0..v.coveredMinutes*150000.0/60_000
        if(!listOf(r.period.solar,r.period.output,r.period.charge,r.period.discharge).all(::energy) ||
            r.demandChecked !in 0..7 || r.demandHigher !in 0..r.demandChecked ||
            r.solarChecked !in 0..7 || r.solarLower !in 0..r.solarChecked)return false
        return if(r.solarThrough==null)r.solarChecked==0 else
            r.solarThrough in w.from.plusDays(6)..w.through && r.solarThrough>=w.through.minusDays(8)
    }
    fun create(window:HealthReportWindow,now:Long,raw:List<PerformanceDay>,weather:List<WeatherDay>,
        panelKw:Double,ratedW:Double,bankV:Double,eligibleFrom:LocalDate):PeriodicHealthReport?{
        if(window !in due(now))return null
        val asOf=window.through.plusDays(1)
        val period=InstallationReviewAnalysis.summarize(raw,window.from,window.through,asOf,
            panelKw,ratedW,bankV,eligibleFrom) ?:return null
        val review=InstallationReviewAnalysis.review(raw,weather,asOf,panelKw,ratedW,bankV,eligibleFrom) ?:return null
        // A solar comparison window must belong entirely to this report; do not attach
        // prior-month/previous-week deviations as current-period observations.
        val solarThrough=review.latestWeather?.takeIf{it in window.from.plusDays(6)..window.through &&
            it>=window.through.minusDays(8)}
        val report=PeriodicHealthReport(window,now,period,review.demand.checkedDays,review.demand.examples.size,
            if(solarThrough==null)0 else review.solar.checkedDays,
            if(solarThrough==null)0 else review.solar.examples.size,solarThrough)
        return report.takeIf(::valid)
    }
    fun append(old:List<PeriodicHealthReport>,report:PeriodicHealthReport):List<PeriodicHealthReport>{
        if(!valid(report) || old.any{!valid(it) || it.issuedAt>report.issuedAt} ||
            old.map{it.window.key}.distinct().size!=old.size || old.any{it.window.key==report.window.key})return old
        val next=old+report
        // Keep up to 7 weekly and 3 monthly digests, not an ever-growing log.
        return HealthReportKind.values().flatMap{kind->
            next.filter{it.window.kind==kind}.sortedBy{it.window.from}.takeLast(if(kind==HealthReportKind.WEEKLY)7 else 3)
        }.sortedWith(compareBy<PeriodicHealthReport>{it.issuedAt}.thenBy{it.window.kind.ordinal})
    }
}

/** A strict bounded portable payload with no keys, coordinates or vendor identifiers.
 * Damaged nonempty storage is rejected, never silently reset/recreated. */
object HealthReportCodec {
    private fun energy(v:ReviewEnergy)=JSONArray().put(v.observedKwh ?:JSONObject.NULL)
        .put(v.coveredMinutes).put(v.expectedMinutes).put(v.completeDays).put(v.expectedDays)
    private fun readEnergy(a:JSONArray):ReviewEnergy{
        require(a.length()==5)
        return ReviewEnergy(if(a.isNull(0))null else a.getDouble(0),a.getInt(1),a.getInt(2),a.getInt(3),a.getInt(4))
    }
    fun encode(ledger:HealthReportLedger):String{
        require(ledger.identity.matches(Regex("[0-9a-f]{64}")))
        require(ledger.reports.size<=PeriodicHealthReports.MAX_REPORTS &&
            ledger.reports.all(PeriodicHealthReports::valid) &&
            ledger.reports.map{it.window.key}.distinct().size==ledger.reports.size)
        val rows=JSONArray()
        ledger.reports.forEach{r->
            rows.put(JSONArray().put(r.window.kind.name).put(r.window.from.toString()).put(r.window.through.toString())
                .put(r.issuedAt).put(energy(r.period.solar)).put(energy(r.period.output))
                .put(energy(r.period.charge)).put(energy(r.period.discharge))
                .put(r.demandChecked).put(r.demandHigher).put(r.solarChecked).put(r.solarLower)
                .put(r.solarThrough?.toString() ?:JSONObject.NULL))
        }
        return JSONObject().put("version",1).put("identity",ledger.identity).put("rows",rows).toString()
    }
    fun decode(raw:String):HealthReportLedger{
        require(raw.isNotBlank() && raw.length<=100_000)
        val o=JSONObject(raw);require(o.getInt("version")==1)
        val key=o.getString("identity");require(key.matches(Regex("[0-9a-f]{64}")))
        val rows=o.getJSONArray("rows");require(rows.length()<=PeriodicHealthReports.MAX_REPORTS)
        val records=(0 until rows.length()).map{i->
            val a=rows.getJSONArray(i);require(a.length()==13)
            val w=HealthReportWindow(HealthReportKind.valueOf(a.getString(0)),
                LocalDate.parse(a.getString(1)),LocalDate.parse(a.getString(2)))
            val period=ReviewPeriod(w.from,w.through,readEnergy(a.getJSONArray(4)),readEnergy(a.getJSONArray(5)),
                readEnergy(a.getJSONArray(6)),readEnergy(a.getJSONArray(7)))
            PeriodicHealthReport(w,a.getLong(3),period,a.getInt(8),a.getInt(9),a.getInt(10),a.getInt(11),
                if(a.isNull(12))null else LocalDate.parse(a.getString(12)))
        }
        require(records.all(PeriodicHealthReports::valid) && records.map{it.window.key}.distinct().size==records.size)
        return HealthReportLedger(key,records)
    }
}
