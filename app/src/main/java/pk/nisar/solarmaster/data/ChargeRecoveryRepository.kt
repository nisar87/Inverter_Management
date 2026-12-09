package pk.nisar.solarmaster.data

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.MeterRepository
import pk.nisar.solarmaster.service.SimController
import pk.nisar.solarmaster.service.TuyaMonitor
import java.time.Instant
import java.time.ZoneId

data class ChargeRecoverySnapshot(val phase:RecoveryPhase,val interruptionMinutes:Long,
    val scenario:RecoveryScenario,val generatedAt:Long,val configuration:String,val receivedMono:Long)

/** Observe the already-fetched report; no extra request, worker, device write,
 * settings read, model API or user action. Local shadow state never authorizes
 * a physical operation. After process restart, continuity starts over. */
object ChargeRecoveryRepository{
    private var episode=RecoveryEpisode()
    val state=MutableStateFlow<ChargeRecoverySnapshot?>(null)

    private fun configuration(p:SystemProfile):String=ProductAnalysis.fingerprint(listOf(
        BatteryRepository.profileKey(p),Store.loadGeneration(),p.reservePct,p.bankV,p.capAh,p.makerMaxChgA,p.maxChgA,
        p.grid,Store.b("ac_appliance",false),Store.b("sp_confirm_needed",false),
        Store.s("server_url",""),Store.s("device_token_origin",""),Store.deviceToken,
        DeviceLinkRepository.state.value.status?.generation,DeviceLinkRepository.state.value.status?.intentGen,
        Store.s("vendor_zone","Asia/Karachi"),WeatherRepository.site()?.let(WeatherRepository::key),
        Store.s("intent_mode","AUTO")).joinToString("|"))
    private fun autoIntent():Boolean =
        if(DeviceLinkRepository.configured)DeviceLinkRepository.sharedIntent(DeviceLinkRepository.monoClock())==Intent.AUTO
        else SimController.intent==Intent.AUTO && Store.s("install_member","").isBlank()

    fun current(s:ChargeRecoverySnapshot?,now:Long):ChargeRecoverySnapshot?=
        s?.takeIf{ProductAnalysis.allowed() && autoIntent() && it.configuration==configuration(SystemProfile.current()) &&
            now-it.generatedAt in 0..RecoveryTracking.MAX_GAP_MS &&
            SystemClock.elapsedRealtime()-it.receivedMono in 0..RecoveryTracking.MAX_GAP_MS}

    @Synchronized fun observe(s:Status?,capturedLoadGeneration:String,
        now:Long=System.currentTimeMillis(),mono:Long=SystemClock.elapsedRealtime()){
        val p=SystemProfile.current()
        fun reset(){episode=RecoveryEpisode();state.value=null}
        if(!ProductAnalysis.allowed() || !autoIntent() || !p.isFlooded ||
            capturedLoadGeneration!=Store.loadGeneration() || s==null){reset();return}
        val key=configuration(p)
        val zone=runCatching{ZoneId.of(Store.s("vendor_zone","Asia/Karachi"))}.getOrNull()
            ?:run{reset();return}
        val reportAt=VendorObservation.timestampMs(s.lastUpdate,zone)
        val evidence=AlertObservation.of(s,now,zone)
        if(reportAt==null || !evidence.fresh || now-reportAt !in 0..RecoveryTracking.MAX_GAP_MS){
            reset();return
        }
        val b=TuyaMonitor.state.value
        val breakerFresh=b.generation==capturedLoadGeneration && b.error==null &&
            b.freshness in setOf(TuyaDecode.Freshness.FRESH,TuyaDecode.Freshness.UNCHANGED) &&
            now-b.readAt in 0..RecoveryTracking.MAX_GAP_MS && b.readAt>0
        val reading=b.reading
        val knownOpen=breakerFresh && reading?.closed==false
        val knownFault=breakerFresh && reading?.faultBits?.let{it!=0L}==true
        val clearClosed=breakerFresh && reading?.closed==true && reading.faultBits==0L
        val voltage=evidence.acVoltage
        val fault=evidence.faultText
        val ac=when{
            knownOpen || knownFault || fault==null -> RecoveryAc.UNKNOWN
            voltage==0.0 && (fault.isEmpty() || fault.contains("Grid Line Fail",true))->RecoveryAc.ABSENT
            voltage!=null && voltage>0 && s.gridOn && clearClosed && fault.isEmpty()->RecoveryAc.PRESENT
            else->RecoveryAc.UNKNOWN
        }
        val pv=evidence.pv;val demandNow=evidence.load
        val charging=s.observedChargeA;val discharging=s.observedDischargeA
        val solarHeadroom=ac==RecoveryAc.PRESENT && pv!=null && demandNow!=null &&
            charging!=null && discharging!=null && charging in 10.0..500.0 && discharging in 0.0..2.0 &&
            pv*0.80>=demandNow+200
        episode=RecoveryTracking.step(episode,RecoveryObservation(reportAt,mono,key,ac,solarHeadroom))
        if(episode.last==null){state.value=null;return}
        val estimate=if(episode.phase in setOf(RecoveryPhase.RECOVERY,RecoveryPhase.FINISHED))
            BatteryRepository.recoveryEstimate(now)else null
        val night=BatteryRepository.state.value.nightPlan?.takeIf{NightPlanningRepository.isCurrent(it,p,now)}
        val demand=night?.demand?.takeIf{it.nights>=NightDemand.MIN_NIGHTS && it.toMinute>it.fromMinute &&
            it.fromMinute<=now/60_000 && it.toMinute>=now/60_000 && it.highKwh.isFinite() && it.highKwh>=0 &&
            it.fallbackMinutes.toLong()*3<=it.toMinute-it.fromMinute}
        val highDemand=demand?.let{it.highKwh*60_000/(it.toMinute-it.fromMinute)}
        val site=WeatherRepository.site();val weather=WeatherRepository.state.value
        val local=Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).toLocalDateTime()
        val day=weather.todayWeather?.takeIf{it.date==local.toLocalDate()}
        val sunrise=if(day?.sunset!=null && local<day.sunset)day.sunrise
            else weather.predictions.firstOrNull{it.date==local.toLocalDate().plusDays(1)}?.weather?.sunrise
        val load=evidence.load
        val solar=if(site!=null && weather.siteKey==WeatherRepository.key(site) && highDemand!=null && load!=null)
            RecoverySolarWindow.minutesUntilUseful(now,sunrise,weather.hours,site.panelKw,maxOf(load,highDemand),weather.fetchedAt)
            else null
        val m=MeterRepository.state.value
        val budget=m.active?.let{m.current(it,now)}
        val fullDue=BatteryRepository.state.value.anchor?.let{now/60_000-it.minute>=6L*1440} ?:true
        val entered=p.makerMaxChgA.takeIf{it>0 && !Store.b("sp_confirm_needed",false)}
        val outcome=AdaptiveChargeRecovery.evaluate(episode,RecoveryScenarioInput(estimate,p.capAh,p.bankV,p.reservePct,
            evidence.batteryVoltage,s.observedChargeA,s.observedDischargeA,evidence.pv,load,highDemand,solar,
            fullDue,entered,p.maxChgA.takeIf{it>0},budget,now/60_000,mono))
        if(outcome.reason==RecoveryReason.RESERVE_RECOVERED || outcome.reason==RecoveryReason.WINDOW_ENDED)
            episode=RecoveryTracking.finish(episode,outcome.reason)
        if(!ProductAnalysis.allowed() || !autoIntent() || key!=configuration(SystemProfile.current()) ||
            capturedLoadGeneration!=Store.loadGeneration()){reset();return}
        // A repeated provider minute does not refresh the display expiry or
        // advance the recovery state. A new weather estimate can only refine
        // the same still-valid simulation episode.
        state.value=ChargeRecoverySnapshot(episode.phase,episode.interruptedMinutes,outcome,now,key,episode.last!!.mono)
    }
}
