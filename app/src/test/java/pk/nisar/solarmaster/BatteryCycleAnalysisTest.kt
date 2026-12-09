package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class BatteryCycleAnalysisTest {
    private val first=30_000L
    private val key="a".repeat(64)
    private fun refs(n:Int)=(0..n).map{first+it*360}
    private fun samples(n:Int,charge:Double=20.0,discharge:Double=15.0):List<BatteryMinute> =
        (0..n*360).map { i->
            val slot=i%360
            BatteryMinute(first+i,24.0,if(slot in 181..359)charge else 0.0,
                if(slot in 1..179)discharge else 0.0,if(slot<180)3.0 else 100.0)
        }
    private fun review(rows:List<BatteryMinute>,r:List<Long> = refs(3),now:Long=r.last())=
        BatteryCycleAnalysis.review(r,rows,24.0,100.0,now)!!
    @Test fun ownerReferenceLedgerIsBoundedIdempotentAndProfileSpecific(){
        val a=BatteryReferenceLedger.append("",key,first)!!
        assertEquals(a,BatteryReferenceLedger.append(a,key,first))
        assertNull(BatteryReferenceLedger.append(a,key,first-1))
        assertNull(BatteryReferenceLedger.append("damaged",key,first))
        val other=BatteryReferenceLedger.append(a,"b".repeat(64),first+360)!!
        assertEquals(listOf(first+360),BatteryReferenceLedger.decode(other)!!.minutes)
        var value=a
        for(i in 1..40)value=BatteryReferenceLedger.append(value,key,first+i)!!
        assertEquals(32,BatteryReferenceLedger.decode(value)!!.minutes.size)
    }
    @Test fun exactMeasuredEnergyAndThreeComparableCycles(){
        val r=review(samples(3))
        assertEquals(3,r.cycles.size)
        assertEquals(59.6666666667,r.cycles.first().chargeAh,1e-8)
        assertEquals(44.75,r.cycles.first().dischargeAh,1e-8)
        assertEquals(1.432,r.cycles.first().chargeKwh,1e-8)
        assertEquals(1.074,r.cycles.first().dischargeKwh,1e-8)
        assertEquals(0.75,r.typicalRatio!!,1e-8)
    }
    @Test fun fewerThanThreeCyclesNeverProducesAggregate(){
        val r=review(samples(1),refs(1))
        assertEquals(1,r.cycles.size)
        assertNull(r.typicalRatio)
    }
    @Test fun missingDuplicateOrInvalidDataInvalidatesOnlyAffectedCycle(){
        val all=samples(3)
        for(bad in listOf(all.filter{it.minute!=first+50},all+all[50],
            all.map{if(it.minute==first+50)it.copy(volts=Double.NaN)else it})){
            val r=review(bad)
            assertEquals(2,r.cycles.size)
            assertEquals(1,r.excluded[CycleExclusion.MISSING_DATA])
            assertNull(r.typicalRatio)
        }
    }
    @Test fun endpointConditionsAndLowThroughputAreNotAssumedComparable(){
        val r=review(samples(1).map{if(it.minute==first)it.copy(volts=26.0)else it},refs(1))
        assertEquals(1,r.excluded[CycleExclusion.REFERENCE_CONDITIONS])
        val low=review(samples(1,0.1,0.1),refs(1))
        assertEquals(1,low.excluded[CycleExclusion.LOW_THROUGHPUT])
    }
    @Test fun excessRecoveryIsFlaggedNotCappedOrExcludedFromAggregate(){
        val r=review(samples(3,15.0,20.0))
        assertEquals(3,r.cycles.size)
        assertEquals(3,r.inconsistentCycles)
        assertTrue(r.cycles.all{it.dischargeKwh>it.chargeKwh && it.apparentEnergyRatio==null})
        assertNull(r.typicalRatio)
    }
    @Test fun durationAndClockGuards(){
        val short=review(samples(1),listOf(first,first+30))
        assertEquals(1,short.excluded[CycleExclusion.DURATION])
        assertNull(BatteryCycleAnalysis.review(refs(1),samples(1),24.0,100.0,first))
        assertNull(BatteryCycleAnalysis.review(refs(1).reversed(),samples(1),24.0,100.0,first+360))
        assertNull(BatteryCycleAnalysis.review(refs(1),samples(1),Double.NaN,100.0,first+360))
        assertTrue(review(samples(1),refs(1),first+20_600).cycles.isEmpty())
    }
    @Test fun vendorPercentageNeverParticipates(){
        assertEquals(review(samples(3)),review(samples(3).map{it.copy(reportedPct=null)}))
    }
}
