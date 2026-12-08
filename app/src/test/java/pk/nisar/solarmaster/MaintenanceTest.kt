package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate
import java.time.ZoneId

class MaintenanceTest {
    private val today = LocalDate.of(2026,12,10)

    @Test fun initialNeverInventsCompletion() {
        for (task in MaintenanceTask.values()) {
            val p = MaintenancePolicy.initial(task, today.plusDays(1))
            assertNull(p.lastChecked); assertNull(p.outcome)
            assertEquals(today.plusDays(1), p.due)
        }
    }
    @Test fun actualInspectionStartsNextIntervalAndServiceShortensIt() {
        val p = MaintenancePolicy.initial(MaintenanceTask.WATER, today.minusDays(2))
        assertEquals(today.plusDays(7), MaintenancePolicy.completed(p,today,MaintenanceOutcome.CHECKED).due)
        assertEquals(today.plusDays(3), MaintenancePolicy.completed(p,today,MaintenanceOutcome.SERVICED).due)
        assertEquals(today, MaintenancePolicy.completed(p,today,MaintenanceOutcome.ATTENTION).due)
    }
    @Test fun intervalDoesNotPostponeOverdueTask() {
        val p = MaintenancePolicy.initial(MaintenanceTask.WATER,today.minusDays(2))
        assertEquals(p.due, MaintenancePolicy.interval(p,3,today).due)
    }
    @Test fun chargeExposureCanOnlyBringWaterInspectionForward() {
        val p = MaintenancePolicy.completed(MaintenancePolicy.initial(MaintenanceTask.WATER,today),today.minusDays(4),MaintenanceOutcome.CHECKED)
        assertEquals(today, MaintenancePolicy.advanceForCharge(p,today,ChargeTrend(100.0,50.0),230.0).due)
        assertEquals(p, MaintenancePolicy.advanceForCharge(p,today,null,230.0))
        assertEquals(p, MaintenancePolicy.advanceForCharge(p,today,ChargeTrend(51.0,50.0),230.0))
        val filter = p.copy(task=MaintenanceTask.FILTER)
        assertEquals(filter, MaintenancePolicy.advanceForCharge(filter,today,ChargeTrend(100.0,50.0),230.0))
        val due = p.copy(due=today.minusDays(1))
        assertEquals(due, MaintenancePolicy.advanceForCharge(due,today,ChargeTrend(100.0,50.0),230.0))
    }
    @Test fun integratesOnlyAdjacentKnownMinutesAndDoesNotCrossMidnight() {
        val m = MeterAccounting.startOf(today)/60000
        val d = MaintenancePolicy.chargeDays(listOf(ChargeMinute(m,60.0),ChargeMinute(m+1,60.0),ChargeMinute(m+3,60.0),ChargeMinute(m+4,null)))
        assertEquals(1.0,d.single().ah,1e-8)
        assertEquals(1,d.single().coveredMinutes)
        assertFalse(d.single().usable)
    }
    @Test fun trendRequiresRecentAndReferenceCoverage() {
        val days = (1L..10L).map { ChargeDay(today.minusDays(it),if(it<=3) 100.0 else 50.0,1440) }
        assertTrue(MaintenancePolicy.chargeTrend(days,today)!!.unusuallyHigh(230.0))
        assertNull(MaintenancePolicy.chargeTrend(days.drop(1),today))
        assertNull(MaintenancePolicy.chargeTrend(days.map { it.copy(coveredMinutes=400) },today))
    }
    @Test fun liveReportTimesAndChargeAreValidated() {
        val zone = ZoneId.of("Asia/Karachi")
        val expected = today.atTime(6,6).atZone(zone).toInstant().toEpochMilli()
        assertEquals(expected, VendorObservation.timestampMs("Update: 06:06 10-Dec-26",zone))
        assertNull(VendorObservation.timestampMs("06:06 31-Nov-26",zone))
        assertNull(VendorObservation.timestampMs("unknown",zone))
        assertEquals(12.5, VendorObservation.chargeAmps("12.5 A")!!,0.0)
        for (v in listOf("bad","NaN","-1","", "5000","12Afoo")) assertNull(VendorObservation.chargeAmps(v))
    }
}
