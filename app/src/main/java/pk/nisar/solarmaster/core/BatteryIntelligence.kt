package pk.nisar.solarmaster.core

import java.time.LocalDate
import java.time.Instant

data class BatteryMinute(val minute: Long, val volts: Double?, val chargeA: Double?,
                         val dischargeA: Double?, val reportedPct: Double?)
data class BatteryAnchor(val minute: Long, val percent: Double, val profileKey: String)
data class ReserveEstimate(val minute: Long, val percent: Double, val lowPct: Double, val highPct: Double,
                           val uncertaintyPct: Double)
data class BatteryExposure(val date: LocalDate, val chargeAh: Double, val dischargeAh: Double,
                           val coveredMinutes: Int, val minV: Double?, val lowVoltageMinutes: Int)
data class VoltageRecovery(val minute: Long, val fromV: Double, val toV: Double,
                           val fromA: Double, val toA: Double, val reportedJump: Double?)
data class BackupEstimate(val lowHours: Double, val highHours: Double, val observedDischargeA: Double)

/**
 * Advisory estimates from inverter current, not a calibrated shunt or a battery capacity test.
 * No inference of absolute SOC from voltage or the vendor percentage. A user-confirmed full
 * anchor is necessary; any missing minute invalidates the estimate until re-anchored.
 * Bounds are engineering sensitivity scenarios, not statistical or guaranteed safety bounds.
 */
object BatteryIntelligence {
    const val MAX_ANCHOR_AGE_MIN = 7L * 1440L

    fun validCapacity(capacityAh: Double) = capacityAh.isFinite() && capacityAh in 1.0..5000.0
    private fun currents(s: BatteryMinute): Boolean =
        s.chargeA != null && s.dischargeA != null &&
        s.chargeA in 0.0..500.0 && s.dischargeA in 0.0..500.0 &&
        !(s.chargeA > 2.0 && s.dischargeA > 2.0)

    /** Require an uninterrupted, minute-resolved sequence beginning at the explicit anchor. */
    fun estimate(anchor: BatteryAnchor?, samples: List<BatteryMinute>, capacityAh: Double,
                 profileKey: String, nowMinute: Long): ReserveEstimate? {
        if (anchor == null || !validCapacity(capacityAh) || anchor.profileKey != profileKey ||
            anchor.percent != 100.0 || nowMinute - anchor.minute !in 0..MAX_ANCHOR_AGE_MIN) return null
        val points = samples.filter { it.minute in anchor.minute..nowMinute }.sortedBy { it.minute }
        if (points.isEmpty() || points.first().minute != anchor.minute ||
            nowMinute - points.last().minute !in 0..2 || points.any { !currents(it) }) return null
        var charge = 0.0
        var discharge = 0.0
        // Scenario capacity factors acknowledge age, rate and temperature uncertainty.
        // These are not measured capacity or manufacturer specifications.
        var mid = 100.0
        var low = 95.0
        var high = 100.0
        for ((a,b) in points.zipWithNext()) {
            if (b.minute - a.minute != 1L) return null
            val c = (a.chargeA!! + b.chargeA!!) / 120.0
            val d = (a.dischargeA!! + b.dischargeA!!) / 120.0
            charge += c
            discharge += d
            mid = (mid + 100 * (0.85*c-d) / capacityAh).coerceIn(0.0,100.0)
            low = (low + 100 * (0.70*c/(capacityAh*1.05)-d/(capacityAh*0.65))).coerceIn(0.0,100.0)
            high = (high + 100 * (0.95*c/(capacityAh*0.65)-d/(capacityAh*1.05))).coerceIn(0.0,100.0)
        }
        val drift = minOf(30.0, (charge + discharge) / capacityAh * 5.0 +
            (points.last().minute-anchor.minute)/1440.0*2.0)
        low = (minOf(low,mid)-drift).coerceAtLeast(0.0)
        high = (maxOf(high,mid)+drift).coerceAtMost(100.0)
        return ReserveEstimate(points.last().minute, mid, low, high, high-low)
    }

    /** Integrated observed throughput only; no extrapolation through gaps, no missing-as-zero. */
    fun exposure(samples: List<BatteryMinute>, warningV: Double): List<BatteryExposure> =
        samples.distinctBy { it.minute }.sortedBy { it.minute }.groupBy {
            Instant.ofEpochSecond(it.minute*60L).atZone(MeterAccounting.zone).toLocalDate()
        }.map { (date, points) ->
            var charge = 0.0; var discharge = 0.0; var covered = 0; var low = 0
            for ((a,b) in points.zipWithNext()) {
                if (b.minute-a.minute != 1L || !currents(a) || !currents(b)) continue
                charge += (a.chargeA!!+b.chargeA!!)/120.0
                discharge += (a.dischargeA!!+b.dischargeA!!)/120.0
                covered++
                if (warningV.isFinite() && warningV > 0 && a.volts != null && b.volts != null &&
                    a.volts in 1.0..200.0 && b.volts in 1.0..200.0 && a.volts < warningV && b.volts < warningV) low++
            }
            BatteryExposure(date,charge,discharge,covered,
                points.mapNotNull { it.volts?.takeIf { v -> v in 1.0..200.0 } }.minOrNull(),low)
        }.sortedBy { it.date }

    /** Load relief with rapid voltage recovery and no large charging current; not a diagnosis of battery failure. */
    fun recoveries(samples: List<BatteryMinute>, capacityAh: Double, bankV: Double): List<VoltageRecovery> {
        if (!validCapacity(capacityAh) || bankV !in 6.0..120.0) return emptyList()
        return samples.distinctBy { it.minute }.sortedBy { it.minute }.zipWithNext().mapNotNull { (a,b) ->
            if (b.minute-a.minute !in 1L..2L || !currents(a) || !currents(b)) return@mapNotNull null
            val av=a.volts?.takeIf { it in bankV*0.7..bankV*1.5 } ?: return@mapNotNull null
            val bv=b.volts?.takeIf { it in bankV*0.7..bankV*1.5 } ?: return@mapNotNull null
            val ai=a.dischargeA!!; val bi=b.dischargeA!!
            if (a.chargeA!! > capacityAh*0.05 || b.chargeA!! > capacityAh*0.05 ||
                ai-bi < capacityAh*0.20 || bv-av < bankV/24.0*0.7) return@mapNotNull null
            val old=a.reportedPct?.takeIf { it in 0.0..100.0 }
            val new=b.reportedPct?.takeIf { it in 0.0..100.0 }
            VoltageRecovery(b.minute,av,bv,ai,bi,if(old!=null && new!=null) new-old else null)
        }
    }

    /** At a stable observed DC battery discharge current, not the household AC load or an outage guarantee. */
    fun backup(estimate: ReserveEstimate?, samples: List<BatteryMinute>, capacityAh: Double,
               reservePct: Double, nowMinute: Long): BackupEstimate? {
        if (estimate==null || !validCapacity(capacityAh) || reservePct !in 0.0..90.0 ||
            nowMinute-estimate.minute !in 0..2) return null
        val recent=samples.filter { it.minute<=nowMinute }.sortedBy { it.minute }.takeLast(5)
        if(recent.size!=5 || recent.last().minute!=estimate.minute ||
            recent.zipWithNext().any { (a,b)->b.minute-a.minute!=1L } ||
            recent.any { !currents(it) || it.chargeA!!>2.0 || it.dischargeA!!<5.0 }) return null
        val currents=recent.map { it.dischargeA!! }
        val lo=currents.minOrNull()!!; val hi=currents.maxOrNull()!!
        if(hi/lo>1.25) return null
        val lower=(estimate.lowPct-reservePct).coerceAtLeast(0.0)/100*capacityAh*0.65/hi
        val upper=(estimate.highPct-reservePct).coerceAtLeast(0.0)/100*capacityAh*1.05/lo
        return BackupEstimate(lower,upper,currents.average())
    }
}
