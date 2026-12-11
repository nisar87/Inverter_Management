package pk.nisar.solarmaster

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class BatteryCareReviewTest {
    private val d=LocalDate.of(2026,11,1)
    private val start=MeterAccounting.startOf(d)/60_000
    private val limits=BatteryCareLimits(200.0,24.0,22.0,40.0)
    private fun sample(m:Long,v:Double?=24.0,c:Double?=0.0,a:Double?=10.0)=BatteryMinute(m,v,c,a,null)
    private fun day()=(start..start+1440).map{sample(it)}
    private fun run(points:List<BatteryMinute>,l:BatteryCareLimits=limits)=
        BatteryCareAnalysis.evaluate(points,d,d,d.plusDays(1),l)!!

    @Test fun exactObservedThroughputAndMidnightBoundary() {
        val r=run(day())
        assertEquals(1440,r.coveredMinutes);assertEquals(1,r.qualifiedDays)
        assertEquals(240.0,r.observedDischargeAh!!,1e-8)
        assertEquals(1.2,r.nominalDischargeEquivalent!!,1e-8)
        assertEquals(0,r.sustainedLowEvents!!)
    }
    @Test fun missingDataIsNotZeroAndDuplicateInvalidatesIntervals() {
        val r=run(emptyList())
        assertNull(r.observedChargeAh);assertNull(r.nominalDischargeEquivalent);assertNull(r.lowLoadedMinutes)
        val partial=run(day()+sample(start+30))
        assertEquals(1438,partial.coveredMinutes)
        assertEquals(2,partial.days.single().longestMissingRun)
        assertEquals(1,partial.qualifiedDays)
    }
    @Test fun sustainedLoadedVoltageOnlyNotRestingOrSingleSpike() {
        val r=run(day().map{
            when(it.minute-start) {
                in 10L..15L->it.copy(volts=21.5)
                in 40L..60L->it.copy(volts=21.5,dischargeA=0.0)
                100L->it.copy(volts=21.0)
                else->it
            }
        })
        assertEquals(5,r.lowLoadedMinutes!!)
        assertEquals(1,r.sustainedLowEvents!!)
        assertEquals(1,r.qualifiedLowDays!!)
        assertFalse(r.recurringLowVoltage)
    }
    @Test fun gapBreaksLowEventAndPoorCoverageDoesNotQualify() {
        val partial=(start..start+12).map{sample(it,21.0)}.filterNot{it.minute in start+4..start+8}
        val r=run(partial)
        assertEquals(0,r.qualifiedDays)
        assertEquals(0,r.sustainedLowEvents!!)
        assertNull(r.qualifiedLowDays)
    }
    @Test fun repeatedEvidenceNeedsDifferentQualifiedDates() {
        val data=(start..start+2880).map { m ->
            sample(m,if((m-start)%1440 in 10..16)21.0 else 24.0)
        }
        val r=BatteryCareAnalysis.evaluate(data,d,d.plusDays(1),d.plusDays(2),limits)!!
        assertEquals(2,r.qualifiedLowDays!!)
        assertTrue(r.recurringLowVoltage)
    }
    @Test fun enteredCurrentLimitNeverInferredFromCapacity() {
        val p=day().map{it.copy(chargeA=45.0,dischargeA=0.0)}
        assertEquals(1440,run(p).aboveEnteredChargeLimitMinutes!!)
        assertNull(run(p,limits.copy(enteredChargeLimitA=null)).aboveEnteredChargeLimitMinutes)
        assertNull(run(p,limits.copy(warningV=null)).sustainedLowEvents)
        assertEquals(0,run(p.map{it.copy(dischargeA=10.0)}).coveredMinutes)
    }
    @Test fun invalidLimitsAndIncompleteDatesRefused() {
        assertNull(BatteryCareAnalysis.evaluate(day(),d,d,d,limits))
        assertNull(BatteryCareAnalysis.evaluate(day(),d,d,d.plusDays(1),limits.copy(capacityAh=Double.NaN)))
        assertNull(BatteryCareAnalysis.evaluate(day(),d,d,d.plusDays(1),limits.copy(warningV=80.0)))
    }
}
