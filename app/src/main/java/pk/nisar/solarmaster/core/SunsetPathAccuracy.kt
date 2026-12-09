package pk.nisar.solarmaster.core

import java.time.LocalDate
import kotlin.math.abs

/** A prospective test of observed current throughput, NOT battery SOC or capacity.
 * A historical analog's sunset can differ from the target by up to 30 minutes;
 * these are conditional path estimates, not an exact time-series prediction. */
enum class SunsetLead(val title:String) {
    SHORT("30–119 min"), MEDIUM("120–239 min"), LONG("240–600 min")
}
data class ThroughputBand(val lowAh:Double,val typicalAh:Double,val highAh:Double)
data class IssuedSunsetPath(val issuedAt:Long,val fromMinute:Long,val toMinute:Long,
    val lead:SunsetLead,val charge:ThroughputBand,val discharge:ThroughputBand,val analogCount:Int)
data class SunsetPathScore(val lead:SunsetLead,val count:Int,
    val chargeMaeAh:Double,val dischargeMaeAh:Double,val chargeBiasAh:Double,val dischargeBiasAh:Double,
    val chargeInside:Int,val dischargeInside:Int)
data class SunsetPathAudit(val issued:Int,val elapsed:Int,val unscored:Int,val scores:List<SunsetPathScore>)

object SunsetPathAccuracy {
    const val MAX_RECORDS=45
    const val RETENTION_DAYS=14L
    private const val MAX_MINUTE=4_000_000_000L
    private fun date(m:Long)=MeterAccounting.date(m*60_000L)
    fun lead(minutes:Long):SunsetLead?=when(minutes){
        in 30L..119L->SunsetLead.SHORT
        in 120L..239L->SunsetLead.MEDIUM
        in 240L..600L->SunsetLead.LONG
        else->null
    }
    private fun key(r:IssuedSunsetPath)=date(r.toMinute) to r.lead
    private fun band(b:ThroughputBand)=b.highAh in 0.0..5500.0 &&
        b.lowAh in 0.0..b.highAh && b.typicalAh in b.lowAh..b.highAh
    fun valid(r:IssuedSunsetPath):Boolean =
        r.issuedAt>0 && r.fromMinute in 1..MAX_MINUTE && r.toMinute in 1..MAX_MINUTE &&
            r.issuedAt/60_000L-r.fromMinute in 0..2 &&
            r.toMinute-r.fromMinute in 30L..600L &&
            lead(r.toMinute-r.issuedAt/60_000L)==r.lead &&
            date(r.fromMinute)==date(r.toMinute) &&
            r.analogCount in SunsetReadinessPlanning.MIN_ANALOGS..14 &&
            band(r.charge) && band(r.discharge)

    private fun summarize(values:List<Double>):ThroughputBand{
        val v=values.sorted()
        val median=if(v.size%2==1)v[v.size/2] else (v[v.size/2-1]+v[v.size/2])/2
        return ThroughputBand(v.first(),median,v.last())
    }
    /** Freeze the first newly generated outlook in each local date/lead bucket.
     * No record can be created after its target, nor backdated to a cached generation. */
    fun record(existing:List<IssuedSunsetPath>,outlook:SunsetReadiness?,issuedAt:Long):List<IssuedSunsetPath>{
        if(issuedAt<=0 || existing.any{!valid(it) || it.issuedAt>issuedAt} ||
            existing.map(::key).distinct().size!=existing.size)return existing
        val today=MeterAccounting.date(issuedAt)
        val previous=existing.filter{date(it.toMinute) in today.minusDays(RETENTION_DAYS-1)..today}
        val r=outlook?.let{o->
            val bucket=lead(o.sunsetMinute-issuedAt/60_000L) ?:return@let null
            val a=o.analogs
            if(a.size !in SunsetReadinessPlanning.MIN_ANALOGS..14 ||
                a.map{it.date}.distinct().size!=a.size || a.any{
                    it.date !in today.minusDays(14)..today.minusDays(1) ||
                        it.chargeAh !in 0.0..5500.0 || it.dischargeAh !in 0.0..5500.0
                })return@let null
            IssuedSunsetPath(issuedAt,o.basedOnMinute,o.sunsetMinute,bucket,
                summarize(a.map{it.chargeAh}),summarize(a.map{it.dischargeAh}),a.size).takeIf(::valid)
        }
        return (previous+listOfNotNull(r)).distinctBy(::key)
            .sortedWith(compareBy<IssuedSunsetPath>{it.issuedAt}.thenBy{it.lead.ordinal}).takeLast(MAX_RECORDS)
    }
    private data class Current(val charge:Double,val discharge:Double)
    private data class Actual(val row:IssuedSunsetPath,val charge:Double,val discharge:Double)
    private fun point(s:BatteryMinute,bankV:Double):Current?{
        if(s.volts==null || s.volts !in bankV*0.7..bankV*1.5)return null
        val c=s.chargeA?.takeIf{it in 0.0..500.0} ?:return null
        val d=s.dischargeA?.takeIf{it in 0.0..500.0} ?:return null
        if(c>2 && d>2)return null
        return Current(c,d)
    }
    /** Only complete contiguous minute endpoints from qualified live telemetry.
     * Actual Ah is integrated, not inferred from a reported battery percentage.
     * Wait two minutes beyond the frozen target before attempting to score. */
    fun score(records:List<IssuedSunsetPath>,verifiedSamples:List<BatteryMinute>,
              bankV:Double,nowMinute:Long):SunsetPathAudit{
        if(nowMinute !in 1..MAX_MINUTE)return SunsetPathAudit(0,0,0,emptyList())
        val today=date(nowMinute)
        val rows=records.filter{valid(it) && it.issuedAt/60_000L<=nowMinute &&
            date(it.toMinute) in today.minusDays(RETENTION_DAYS-1)..today}
            .groupBy(::key).values.mapNotNull{it.singleOrNull()}
        val elapsed=rows.filter{it.toMinute<=nowMinute-2}
        val data=if(bankV !in 6.0..120.0 || elapsed.isEmpty())emptyMap() else
            verifiedSamples.asSequence().filter{it.minute in elapsed.minOf{r->r.fromMinute}..nowMinute}
                .groupBy{it.minute}.mapValues{(_,v)->v.singleOrNull()?.let{point(it,bankV)}}
        val matches=elapsed.mapNotNull{r->
            val points=(r.fromMinute..r.toMinute).mapNotNull{data[it]}
            if(points.size.toLong()!=r.toMinute-r.fromMinute+1)return@mapNotNull null
            var c=0.0;var d=0.0
            for((a,b) in points.zipWithNext()){
                c+=(a.charge+b.charge)/120.0;d+=(a.discharge+b.discharge)/120.0
            }
            Actual(r,c,d)
        }
        val scores=matches.groupBy{it.row.lead}.map{(lead,m)->
            SunsetPathScore(lead,m.size,m.map{abs(it.row.charge.typicalAh-it.charge)}.average(),
                m.map{abs(it.row.discharge.typicalAh-it.discharge)}.average(),
                m.map{it.row.charge.typicalAh-it.charge}.average(),
                m.map{it.row.discharge.typicalAh-it.discharge}.average(),
                m.count{it.charge in it.row.charge.lowAh..it.row.charge.highAh},
                m.count{it.discharge in it.row.discharge.lowAh..it.row.discharge.highAh})
        }.sortedBy{it.lead.ordinal}
        return SunsetPathAudit(rows.size,elapsed.size,elapsed.size-matches.size,scores)
    }
}
