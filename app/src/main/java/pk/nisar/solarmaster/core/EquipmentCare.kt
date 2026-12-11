package pk.nisar.solarmaster.core

import java.time.Instant
import java.time.LocalDate

data class CoolingMinute(val minute: Long, val inverterC: Double?, val loadW: Double?,
    val pvW: Double?, val chargeA: Double?, val dischargeA: Double?, val mode: String, val fault: String)
data class DrySpell(val through: LocalDate, val days: Int)
data class CoolingComparison(val recentDays: Int, val referenceDays: Int, val riseC: Double, val through: LocalDate)
data class CareEvidence(val dry: DrySpell? = null, val cooling: CoolingComparison? = null,
    val hotChargingThrough: LocalDate? = null, val inspectionWeather: LocalDate? = null)

/** Conservative inspection cues, not measurements of dirt, electrolyte or component health. */
object EquipmentCare {
    private val tempFormat=Regex("""^\s*(-?\d+(?:\.\d+)?)\s*(?:°?C)?\s*$""",RegexOption.IGNORE_CASE)
    fun temperatures(raw: String): List<Double> {
        if(raw.isBlank()) return emptyList()
        val parts=raw.split(",")
        if(parts.size !in 1..4) return emptyList()
        val values=parts.map { tempFormat.matchEntire(it)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { v -> v in -20.0..120.0 } }
        return if(values.any { it==null }) emptyList() else values.filterNotNull()
    }

    fun drySpell(history: List<WeatherDay>,today: LocalDate): DrySpell? {
        val days=history.filter { it.date.isBefore(today) }.associateBy { it.date }
        val end=days.keys.maxOrNull() ?: return null
        if(end !in today.minusDays(9)..today.minusDays(1)) return null
        var n=0
        var date=end
        while(n<30) {
            val rain=days[date]?.rainMm ?: break
            if(rain !in 0.0..0.5) break
            n++; date=date.minusDays(1)
        }
        return if(n>=10) DrySpell(end,n) else null
    }

    fun inspectionWeather(forecast: List<WeatherDay>,today: LocalDate): LocalDate? =
        forecast.filter { it.date in today.plusDays(1)..today.plusDays(6) &&
            it.rainMm?.let { r -> r in 0.0..0.5 }==true &&
            it.windKmh?.let { w -> w in 0.0..20.0 }==true &&
            it.maxC?.let { c -> c in 5.0..35.0 }==true &&
            it.code in setOf(0,1,2,3) }.minOfOrNull { it.date }

    fun hotCharging(history: List<WeatherDay>,charge: List<ChargeDay>,capacityAh: Double,today: LocalDate): LocalDate? {
        if(!BatteryIntelligence.validCapacity(capacityAh)) return null
        val weather=history.filter { it.date.isBefore(today) }.associateBy { it.date }
        val measured=charge.filter { it.usable }.associateBy { it.date }
        val end=weather.keys.maxOrNull() ?: return null
        if(end !in today.minusDays(9)..today.minusDays(1)) return null
        return end.takeIf { (0L..2L).all { offset ->
            val day=end.minusDays(offset)
            weather[day]?.maxC?.let { it in 35.0..60.0 }==true &&
                (measured[day]?.ah ?: -1.0)>=capacityAh*0.10
        } }
    }

    private data class Band(val hour: Int,val load: Int,val solar: Int,val charge: Int,val discharge: Int,val mode: String)
    private data class Matched(val date: LocalDate,val band: Band,val temp: Double,val ambientMin: Double,val ambientMax: Double)
    private fun median(x: List<Double>): Double {
        val a=x.sorted()
        return if(a.size%2==0) (a[a.size/2-1]+a[a.size/2])/2 else a[a.size/2]
    }

    /** Repeated matched-condition warming; daily outdoor weather is only a proxy for room temperature. */
    fun cooling(samples: List<CoolingMinute>,history: List<WeatherDay>,today: LocalDate,
                ratedW: Double,panelW: Double,capacityAh: Double): CoolingComparison? {
        if(ratedW !in 100.0..100000.0 || panelW !in 100.0..150000.0 ||
            !BatteryIntelligence.validCapacity(capacityAh)) return null
        val weather=history.filter { it.date in today.minusDays(30)..today.minusDays(1) &&
            it.minC?.let { c -> c in -50.0..60.0 }==true &&
            it.maxC?.let { c -> c in -50.0..60.0 }==true &&
            it.minC!!<=it.maxC!! }.associateBy { it.date }
        val end=weather.keys.maxOrNull() ?: return null
        if(end !in today.minusDays(9)..today.minusDays(1)) return null
        val valid=samples.distinctBy { it.minute }.mapNotNull { s ->
            val local=Instant.ofEpochSecond(s.minute*60L).atZone(MeterAccounting.zone)
            val w=weather[local.toLocalDate()] ?: return@mapNotNull null
            val temp=s.inverterC?.takeIf { it in 5.0..120.0 } ?: return@mapNotNull null
            val load=s.loadW?.takeIf { it in ratedW*0.15..ratedW*1.1 } ?: return@mapNotNull null
            val pv=s.pvW?.takeIf { it in 0.0..panelW*1.5 } ?: return@mapNotNull null
            val charge=s.chargeA?.takeIf { it in 0.0..500.0 } ?: return@mapNotNull null
            val discharge=s.dischargeA?.takeIf { it in 0.0..500.0 } ?: return@mapNotNull null
            if(s.mode.isBlank() || s.fault.trim() !in setOf("0","00") || (charge>2 && discharge>2)) return@mapNotNull null
            val band=Band(local.hour,(load/ratedW*10).toInt(),(pv/panelW*10).toInt(),
                (charge/capacityAh*20).toInt(),(discharge/capacityAh*20).toInt(),s.mode)
            Matched(local.toLocalDate(),band,temp,w.minC!!,w.maxC!!)
        }
        val bins=valid.groupBy { it.date to it.band }.values.filter { it.size>=20 }.map {
            it.first().copy(temp=median(it.map { p -> p.temp }))
        }
        val cutoff=end.minusDays(2)
        val base=bins.filter { it.date.isBefore(cutoff) }.groupBy { it.band }
        val daily=bins.filter { !it.date.isBefore(cutoff) }.groupBy { it.date }.mapNotNull { (day,items) ->
            val deltas=items.mapNotNull { item ->
                val refs=base[item.band].orEmpty().filter {
                    kotlin.math.abs(it.ambientMin-item.ambientMin)<=3 &&
                    kotlin.math.abs(it.ambientMax-item.ambientMax)<=3
                }.groupBy { it.date }.values.map { it.first() }
                if(refs.size<5) null else (item.temp-median(refs.map { it.temp })) to refs.map { it.date }
            }
            if(deltas.size<2) null else Triple(day,median(deltas.map { it.first }),deltas.flatMap { it.second }.toSet())
        }.filter { it.second>=7.0 }
        if(daily.size<2) return null
        return CoolingComparison(daily.size,daily.flatMap { it.third }.distinct().size,
            median(daily.map { it.second }),daily.maxOf { it.first })
    }

    /** Never postpone or clear a pending inspection automatically. */
    fun advance(plan: MaintenancePlan,today: LocalDate,evidence: CareEvidence): MaintenancePlan {
        val last=plan.lastChecked ?: return plan
        if(!today.isBefore(plan.due) || today.isBefore(last.plusDays(4))) return plan
        val reason=when(plan.task) {
            MaintenanceTask.PANELS -> evidence.dry?.takeIf { it.through.minusDays(9).isAfter(last) }
                ?.let { "Historical weather: ${it.days} dry days through ${it.through}; inspect for dirt, not a measured soiling loss" }
            MaintenanceTask.FILTER,MaintenanceTask.VENTILATION -> evidence.cooling?.takeIf { it.through.isAfter(last) }
                ?.let { "Inverter warmer under comparable observed conditions; inspect ventilation (cause unconfirmed)" }
            MaintenanceTask.WATER -> evidence.hotChargingThrough?.takeIf { it.minusDays(2).isAfter(last) }
                ?.let { "Warm outdoor weather and charging exposure through $it; inspect earlier (battery temperature unknown)" }
            else -> null
        }
        return if(reason==null) plan else plan.copy(due=today,reason=reason)
    }
}
