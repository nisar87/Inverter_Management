package pk.nisar.solarmaster.core

import java.time.Instant
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.ceil

enum class RecoveryAc { ABSENT, PRESENT, UNKNOWN }
enum class RecoveryPhase { WAITING, INTERRUPTED, RETURN_CHECK, RECOVERY, FINISHED }
enum class RecoveryReason {
    NO_CONTINUOUS_INTERRUPTION, AC_UNAVAILABLE, VERIFY_RETURN, EVIDENCE_UNAVAILABLE,
    BOOST_SCENARIO, BASE_SCENARIO, SOLAR_DEFERRED, RESERVE_RECOVERED, WINDOW_ENDED, SCENARIO_LIMIT
}

/** Observed inverter input interruption, NOT proof of an upstream grid outage.
 * The source timestamp and monotonic receipt must both advance. Missing reports,
 * changed configuration, deliberate isolation and rollback never count as time. */
data class RecoveryObservation(val sourceAt:Long,val mono:Long,val configuration:String,val ac:RecoveryAc,
    val solarHeadroom:Boolean=false)
data class RecoveryEpisode(
    val last:RecoveryObservation?=null,val phase:RecoveryPhase=RecoveryPhase.WAITING,
    val phaseAt:Long=0,val phaseMono:Long=0,val interruptedMinutes:Long=0,
    val recoveryMono:Long?=null,val finished:RecoveryReason?=null,
    val solarSinceAt:Long?=null,val solarSinceMono:Long?=null
){
    /** Distinct, continuous evidence only; no polling or forecast can create this. */
    val sustainedSolar:Boolean get(){
        val o=last ?:return false
        val a=solarSinceAt ?:return false
        val m=solarSinceMono ?:return false
        return o.ac==RecoveryAc.PRESENT && o.solarHeadroom &&
            minOf(o.sourceAt-a,o.mono-m)>=RecoveryTracking.RETURN_STABLE_MS
    }
}
object RecoveryTracking{
    const val MAX_GAP_MS=180_000L
    const val MIN_INTERRUPTION_MS=30*60_000L
    const val RETURN_STABLE_MS=3*60_000L
    const val MAX_RECOVERY_MS=90*60_000L
    fun step(old:RecoveryEpisode,o:RecoveryObservation?):RecoveryEpisode{
        if(o==null || o.ac==RecoveryAc.UNKNOWN || o.sourceAt<=0 || o.mono<0 || o.configuration.isBlank())
            return RecoveryEpisode()
        fun start()=RecoveryEpisode(o,if(o.ac==RecoveryAc.ABSENT)RecoveryPhase.INTERRUPTED else RecoveryPhase.WAITING,
            o.sourceAt,o.mono,solarSinceAt=o.sourceAt.takeIf{o.ac==RecoveryAc.PRESENT && o.solarHeadroom},
            solarSinceMono=o.mono.takeIf{o.ac==RecoveryAc.PRESENT && o.solarHeadroom})
        val previous=old.last ?:return start()
        val dm=o.mono-previous.mono;val dt=o.sourceAt-previous.sourceAt
        if(o.configuration!=previous.configuration || dm !in 0..MAX_GAP_MS || dt !in 0..MAX_GAP_MS)return start()
        if(dt==0L)return when{
            o.ac!=previous.ac->RecoveryEpisode()
            o.solarHeadroom!=previous.solarHeadroom->old.copy(last=previous.copy(solarHeadroom=false),
                solarSinceAt=null,solarSinceMono=null)
            else->old
        }
        if(dm==0L)return RecoveryEpisode()
        val duration=minOf(o.sourceAt-old.phaseAt,o.mono-old.phaseMono).coerceAtLeast(0)
        val next=when(o.ac){
            RecoveryAc.ABSENT->if(old.phase==RecoveryPhase.INTERRUPTED)old.copy(last=o,
                interruptedMinutes=duration/60_000L)else start()
            RecoveryAc.PRESENT->when(old.phase){
                RecoveryPhase.INTERRUPTED->{
                    // Count only the last measured absent instant, not the gap
                    // ending at the first positive AC observation.
                    val lost=minOf(previous.sourceAt-old.phaseAt,previous.mono-old.phaseMono)
                    if(lost<MIN_INTERRUPTION_MS)start()
                    else RecoveryEpisode(o,RecoveryPhase.RETURN_CHECK,o.sourceAt,o.mono,lost/60_000L)
                }
                RecoveryPhase.RETURN_CHECK->if(duration>=RETURN_STABLE_MS)
                    old.copy(last=o,phase=RecoveryPhase.RECOVERY,recoveryMono=o.mono)else old.copy(last=o)
                RecoveryPhase.RECOVERY->{
                    val began=old.recoveryMono
                    if(began==null || o.mono-began>=MAX_RECOVERY_MS)
                        old.copy(last=o,phase=RecoveryPhase.FINISHED,finished=RecoveryReason.WINDOW_ENDED)
                    else old.copy(last=o)
                }
                RecoveryPhase.FINISHED->old.copy(last=o)
                else->start()
            }
            else->RecoveryEpisode()
        }
        if(o.ac!=RecoveryAc.PRESENT || !o.solarHeadroom)return next.copy(solarSinceAt=null,solarSinceMono=null)
        val continuous=previous.ac==RecoveryAc.PRESENT && previous.solarHeadroom &&
            old.solarSinceAt!=null && old.solarSinceMono!=null
        return next.copy(solarSinceAt=if(continuous)old.solarSinceAt else o.sourceAt,
            solarSinceMono=if(continuous)old.solarSinceMono else o.mono)
    }
    fun finish(e:RecoveryEpisode,reason:RecoveryReason):RecoveryEpisode=
        if(e.phase==RecoveryPhase.RECOVERY && reason in setOf(RecoveryReason.RESERVE_RECOVERED,RecoveryReason.WINDOW_ENDED))
            e.copy(phase=RecoveryPhase.FINISHED,finished=reason)else e
}

/** A weather reference scenario, not a measurement of battery charging or
 * guaranteed surplus. Require consecutive future hourly endpoints, using
 * Open-Meteo preceding-hour semantics. Missing/duplicate hours cannot make
 * solar appear available earlier. */
object RecoverySolarWindow{
    const val FALLBACK_HORIZON_MIN=360
    const val SOLAR_MARGIN_MIN=30
    fun minutesUntilUseful(now:Long,sunrise:LocalDateTime?,hours:List<WeatherHour>,
        panelKw:Double,highLoadW:Double,weatherAt:Long):Int?{
        if(!WeatherPolicy.fresh(weatherAt,now) || sunrise==null || panelKw !in 0.1..100.0 ||
            highLoadW !in 0.0..100_000.0)return null
        val local=Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).toLocalDateTime()
        if(sunrise.toLocalDate() !in local.toLocalDate()..local.toLocalDate().plusDays(1))return null
        val first=local.truncatedTo(ChronoUnit.HOURS).let{if(it==local)it else it.plusHours(1)}
        val by=hours.filter{it.time>first && it.time<=first.plusHours(8)}.groupBy{it.time}
        var previous:LocalDateTime?=null
        for(i in 0L..6L){
            val start=first.plusHours(i)
            val endpoint=start.plusHours(1)
            val radiation=by[endpoint]?.singleOrNull()?.radiationWm2
                ?.takeIf{it.isFinite() && it in 0.0..1600.0} ?:return null
            // Conservative illustrative reference factor; not a calibrated
            // lower bound for this installation or a measured PV-to-battery path.
            val referenceW=panelKw*radiation*0.60
            val useful=start>=sunrise && start.toLocalDate()==sunrise.toLocalDate() &&
                radiation>=150 && referenceW>=highLoadW+200
            if(useful && previous!=null){
                val minutes=ChronoUnit.MINUTES.between(local,previous).toInt().coerceAtLeast(0)
                return minutes.takeIf{it+SOLAR_MARGIN_MIN<FALLBACK_HORIZON_MIN}
            }
            previous=if(useful)start else null
        }
        return null
    }
}

data class RecoveryScenarioInput(
    val reserve:ReserveEstimate?,val capacityAh:Double,val bankV:Double,val reserveFloorPct:Double,
    val observedVoltage:Double?,val chargeA:Double?,val dischargeA:Double?,val pvW:Double?,val loadW:Double?,
    val highDemandW:Double?,val minutesUntilSolar:Int?,val fullReferenceReviewDue:Boolean,
    /** Owner-entered caps may LOWER the hypothetical ceiling. They do not
     * certify supported AC charging steps or safe combined charging current. */
    val enteredBatteryCapA:Double?,val enteredInverterCapA:Double?,
    val remainingMeterHundredths:Long?,val nowMinute:Long,val mono:Long
)
data class RecoveryScenario(
    val reason:RecoveryReason,val currentA:Int?=null,val targetPct:Double?=null,
    val boostMinutes:Int?=null,val horizonMinutes:Int?=null,val solarMinutes:Int?=null,
    val fullReferenceReviewDue:Boolean=false,val targetMayNotBeReached:Boolean=false,
    val budgetUncertainOrLow:Boolean=false,val observedSolarOpportunity:Boolean=false
)

/** Hypothetical DC-side utility charge-current scenario only. Never emits an
 * inverter setting key, network request, charge voltage, cut-off or command.
 * 10/20/30/40 A are the owner's requested planning examples, NOT verified
 * supported settings or battery/charger limits. Actual combined current,
 * battery temperature, charger limits, absorption and physical commissioning
 * must be established before any operational controller is designed. */
object AdaptiveChargeRecovery{
    const val BASE_A=10
    private val tiers=listOf(10,20,30,40)
    fun evaluate(e:RecoveryEpisode,i:RecoveryScenarioInput):RecoveryScenario{
        when(e.phase){
            RecoveryPhase.WAITING->return RecoveryScenario(RecoveryReason.NO_CONTINUOUS_INTERRUPTION)
            RecoveryPhase.INTERRUPTED->return RecoveryScenario(RecoveryReason.AC_UNAVAILABLE)
            RecoveryPhase.RETURN_CHECK->return RecoveryScenario(RecoveryReason.VERIFY_RETURN)
            else->Unit
        }
        val r=i.reserve
        val caps=listOfNotNull(i.enteredBatteryCapA,i.enteredInverterCapA)
        if(!BatteryIntelligence.validCapacity(i.capacityAh) || i.bankV !in 6.0..120.0 ||
            i.reserveFloorPct !in 1.0..90.0 || r==null || i.nowMinute-r.minute !in 0..2 ||
            r.lowPct !in 0.0..100.0 || r.percent !in r.lowPct..100.0 ||
            r.highPct !in r.percent..100.0 || r.uncertaintyPct !in 0.0..30.0 ||
            r.highPct-r.lowPct>30.0 || i.observedVoltage==null || i.observedVoltage !in i.bankV*0.7..i.bankV*1.5 ||
            i.chargeA==null || i.chargeA !in 0.0..500.0 || i.dischargeA==null || i.dischargeA !in 0.0..500.0 ||
            (i.chargeA>2 && i.dischargeA>2) || i.pvW==null || i.pvW !in 0.0..150_000.0 ||
            i.loadW==null || i.loadW !in 0.0..150_000.0 ||
            caps.any{!it.isFinite() || it !in 0.1..500.0})
            return RecoveryScenario(RecoveryReason.EVIDENCE_UNAVAILABLE)
        val allowed=tiers.filter{a->caps.all{a<=it}}
        if(allowed.isEmpty() || caps.any{i.chargeA>it})return RecoveryScenario(RecoveryReason.SCENARIO_LIMIT)
        val budget=i.remainingMeterHundredths==null || i.remainingMeterHundredths<=2000L
        if(e.phase==RecoveryPhase.FINISHED)return RecoveryScenario(e.finished ?:RecoveryReason.WINDOW_ENDED,
            BASE_A,fullReferenceReviewDue=i.fullReferenceReviewDue,budgetUncertainOrLow=budget)
        val started=e.recoveryMono ?:return RecoveryScenario(RecoveryReason.EVIDENCE_UNAVAILABLE)
        val elapsed=i.mono-started
        if(elapsed<0)return RecoveryScenario(RecoveryReason.EVIDENCE_UNAVAILABLE)
        val available=((RecoveryTracking.MAX_RECOVERY_MS-elapsed)/60_000L).coerceAtLeast(0).toInt()
        if(available<=0)return RecoveryScenario(RecoveryReason.WINDOW_ENDED,BASE_A,budgetUncertainOrLow=budget)
        val qualifiedDemand=i.highDemandW?.takeIf{it.isFinite() && it in 0.0..100_000.0}
        val high=maxOf(i.loadW,qualifiedDemand ?:i.loadW)
        // Measured headroom and simultaneous charge are evidence of a possible
        // opportunity, not proof that PV supplies the charge. Never rely on
        // this short present-condition scenario below the protected reserve.
        val observedSolar=e.sustainedSolar && !i.fullReferenceReviewDue &&
            r.lowPct>=i.reserveFloorPct && i.pvW*0.80>=high+200 &&
            i.chargeA>=BASE_A && i.dischargeA<=2
        val solar=i.minutesUntilSolar?.takeIf{it in 0 until RecoverySolarWindow.FALLBACK_HORIZON_MIN &&
            qualifiedDemand!=null && !i.fullReferenceReviewDue}
        val horizon=minOf(RecoverySolarWindow.FALLBACK_HORIZON_MIN,
            solar?.plus(RecoverySolarWindow.SOLAR_MARGIN_MIN) ?:RecoverySolarWindow.FALLBACK_HORIZON_MIN,
            if(observedSolar)60 else RecoverySolarWindow.FALLBACK_HORIZON_MIN)
        val conservativeBank=i.capacityAh*i.bankV/1000.0*NightBatteryPlanning.LOW_CAPACITY_FACTOR*NightBatteryPlanning.LOW_EFFICIENCY
        val requested=i.reserveFloorPct+100*(high*horizon/60_000.0)/conservativeBank
        val target=if(i.fullReferenceReviewDue)100.0 else requested.coerceIn(i.reserveFloorPct,100.0)
        if(r.lowPct>=target && !i.fullReferenceReviewDue){
            // Solar-dependent reserve is provisional. Keep the original
            // episode clock so deteriorating evidence can restore a boost
            // scenario without extending the maximum recovery window.
            val fallbackTarget=(i.reserveFloorPct+100*(high*RecoverySolarWindow.FALLBACK_HORIZON_MIN/60_000.0)/
                conservativeBank).coerceIn(i.reserveFloorPct,100.0)
            val reason=if(horizon<RecoverySolarWindow.FALLBACK_HORIZON_MIN && r.lowPct<fallbackTarget)
                RecoveryReason.SOLAR_DEFERRED else RecoveryReason.RESERVE_RECOVERED
            return RecoveryScenario(reason,BASE_A,target,0,horizon,solar,
                budgetUncertainOrLow=budget,observedSolarOpportunity=observedSolar)
        }
        // Charging-source split and net solar-to-battery current are not
        // measured. Credit weather only in the planning horizon, never as Ah.
        val deficit=(target-r.lowPct).coerceAtLeast(0.0)*i.capacityAh*1.05/70.0
        val window=minOf(available,maxOf(15,horizon))
        val required=deficit*60/window
        val chosen=allowed.firstOrNull{it>=required} ?:allowed.last()
        val duration=ceil(deficit*60/chosen).toInt().coerceAtLeast(0)
        return RecoveryScenario(if(chosen>BASE_A)RecoveryReason.BOOST_SCENARIO else RecoveryReason.BASE_SCENARIO,
            chosen,target,minOf(duration,window),horizon,solar,i.fullReferenceReviewDue,
            requested>100 || duration>window,budget,observedSolar)
    }
}
