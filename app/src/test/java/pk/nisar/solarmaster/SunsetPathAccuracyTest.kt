package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class SunsetPathAccuracyTest {
    private val day=LocalDate.of(2026,12,9)
    private val start=MeterAccounting.startOf(day)/60_000+15*60
    private val end=start+120
    private val now=start*60_000
    private fun outlook(from:Long=start,to:Long=end)=SunsetReadiness(from,to,55.0,70.0,90.0,60.0,80.0,110.0,
        SunsetFeasibility.UNCERTAIN,(1L..3L).map{SunsetAnalog(day.minusDays(it),it*10.0,it*2.0,55.0,70.0,90.0)})
    private fun issue(o:SunsetReadiness?=outlook(),at:Long=now)=SunsetPathAccuracy.record(emptyList(),o,at)
    private fun data(c:Double=12.0,d:Double=0.0)= (start..end).map{BatteryMinute(it,24.0,c,d,50.0)}
    private fun score(rows:List<BatteryMinute> = data(),at:Long=end+2)=
        SunsetPathAccuracy.score(issue(),rows,24.0,at)
    @Test fun firstIssuePerLeadBucketCannotBeReplaced(){
        val rows=issue();assertEquals(1,rows.size)
        assertEquals(SunsetLead.MEDIUM,rows.single().lead)
        assertEquals(ThroughputBand(10.0,20.0,30.0),rows.single().charge)
        val same=outlook().copy(analogs=outlook().analogs.map{it.copy(chargeAh=100.0)})
        assertEquals(rows,SunsetPathAccuracy.record(rows,same,now))
        val short=outlook(start+60,end)
        val second=SunsetPathAccuracy.record(rows,short,(start+60)*60_000)
        assertEquals(2,second.size);assertEquals(SunsetLead.SHORT,second.last().lead)
    }
    @Test fun malformedStaleAndFutureIssuesAreRefused(){
        assertTrue(issue(outlook(start-3)).isEmpty())
        assertTrue(issue(outlook(start+1)).isEmpty())
        assertTrue(issue(at=end*60_000).isEmpty())
        assertTrue(issue(outlook().copy(analogs=outlook().analogs.take(2))).isEmpty())
        assertTrue(issue(outlook().copy(analogs=outlook().analogs+outlook().analogs.first())).isEmpty())
        assertTrue(issue(outlook().copy(analogs=outlook().analogs.map{it.copy(chargeAh=Double.NaN)})).isEmpty())
        assertEquals(issue(),SunsetPathAccuracy.record(issue(),outlook(),now-60_000))
    }
    @Test fun scoreSeparateChargeAndDischargeAgainstIntegratedCurrent(){
        val s=score().scores.single()
        assertEquals(1,s.count)
        assertEquals(4.0,s.chargeMaeAh,1e-9);assertEquals(-4.0,s.chargeBiasAh,1e-9)
        assertEquals(4.0,s.dischargeMaeAh,1e-9);assertEquals(4.0,s.dischargeBiasAh,1e-9)
        assertEquals(1,s.chargeInside);assertEquals(0,s.dischargeInside)
    }
    @Test fun measuredZeroRemainsAValidActual(){
        val s=score(data(0.0,0.0)).scores.single()
        assertEquals(20.0,s.chargeMaeAh,1e-9);assertEquals(4.0,s.dischargeMaeAh,1e-9)
    }
    @Test fun incompleteDuplicateOrInvalidActualsAreNotScored(){
        val rows=data()
        for(bad in listOf(rows.dropLast(1),rows+rows[10],rows.map{if(it.minute==start+1)it.copy(chargeA=null)else it},
            rows.map{it.copy(volts=Double.NaN)},rows.map{it.copy(dischargeA=5.0)})){
            val s=score(bad);assertEquals(1,s.unscored);assertTrue(s.scores.isEmpty())
        }
    }
    @Test fun doNotScoreUntilTargetHasElapsed(){
        assertEquals(0,score(at=end).elapsed)
        assertEquals(0,score(at=end+1).elapsed)
        assertEquals(1,score(at=end+2).elapsed)
    }
    @Test fun vendorSocIsNeverUsedAndOrderingIsDeterministic(){
        assertEquals(score(),score(data().reversed().map{it.copy(reportedPct=null)}))
    }
    @Test fun expiredOrCorruptDuplicateIssuanceIsNotScored(){
        assertEquals(0,score(at=end+15*1440L).issued)
        val s=SunsetPathAccuracy.score(issue()+issue(),data(),24.0,end+2)
        assertEquals(0,s.elapsed)
    }
}
