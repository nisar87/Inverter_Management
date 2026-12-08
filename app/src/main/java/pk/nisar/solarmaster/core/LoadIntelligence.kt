package pk.nisar.solarmaster.core

import java.time.Instant
import java.time.LocalDate
import kotlin.math.abs

/** These are observed real-power values, not apparent power or inverter output power. */
data class GridPowerPoint(val atMs: Long, val watts: Double?, val volts: Double?, val amps: Double?,
    val pf: Double?, val closed: Boolean?, val faultBits: Long?, val refreshed: Boolean)
data class InputPowerPoint(val atMs: Long, val watts: Double?, val volts: Double?)
data class ExternalPower(val atMs: Long, val watts: Double, val toleranceW: Double)
data class PumpSignature(val offW: Double, val onW: Double, val toleranceW: Double)
data class LoadEpisode(val fromMs: Long, val throughMs: Long, val meanW: Double, val observedKwh: Double) {
    val observedMinutes: Long get() = (throughMs-fromMs)/60_000
}
data class LoadAnomaly(val latestW: Double, val referenceW: Double, val thresholdW: Double,
    val referenceDays: Int, val observedMinutes: Long)

/** Observation-only. No result of this class is permission to operate a breaker. */
object LoadIntelligence {
    const val MAX_GAP_MS = 90_000L
    const val MAX_SKEW_MS = 45_000L

    fun validGrid(p: GridPowerPoint): Boolean {
        val w=p.watts ?: return false
        val v=p.volts ?: return false
        val a=p.amps ?: return false
        val pf=p.pf ?: return false
        if(!p.refreshed || p.atMs<=0 || p.closed!=true || p.faultBits!=0L ||
            w !in 0.0..25000.0 || v !in 100.0..300.0 || a !in 0.0..100.0 || pf !in 0.0..1.0) return false
        return abs(v*a*pf-w)<=maxOf(30.0,w*0.15)
    }

    /** Compare only actual AC input watts at close observation times, and only after owner-confirmed topology.
     * The provider's time resolution and sensor tolerances still make this an approximate residual.
     */
    fun residual(grid: GridPowerPoint,input: InputPowerPoint,comparable: Boolean,now: Long): ExternalPower? {
        if(!comparable || !validGrid(grid) || now-grid.atMs !in 0..MAX_GAP_MS ||
            input.atMs<=0 || now-input.atMs !in 0..MAX_GAP_MS || abs(grid.atMs-input.atMs)>MAX_SKEW_MS) return null
        val w=input.watts?.takeIf { it in 0.0..25000.0 } ?: return null
        val v=input.volts?.takeIf { it in 100.0..300.0 } ?: return null
        if(abs(v-grid.volts!!)>15) return null
        val tolerance=maxOf(75.0,(grid.watts!!+w)*0.10)
        val difference=grid.watts-w
        if(difference < -tolerance) return null
        return ExternalPower(grid.atMs,difference.coerceAtLeast(0.0),tolerance)
    }

    /** A minute-resolution provider time describes an interval, bounded above by receipt. */
    fun minuteComparable(gridAt: Long, minuteStart: Long, receipt: Long): Boolean {
        if (minuteStart <= 0 || receipt < minuteStart) return false
        val lastPossible = minuteStart + minOf(59_999L, receipt - minuteStart)
        return gridAt in (lastPossible - MAX_SKEW_MS)..(minuteStart + MAX_SKEW_MS)
    }

    private fun median(values: List<Double>): Double {
        val a=values.sorted()
        return if(a.size%2==0) (a[a.size/2-1]+a[a.size/2])/2 else a[a.size/2]
    }

    fun stableInterval(points: List<ExternalPower>): Pair<Double,Double>? {
        val p=points.sortedBy { it.atMs }
        if(p.size !in 3..10 || p.last().atMs-p.first().atMs !in 90_000L..600_000L ||
            p.zipWithNext().any { (a,b) -> b.atMs-a.atMs !in 1..MAX_GAP_MS } ||
            p.any { it.watts !in 0.0..25000.0 || it.toleranceW !in 0.0..25000.0 }) return null
        val center=median(p.map { it.watts })
        val tolerance=maxOf(75.0,p.maxOf { it.toleranceW },center*0.15)
        if(p.any { abs(it.watts-center)>tolerance }) return null
        return center to tolerance
    }

    /** Both training intervals must be explicitly labelled by the owner during observation.
     * A signature is an approximate pattern, not appliance identification proof.
     */
    fun learnPump(off: List<ExternalPower>,on: List<ExternalPower>): PumpSignature? {
        val a=stableInterval(off) ?: return null
        val b=stableInterval(on) ?: return null
        val step=b.first-a.first
        val tol=maxOf(a.second,b.second,step*0.15)
        if(step<300 || step<3*tol) return null
        return PumpSignature(a.first,b.first,tol)
    }

    fun possiblePump(p: ExternalPower,signature: PumpSignature?): Boolean? {
        val s=signature ?: return null
        if(p.watts !in 0.0..25000.0 || p.toleranceW !in 0.0..s.toleranceW ||
            s.offW !in 0.0..25000.0 || s.onW-s.offW<300 || s.toleranceW<=0 ||
            s.onW-s.offW<3*s.toleranceW) return null
        val tol=maxOf(p.toleranceW,s.toleranceW)
        return when {
            abs(p.watts-s.onW)<=tol -> true
            abs(p.watts-s.offW)<=tol -> false
            else -> null
        }
    }

    /** Trapezoidal integration of the observed increment over labelled background demand. */
    fun incrementalWh(firstW: Double, lastW: Double, baselineW: Double, elapsedMs: Long): Double {
        require(elapsedMs in 1..MAX_GAP_MS)
        return ((firstW + lastW) / 2 - baselineW).coerceAtLeast(0.0) * elapsedMs / 3_600_000.0
    }

    /** Unknown observations and sampling gaps terminate the episode. No energy is invented in gaps. */
    fun episodes(points: List<ExternalPower>,signature: PumpSignature?): List<LoadEpisode> {
        val baseline = signature?.offW ?: return emptyList()
        val result=mutableListOf<LoadEpisode>()
        var start: ExternalPower?=null
        var prev: ExternalPower?=null
        var energyWh=0.0
        fun finish() {
            val a=start; val b=prev
            if(a!=null && b!=null && b.atMs-a.atMs>=120_000) {
                val hours=(b.atMs-a.atMs)/3600_000.0
                result.add(LoadEpisode(a.atMs,b.atMs,energyWh/hours,energyWh/1000))
            }
            start=null; prev=null; energyWh=0.0
        }
        for(p in points.sortedBy { it.atMs }) {
            if(possiblePump(p,signature)!=true) { finish(); continue }
            val last=prev
            if(last!=null && p.atMs-last.atMs !in 1..MAX_GAP_MS) finish()
            val previous=prev
            if(previous==null) start=p else energyWh+=incrementalWh(previous.watts,p.watts,baseline,p.atMs-previous.atMs)
            prev=p
        }
        finish()
        return result
    }

    /** Compare sustained grid demand with a baseline from the same local hour on distinct past dates.
     * This is a high-load observation, not theft, a fault or an identified appliance.
     */
    fun anomaly(history: List<GridPowerPoint>,now: Long): LoadAnomaly? {
        val local=Instant.ofEpochMilli(now).atZone(MeterAccounting.zone)
        val today=local.toLocalDate()
        val recent=history.filter { it.atMs in (now-360_000)..now }.sortedBy { it.atMs }.takeLast(6)
        if(recent.size<5 || recent.any { !validGrid(it) } || now-recent.last().atMs>MAX_GAP_MS ||
            recent.last().atMs-recent.first().atMs<180_000 ||
            recent.zipWithNext().any { (a,b)->b.atMs-a.atMs !in 1..MAX_GAP_MS } ||
            recent.any { Instant.ofEpochMilli(it.atMs).atZone(MeterAccounting.zone).hour!=local.hour }) return null
        val groups=history.asSequence().filter { it.atMs<recent.first().atMs && validGrid(it) }
            .map { it to Instant.ofEpochMilli(it.atMs).atZone(MeterAccounting.zone) }
            .filter { (_,d)->d.toLocalDate() in today.minusDays(21)..today.minusDays(1) && d.hour==local.hour }
            .groupBy { it.second.toLocalDate() }.values
            .map { day -> day.distinctBy { it.first.atMs/60_000 } }
            .filter { it.size>=20 }.map { median(it.map { x->x.first.watts!! }) }
        if(groups.size<7) return null
        val base=median(groups)
        val spread=median(groups.map { abs(it-base) })
        val threshold=base+maxOf(500.0,base*0.5,spread*4)
        if(recent.any { it.watts!!<threshold }) return null
        return LoadAnomaly(median(recent.map { it.watts!! }),base,threshold,groups.size,
            (recent.last().atMs-recent.first().atMs)/60_000)
    }
}
