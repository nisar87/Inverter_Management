package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDateTime

class AdaptiveChargeRecoveryTest{
    private val base=1_800_000_000_000L
    private fun obs(m:Long,ac:RecoveryAc,scope:String="one")=RecoveryObservation(base+m*60000,m*60000,scope,ac)
    private fun longOutage():RecoveryEpisode=(0L..31L).fold(RecoveryEpisode()){e,m->RecoveryTracking.step(e,obs(m,RecoveryAc.ABSENT))}
    private fun returned():RecoveryEpisode=(32L..35L).fold(longOutage()){e,m->RecoveryTracking.step(e,obs(m,RecoveryAc.PRESENT))}
    private fun input(low:Double=30.0,solar:Int?=null,due:Boolean=false)=RecoveryScenarioInput(
        ReserveEstimate(base/60000,low+5,low,low+10,10.0),230.0,24.0,45.0,24.0,10.0,0.0,0.0,250.0,
        250.0,solar,due,null,null,8000,base/60000,35*60000L)
    @Test fun longInterruptionAndStableReturnAreRequired(){
        val e=longOutage()
        assertEquals(RecoveryPhase.INTERRUPTED,e.phase);assertEquals(31L,e.interruptedMinutes)
        assertEquals(RecoveryPhase.RETURN_CHECK,RecoveryTracking.step(e,obs(32,RecoveryAc.PRESENT)).phase)
        assertEquals(RecoveryPhase.RECOVERY,returned().phase)
        val short=(0L..10L).fold(RecoveryEpisode()){a,m->RecoveryTracking.step(a,obs(m,RecoveryAc.ABSENT))}
        assertEquals(RecoveryPhase.WAITING,RecoveryTracking.step(short,obs(11,RecoveryAc.PRESENT)).phase)
    }
    @Test fun duplicateMissingChangedSourceAndRollbackCannotInventDuration(){
        val e=longOutage()
        val duplicate=e.last!!.copy(mono=e.last!!.mono+120000)
        assertEquals(e,RecoveryTracking.step(e,duplicate))
        assertEquals(RecoveryPhase.WAITING,RecoveryTracking.step(e,obs(40,RecoveryAc.PRESENT)).phase)
        assertEquals(RecoveryPhase.WAITING,RecoveryTracking.step(e,obs(32,RecoveryAc.PRESENT,"other")).phase)
        assertEquals(RecoveryPhase.WAITING,RecoveryTracking.step(e,obs(30,RecoveryAc.PRESENT)).phase)
        assertNull(RecoveryTracking.step(e,null).last)
        assertNull(RecoveryTracking.step(e,obs(32,RecoveryAc.UNKNOWN)).last)
    }
    @Test fun lowReserveAtNightBoostsButNearUsefulSolarLowersTheTarget(){
        val night=AdaptiveChargeRecovery.evaluate(returned(),input())
        val dawn=AdaptiveChargeRecovery.evaluate(returned(),input(solar=30))
        assertEquals(RecoveryReason.BOOST_SCENARIO,night.reason);assertEquals(40,night.currentA)
        assertNotNull(dawn.targetPct);assertTrue(dawn.targetPct!!<night.targetPct!!)
        assertEquals(60,dawn.horizonMinutes);assertTrue(dawn.currentA!!<=40)
        assertTrue(dawn.boostMinutes!!<night.boostMinutes!!)
        assertEquals(night.targetPct,AdaptiveChargeRecovery.evaluate(returned(),input(solar=null)).targetPct)
        assertEquals(RecoveryReason.SOLAR_DEFERRED,AdaptiveChargeRecovery.evaluate(returned(),input(low=65.0,solar=30)).reason)
    }
    @Test fun earlySolarDoesNotOverrideFullReferenceReviewOrUnknownDemand(){
        val overdue=AdaptiveChargeRecovery.evaluate(returned(),input(solar=30,due=true))
        assertNull(overdue.solarMinutes);assertEquals(100.0,overdue.targetPct!!,0.0)
        val unknown=AdaptiveChargeRecovery.evaluate(returned(),input(solar=30).copy(highDemandW=null))
        assertNull(unknown.solarMinutes);assertEquals(360,unknown.horizonMinutes)
    }
    @Test fun currentCapsAndMissingEvidenceNeverProduceUnqualifiedCurrent(){
        val capped=AdaptiveChargeRecovery.evaluate(returned(),input().copy(enteredBatteryCapA=25.0))
        assertEquals(20,capped.currentA)
        assertNull(AdaptiveChargeRecovery.evaluate(returned(),input().copy(enteredBatteryCapA=5.0)).currentA)
        assertNull(AdaptiveChargeRecovery.evaluate(returned(),input().copy(reserve=null)).currentA)
        assertNull(AdaptiveChargeRecovery.evaluate(returned(),input().copy(observedVoltage=null)).currentA)
        assertNull(AdaptiveChargeRecovery.evaluate(returned(),input().copy(chargeA=45.0,enteredBatteryCapA=40.0)).currentA)
    }
    @Test fun provisionalDawnDeferralReassessesWithinOriginalDeadline(){
        val e=returned()
        val dawn=AdaptiveChargeRecovery.evaluate(e,input(low=65.0,solar=30))
        assertEquals(RecoveryReason.SOLAR_DEFERRED,dawn.reason)
        assertEquals(10,dawn.currentA)
        assertEquals(e,RecoveryTracking.finish(e,dawn.reason))
        val next=RecoveryTracking.step(e,obs(36,RecoveryAc.PRESENT))
        val cloudy=AdaptiveChargeRecovery.evaluate(next,input(low=65.0).copy(mono=36*60000L))
        assertEquals(RecoveryReason.BOOST_SCENARIO,cloudy.reason)
        assertTrue(cloudy.currentA!!>10)
        val heavyLoad=AdaptiveChargeRecovery.evaluate(next,input(low=65.0,solar=30)
            .copy(loadW=1500.0,highDemandW=1500.0,mono=36*60000L))
        assertEquals(RecoveryReason.BOOST_SCENARIO,heavyLoad.reason)
        assertEquals(e.recoveryMono,next.recoveryMono)
        val nearEnd=(37L..124L).fold(next){a,m->RecoveryTracking.step(a,obs(m,RecoveryAc.PRESENT))}
        val last=AdaptiveChargeRecovery.evaluate(nearEnd,input(low=65.0).copy(mono=124*60000L))
        assertTrue(last.boostMinutes!!<=1)
        val ended=RecoveryTracking.step(nearEnd,obs(125,RecoveryAc.PRESENT))
        assertEquals(RecoveryPhase.FINISHED,ended.phase)
        assertEquals(10,AdaptiveChargeRecovery.evaluate(ended,input(low=65.0).copy(mono=125*60000L)).currentA)
    }
    @Test fun nonDeferredReserveStillCompletesEvenWhenSolarIsExpected(){
        val e=returned()
        val scenario=AdaptiveChargeRecovery.evaluate(e,input(low=65.0,solar=30).copy(loadW=0.0,highDemandW=0.0))
        assertEquals(RecoveryReason.RESERVE_RECOVERED,scenario.reason)
        val finished=RecoveryTracking.finish(e,scenario.reason)
        assertEquals(RecoveryPhase.FINISHED,finished.phase)
        assertEquals(10,AdaptiveChargeRecovery.evaluate(finished,input().copy(mono=36*60000L)).currentA)
    }
    @Test fun targetReachedOrBoundedWindowReturnsToBaseAndDoesNotReopen(){
        val e=RecoveryTracking.finish(returned(),RecoveryReason.RESERVE_RECOVERED)
        val later=RecoveryTracking.step(e,obs(36,RecoveryAc.PRESENT))
        assertEquals(RecoveryPhase.FINISHED,later.phase)
        assertEquals(10,AdaptiveChargeRecovery.evaluate(later,input()).currentA)
        val expired=(36L..125L).fold(returned()){a,m->RecoveryTracking.step(a,obs(m,RecoveryAc.PRESENT))}
        assertEquals(RecoveryPhase.FINISHED,expired.phase)
        assertEquals(RecoveryReason.WINDOW_ENDED,expired.finished)
        assertEquals(10,AdaptiveChargeRecovery.evaluate(expired,input().copy(mono=125*60000L)).currentA)
        assertEquals(RecoveryPhase.INTERRUPTED,RecoveryTracking.step(expired,obs(126,RecoveryAc.ABSENT)).phase)
    }
    @Test fun actualSolarOpportunityNeedsDistinctObservationsAndProtectedReserve(){
        val start=returned()
        val e=(36L..39L).fold(start){a,m->RecoveryTracking.step(a,obs(m,RecoveryAc.PRESENT).copy(solarHeadroom=true))}
        assertTrue(e.sustainedSolar)
        val live=input(low=55.0).copy(pvW=1600.0,chargeA=20.0,mono=39*60000)
        val base=AdaptiveChargeRecovery.evaluate(e,live)
        assertTrue(base.observedSolarOpportunity)
        assertEquals(60,base.horizonMinutes);assertEquals(10,base.currentA)
        assertEquals(RecoveryReason.SOLAR_DEFERRED,base.reason)
        assertEquals(e,RecoveryTracking.finish(e,base.reason))
        val low=AdaptiveChargeRecovery.evaluate(e,input(low=25.0).copy(pvW=1600.0,chargeA=20.0,mono=39*60000))
        assertFalse(low.observedSolarOpportunity);assertEquals(40,low.currentA)
        val lost=RecoveryTracking.step(e,obs(40,RecoveryAc.PRESENT))
        assertFalse(lost.sustainedSolar)
        val noHeadroom=AdaptiveChargeRecovery.evaluate(lost,live.copy(mono=40*60000L))
        assertFalse(noHeadroom.observedSolarOpportunity)
        assertEquals(RecoveryReason.BOOST_SCENARIO,noHeadroom.reason)
        assertEquals(e.recoveryMono,lost.recoveryMono)
        val first=RecoveryTracking.step(start,obs(36,RecoveryAc.PRESENT).copy(solarHeadroom=true))
        val duplicate=RecoveryTracking.step(first,first.last!!.copy(mono=39*60000))
        assertFalse(duplicate.sustainedSolar)
    }
    @Test fun solarNeedsTwoUsefulConsecutiveHoursAndFreshCompleteForecast(){
        val dawn=LocalDateTime.of(2026,12,9,6,0)
        val now=dawn.atZone(MeterAccounting.zone).toInstant().toEpochMilli()
        val hours=(1L..8L).map{h->WeatherHour(dawn.plusHours(h),12.0,if(h in 2L..3L)400.0 else 0.0,null,null)}
        fun hint(rows:List<WeatherHour> = hours,at:Long=now-1000)=
            RecoverySolarWindow.minutesUntilUseful(now,dawn,rows,3.2,500.0,at)
        assertEquals(60,hint())
        assertNull(hint(hours.filter{it.time!=dawn.plusHours(2)}))
        assertNull(hint(hours+hours[1]))
        assertNull(hint(hours.map{it.copy(radiationWm2=100.0)}))
        assertNull(hint(at=now-WeatherPolicy.FRESH_AGE_MS-1))
    }
}
