package pk.nisar.solarmaster.core

import java.time.LocalDate
import kotlin.math.abs

data class BatteryCareLimits(val capacityAh:Double,val bankV:Double,val warningV:Double?,
    val enteredChargeLimitA:Double?)
data class BatteryCareDay(val date:LocalDate,val validMinutes:Int,val expectedMinutes:Int,
    val longestMissingRun:Int,val chargeAh:Double?,val dischargeAh:Double?,
    val observedMinV:Double?,val lowLoadedMinutes:Int?,val sustainedLowEvents:Int?,
    val aboveEnteredChargeLimitMinutes:Int?) {
    val coveragePct:Double get()=100.0*validMinutes/expectedMinutes
    val qualified:Boolean get()=coveragePct>=95.0 && longestMissingRun<=10
}
data class BatteryCareReview(val from:LocalDate,val through:LocalDate,val days:List<BatteryCareDay>,
    val qualifiedDays:Int,val coveredMinutes:Int,val expectedMinutes:Int,
    val observedChargeAh:Double?,val observedDischargeAh:Double?,val nominalDischargeEquivalent:Double?,
    val observedMinV:Double?,val lowLoadedMinutes:Int?,val sustainedLowEvents:Int?,
    val qualifiedLowDays:Int?,val aboveEnteredChargeLimitMinutes:Int?,
    val warningV:Double?,val enteredChargeLimitA:Double?) {
    val coveragePct:Double get()=100.0*coveredMinutes/expectedMinutes
    val recurringLowVoltage:Boolean get()=(qualifiedLowDays ?: 0)>=2
}

/**
 * An historical evidence report only. No electrolyte estimate, SOC, state-of-health percentage,
 * remaining life, settings change, or diagnosis. The owner-configured voltage warning and entered
 * current limit are NOT asserted to be safe limits. Missing or ambiguous intervals stay unknown.
 * Low-voltage events require a sustained sequence under observed discharge, not a single spike.
 */
object BatteryCareAnalysis {
    private const val MIN_LOW_RUN=5
    private data class Point(val volts:Double,val charge:Double,val discharge:Double)
    fun evaluate(samples:List<BatteryMinute>,from:LocalDate,through:LocalDate,today:LocalDate,
                 limits:BatteryCareLimits):BatteryCareReview? {
        val count=java.time.temporal.ChronoUnit.DAYS.between(from,through)+1
        if(count !in 1L..30L || !through.isBefore(today) ||
            !BatteryIntelligence.validCapacity(limits.capacityAh) || limits.bankV !in 6.0..120.0 ||
            limits.warningV?.let{!it.isFinite() || it !in limits.bankV*0.7..limits.bankV*1.1}==true ||
            limits.enteredChargeLimitA?.let{!it.isFinite() || it !in 0.1..500.0}==true) return null
        val start=MeterAccounting.startOf(from)/60_000
        val end=MeterAccounting.startOf(through.plusDays(1))/60_000
        val readings=samples.asSequence().filter{it.minute in start..end}.groupBy{it.minute}.mapValues{(_,rows)->
            val s=rows.singleOrNull() ?: return@mapValues null
            val v=s.volts?.takeIf{it.isFinite() && it in limits.bankV*0.7..limits.bankV*1.5} ?: return@mapValues null
            val c=s.chargeA?.takeIf{it.isFinite() && it in 0.0..500.0} ?: return@mapValues null
            val d=s.dischargeA?.takeIf{it.isFinite() && it in 0.0..500.0} ?: return@mapValues null
            if(c>2 && d>2) null else Point(v,c,d)
        }
        val minDischarge=maxOf(2.0,limits.capacityAh*0.02)
        fun low(p:Point):Boolean=limits.warningV?.let{p.volts<it && p.discharge>=minDischarge && p.charge<=2.0}==true
        fun high(p:Point):Boolean=limits.enteredChargeLimitA?.let{p.charge>it && p.discharge<=2.0}==true
        val days=(0L until count).map { offset ->
            val day=from.plusDays(offset)
            val a=MeterAccounting.startOf(day)/60_000
            val b=MeterAccounting.startOf(day.plusDays(1))/60_000
            var covered=0;var gap=0;var maxGap=0;var lowRun=0;var lowMinutes=0;var lowEvents=0
            var highMinutes=0;var charge=0.0;var discharge=0.0;var minV:Double?=null
            for(m in a until b) {
                val p=readings[m];val q=readings[m+1]
                if(p!=null)minV=minOf(minV ?: p.volts,p.volts)
                if(p==null || q==null) {
                    gap++;maxGap=maxOf(maxGap,gap);lowRun=0;continue
                }
                gap=0;covered++
                charge+=(p.charge+q.charge)/120.0
                discharge+=(p.discharge+q.discharge)/120.0
                if(low(p) && low(q)) {
                    lowMinutes++;lowRun++
                    if(lowRun==MIN_LOW_RUN)lowEvents++
                }else lowRun=0
                if(high(p) && high(q))highMinutes++
            }
            BatteryCareDay(day,covered,(b-a).toInt(),maxGap,charge.takeIf{covered>0},
                discharge.takeIf{covered>0},minV,
                lowMinutes.takeIf{covered>0 && limits.warningV!=null},
                lowEvents.takeIf{covered>0 && limits.warningV!=null},
                highMinutes.takeIf{covered>0 && limits.enteredChargeLimitA!=null})
        }
        val coverage=days.sumOf{it.validMinutes}
        val expected=days.sumOf{it.expectedMinutes}
        val observedDischarge=days.mapNotNull{it.dischargeAh}.takeIf{it.isNotEmpty()}?.sum()
        val qualified=days.filter{it.qualified}
        return BatteryCareReview(from,through,days,qualified.size,coverage,expected,
            days.mapNotNull{it.chargeAh}.takeIf{it.isNotEmpty()}?.sum(),
            observedDischarge,observedDischarge?.div(limits.capacityAh),days.mapNotNull{it.observedMinV}.minOrNull(),
            days.mapNotNull{it.lowLoadedMinutes}.takeIf{it.isNotEmpty()}?.sum(),
            days.mapNotNull{it.sustainedLowEvents}.takeIf{it.isNotEmpty()}?.sum(),
            qualified.count{(it.sustainedLowEvents ?: 0)>0}.takeIf{qualified.isNotEmpty() && limits.warningV!=null},
            days.mapNotNull{it.aboveEnteredChargeLimitMinutes}.takeIf{it.isNotEmpty()}?.sum(),
            limits.warningV,limits.enteredChargeLimitA)
    }
}
