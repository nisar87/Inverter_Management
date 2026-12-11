package pk.nisar.solarmaster.core

/** Repeated independently confirmed full references, not vendor SOC or automatic
 * full-charge detection. The ledger belongs to one current battery/configuration. */
data class BatteryCycleReferences(val identity: String,val minutes: List<Long>)
object BatteryReferenceLedger {
    const val MAX_REFERENCES=32
    fun decode(raw:String):BatteryCycleReferences? {
        if(raw.isEmpty() || raw.length>4096)return null
        val parts=raw.split('|',limit=2)
        if(parts.size!=2 || !parts[0].matches(Regex("[0-9a-f]{64}")))return null
        val values=parts[1].split(',').map { it.toLongOrNull() ?: return null }
        if(values.size !in 1..MAX_REFERENCES || values.any{it<=0} ||
            values.zipWithNext().any{(a,b)->b<=a})return null
        return BatteryCycleReferences(parts[0],values)
    }
    fun encode(r:BatteryCycleReferences)=r.identity+"|"+r.minutes.joinToString(",")
    /** A damaged nonempty ledger is not silently overwritten. Repeated confirmation
     * of the same sample is idempotent; clock rollback cannot add an earlier anchor. */
    fun append(raw:String,identity:String,minute:Long):String? {
        if(!identity.matches(Regex("[0-9a-f]{64}")) || minute<=0)return null
        val old=decode(raw)
        if(raw.isNotEmpty() && old==null)return null
        val previous=old?.takeIf{it.identity==identity}?.minutes.orEmpty()
        if(previous.lastOrNull()?.let { minute<it }==true)return null
        val next=(previous+minute).distinct().takeLast(MAX_REFERENCES)
        return encode(BatteryCycleReferences(identity,next))
    }
}

data class BatteryCycleMeasurement(val fromMinute:Long,val toMinute:Long,
    val chargeAh:Double,val dischargeAh:Double,val chargeKwh:Double,val dischargeKwh:Double,
    val apparentEnergyRatio:Double?)
enum class CycleExclusion { DURATION, MISSING_DATA, REFERENCE_CONDITIONS, LOW_THROUGHPUT }
data class BatteryCycleReview(val references:Int,val cycles:List<BatteryCycleMeasurement>,
    val excluded:Map<CycleExclusion,Int>,val inconsistentCycles:Int,val typicalRatio:Double?,
    val minimumRatio:Double?,val maximumRatio:Double?)

/**
 * Compare actual DC energy entering/leaving the bank between owner-confirmed full references.
 * Require uninterrupted minute evidence, comparable endpoint voltage and low endpoint current,
 * meaningful throughput and no change of battery configuration. This is apparent DC energy
 * recovery under recorded conditions, not a calibrated shunt efficiency, state of health,
 * capacity test, AC runtime, or automatic charging recommendation.
 */
object BatteryCycleAnalysis {
    const val MIN_CYCLE_MINUTES=360L
    const val MAX_CYCLE_MINUTES=7L*1440
    const val LOOKBACK_MINUTES=14L*1440
    const val MIN_COMPARABLE_CYCLES=3
    const val MIN_THROUGHPUT_FRACTION=0.10

    private data class Point(val volts:Double,val charge:Double,val discharge:Double)
    private fun point(s:BatteryMinute,bankV:Double):Point? {
        val v=s.volts?.takeIf{it.isFinite() && it in bankV*0.7..bankV*1.5} ?:return null
        val c=s.chargeA?.takeIf{it.isFinite() && it in 0.0..500.0} ?:return null
        val d=s.dischargeA?.takeIf{it.isFinite() && it in 0.0..500.0} ?:return null
        if(c>2 && d>2)return null
        return Point(v,c,d)
    }

    fun review(references:List<Long>,samples:List<BatteryMinute>,bankV:Double,capacityAh:Double,
               nowMinute:Long):BatteryCycleReview? {
        if(bankV !in 6.0..120.0 || !BatteryIntelligence.validCapacity(capacityAh) ||
            references.size>BatteryReferenceLedger.MAX_REFERENCES || nowMinute<=0 ||
            references.any{it<=0} || references.zipWithNext().any{(a,b)->b<=a})return null
        // A future reference indicates a changed clock; do not bridge it or show old ratios.
        if(references.any{it>nowMinute})return null
        val refs=references.filter{it>=nowMinute-LOOKBACK_MINUTES}
        val data=samples.asSequence().filter{it.minute in nowMinute-LOOKBACK_MINUTES..nowMinute}
            .groupBy{it.minute}.mapValues{(_,rows)->rows.singleOrNull()?.let{point(it,bankV)}}
        val excluded=linkedMapOf<CycleExclusion,Int>()
        fun skip(reason:CycleExclusion){excluded[reason]=(excluded[reason]?:0)+1}
        val cycles=mutableListOf<BatteryCycleMeasurement>()
        val minimumEnergy=bankV*capacityAh/1000*MIN_THROUGHPUT_FRACTION
        for((start,end) in refs.zipWithNext()){
            if(end-start !in MIN_CYCLE_MINUTES..MAX_CYCLE_MINUTES){skip(CycleExclusion.DURATION);continue}
            val points=(start..end).mapNotNull{data[it]}
            if(points.size.toLong()!=end-start+1){skip(CycleExclusion.MISSING_DATA);continue}
            val a=points.first();val b=points.last()
            if(a.discharge>2 || b.discharge>2 || a.charge>capacityAh*0.05 ||
                b.charge>capacityAh*0.05 || kotlin.math.abs(a.volts-b.volts)>bankV*0.03){
                skip(CycleExclusion.REFERENCE_CONDITIONS);continue
            }
            var cAh=0.0;var dAh=0.0;var cKwh=0.0;var dKwh=0.0
            for((x,y) in points.zipWithNext()){
                cAh+=(x.charge+y.charge)/120
                dAh+=(x.discharge+y.discharge)/120
                cKwh+=(x.volts*x.charge+y.volts*y.charge)/120_000
                dKwh+=(x.volts*x.discharge+y.volts*y.discharge)/120_000
            }
            if(cKwh<minimumEnergy || dKwh<minimumEnergy){skip(CycleExclusion.LOW_THROUGHPUT);continue}
            // A ratio above one is evidence of measurement/reference inconsistency.
            // Preserve the measured quantities; do not clamp or count it as efficiency.
            val ratio=(dKwh/cKwh).takeIf{it.isFinite() && it in 0.0..1.0}
            cycles+=BatteryCycleMeasurement(start,end,cAh,dAh,cKwh,dKwh,ratio)
        }
        val ratios=cycles.mapNotNull{it.apparentEnergyRatio}.sorted()
        val inconsistent=cycles.size-ratios.size
        // Do not publish a favorable aggregate by dropping inconsistent cycles.
        val adequate=inconsistent==0 && ratios.size>=MIN_COMPARABLE_CYCLES
        val median=if(!adequate)null else if(ratios.size%2==1)ratios[ratios.size/2]
            else (ratios[ratios.size/2-1]+ratios[ratios.size/2])/2
        return BatteryCycleReview(refs.size,cycles,excluded,inconsistent,median,
            if(adequate)ratios.first() else null,if(adequate)ratios.last() else null)
    }
}
