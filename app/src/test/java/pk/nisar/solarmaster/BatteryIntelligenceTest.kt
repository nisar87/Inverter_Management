package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class BatteryIntelligenceTest {
    private val key="test-bank"
    private fun points(n:Int,charge:Double=0.0,discharge:Double=10.0) =
        (0..n).map { BatteryMinute(1000L+it,24.0,charge,discharge,50.0) }
    private val anchor=BatteryAnchor(1000,100.0,key)

    @Test fun seriesBankUsesOneBatteryAhAndNotReportedPercentage() {
        val result=BatteryIntelligence.estimate(anchor,points(60),230.0,key,1060)!!
        assertEquals(100.0-1000.0/230.0,result.percent,0.0001)
        assertTrue(result.lowPct<result.percent && result.highPct>=result.percent)
        assertNull(BatteryIntelligence.estimate(null,points(60),230.0,key,1060))
        assertNull(BatteryIntelligence.estimate(anchor,points(60),230.0,"changed",1060))
    }
    @Test fun gapsInvalidCurrentsAndOldDataInvalidateReserve() {
        val p=points(60)
        assertNull(BatteryIntelligence.estimate(anchor,p.filter { it.minute!=1030L },230.0,key,1060))
        assertNull(BatteryIntelligence.estimate(anchor,p.map { if(it.minute==1030L) it.copy(dischargeA=null) else it },230.0,key,1060))
        assertNull(BatteryIntelligence.estimate(anchor,p,230.0,key,1063))
        assertNull(BatteryIntelligence.estimate(anchor,points(60,10.0,10.0),230.0,key,1060))
        assertNull(BatteryIntelligence.estimate(anchor,p,Double.NaN,key,1060))
    }
    @Test fun voltageRecoveryDoesNotResetSoc() {
        val p=listOf(BatteryMinute(1000,21.1,0.0,139.0,0.0),BatteryMinute(1001,24.7,0.0,0.0,42.0))
        val event=BatteryIntelligence.recoveries(p,230.0,24.0).single()
        assertEquals(42.0,event.reportedJump!!,0.0)
        val r=BatteryIntelligence.estimate(anchor,p,230.0,key,1001)!!
        assertTrue(r.percent<100.0)
        assertTrue(r.percent>98.0)
        assertTrue(BatteryIntelligence.recoveries(p.map { it.copy(chargeA=50.0) },230.0,24.0).isEmpty())
    }
    @Test fun exposureDoesNotFillMissingMinutes() {
        val p=points(60).filter { it.minute!=1030L }
        val day=BatteryIntelligence.exposure(p,22.0).single()
        assertEquals(58,day.coveredMinutes)
        assertEquals(58.0*10/60,day.dischargeAh,0.0001)
    }
    @Test fun backupRequiresStableCurrentAndReserveAnchor() {
        val p=points(60)
        val r=BatteryIntelligence.estimate(anchor,p,230.0,key,1060)!!
        val backup=BatteryIntelligence.backup(r,p,230.0,45.0,1060)!!
        assertTrue(backup.lowHours>0 && backup.highHours>=backup.lowHours)
        assertNull(BatteryIntelligence.backup(null,p,230.0,45.0,1060))
        assertNull(BatteryIntelligence.backup(r,p.dropLast(1)+p.last().copy(dischargeA=40.0),230.0,45.0,1060))
    }
}
