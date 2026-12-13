package pk.nisar.solarmaster.core

import java.time.ZoneId
import pk.nisar.solarmaster.data.Status

enum class AlertCondition { ACTIVE, CLEAR, UNKNOWN }
enum class AlertTransition { NONE, START, REPEAT, RECOVERED }
data class AlertLatch(val active:Boolean,val since:Long,val told:Long)
data class AlertStep(val state:AlertLatch,val transition:AlertTransition)

/** A missing measurement is not a recovery. Preserve an existing warning until
 * valid evidence clears it. Unknown data also interrupts a pending sustained
 * condition. This is notification state only; it cannot authorize a command. */
object AlertStatePolicy {
    fun evaluate(old:AlertLatch,condition:AlertCondition,now:Long,sustainMs:Long,
                 repeatMs:Long?,enabled:Boolean=true):AlertStep{
        if(!enabled)return AlertStep(old.copy(active=false,since=0),AlertTransition.NONE)
        if(now<=0 || sustainMs<0 || (repeatMs!=null && repeatMs<=0))return AlertStep(old,AlertTransition.NONE)
        if(condition==AlertCondition.UNKNOWN)return AlertStep(old.copy(since=0),AlertTransition.NONE)
        if(condition==AlertCondition.CLEAR)return AlertStep(old.copy(active=false,since=0),
            if(old.active)AlertTransition.RECOVERED else AlertTransition.NONE)
        val since=old.since.takeIf{it in 1..now} ?:now
        val told=old.told.takeIf{it in 1..now} ?:now
        val state=old.copy(since=since,told=told)
        if(!old.active && now-since>=sustainMs)return AlertStep(state.copy(active=true,told=now),AlertTransition.START)
        if(old.active && repeatMs!=null && now-told>=repeatMs)return AlertStep(state.copy(told=now),AlertTransition.REPEAT)
        return AlertStep(state,AlertTransition.NONE)
    }
}

/** Source and fetch timestamps must both be valid; stale status values are
 * ineligible for electrical warning or recovery decisions. Offline age can
 * still be evaluated independently from a valid old source timestamp. */
class AlertObservation private constructor(val ageMinutes:Long?,val fresh:Boolean,private val status:Status){
    companion object {
        private val NO_FAULT=Regex("""(?i)no[ _-]?(error|fault)s?|none|normal|ok|0+""")
        fun of(s:Status,now:Long,zone:ZoneId):AlertObservation{
            val source=VendorObservation.timestampMs(s.lastUpdate,zone)
            val age=source?.takeIf{it>0 && s.fetchedAt in it..now && s.updateAgeMin>=0 &&
                now-s.fetchedAt in 0..300_000L}?.let{(now-it)/60_000L}
            return AlertObservation(age,age!=null && age<5 && !s.stale,s)
        }
    }
    private fun reading(v:Double?,low:Double,high:Double,field:String?=null):Double? =
        v?.takeIf{fresh && it.isFinite() && it in low..high && (field==null || (status.alertMissing?.let{field !in it} == true))}
    val acVoltage=reading(status.acVolt.takeIf{status.acKnown},0.0,5000.0,"AC_Volt")
    val pvVoltage=reading(status.pvVolt,0.0,5000.0,"PV_Volt")
    val load=reading(status.observedLoadW,0.0,150000.0)
    val pv=reading(status.observedPvW,0.0,150000.0)
    val batteryVoltage=reading(status.observedBattV,1.0,500.0)
    val chargeW=reading(status.chgW,0.0,150000.0,"Batt_Charge_W")
    val dischargeW=reading(status.disW,0.0,150000.0,"Batt_Discharge_W")
    val reportedSoc=reading(status.observedSoc,0.0,100.0)
    val fan=reading(status.fan,0.0,100.0,"Inv_Fan")
    val frequency=reading(status.outFreq,0.0,200.0,"Output_Freq")
    val temperature=status.observedTempsC.mapNotNull{reading(it,-40.0,125.0)}.maxOrNull()
    /** Empty means "no fault" (a known, healthy reading). Words that mean "nothing wrong" count as empty, so they never raise a fault warning. */
    val faultText=status.error.trim().takeIf{fresh && (status.alertMissing?.let{"Dev_Error" !in it} == true) && !it.equals("null",true)}
        ?.let{if(NO_FAULT.matches(it))"" else it}
    fun condition(value:Double?,test:(Double)->Boolean):AlertCondition =
        if(value==null)AlertCondition.UNKNOWN else if(test(value))AlertCondition.ACTIVE else AlertCondition.CLEAR
    fun condition(value:Boolean?):AlertCondition =
        if(value==null)AlertCondition.UNKNOWN else if(value)AlertCondition.ACTIVE else AlertCondition.CLEAR
}
