package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class HistoricalPerformanceTest {
    private val day=LocalDate.of(2026,12,1)
    private val start=MeterAccounting.startOf(day)/60_000
    private val today=day.plusDays(1)
    private fun points()=(start..start+1440).map { PerformanceMinute(it,1000.0,500.0,24.0,10.0,0.0) }
    private fun analysis(points: List<PerformanceMinute>, through: LocalDate=day, today: LocalDate=this.today) =
        HistoricalPerformance.analyze(points,day,through,today,4800.0,4800.0,24.0)!!

    @Test fun exactMidnightBoundaryAndSeparateEnergyFlows() {
        val a=analysis(points())
        assertEquals(1440,a.solar.coveredMinutes)
        assertEquals(24.0,a.solar.kwh!!,1e-8)
        assertEquals(12.0,a.output.kwh!!,1e-8)
        assertEquals(5.76,a.batteryCharge.kwh!!,1e-8)
        assertEquals(0.0,a.batteryDischarge.kwh!!,1e-8)
        assertTrue(a.solar.complete)
        assertEquals(1000.0,a.peakSolarW!!,1e-8)
    }

    @Test fun gapsAndDuplicatesNotZeroOrBridged() {
        val p=points().filterNot { it.minute in start+20..start+24 }+
            PerformanceMinute(start+60,4000.0,300.0,24.0,10.0,0.0)
        val a=analysis(p)
        assertEquals(1432,a.solar.coveredMinutes)
        assertEquals(6,a.solar.largestMissingRun)
        assertFalse(a.solar.nearComplete)
        assertEquals(1432.0/60,a.solar.kwh!!,1e-8)
    }

    @Test fun missingAndInvalidChannelsAreIndependent() {
        val a=analysis(points().map { it.copy(pvW=null,dischargeA=9.0) })
        assertNull(a.solar.kwh)
        assertNull(a.batteryCharge.kwh)
        assertNull(a.batteryDischarge.kwh)
        assertEquals(12.0,a.output.kwh!!,1e-8)
        assertEquals(24.0,a.minBatteryV!!,1e-8)
        assertNull(analysis(emptyList()).output.kwh)
    }

    @Test fun noExtraBoundaryEnergyAndCurrentDayExcluded() {
        val a=analysis(points(),day.plusDays(1),day.plusDays(2))
        assertEquals(24.0,a.solar.kwh!!,1e-8)
        assertNull(a.days.last().solar.kwh)
        assertEquals(2880,a.solar.expectedMinutes)
        assertEquals(50.0,a.solar.coveragePct,1e-8)
        assertNull(HistoricalPerformance.analyze(points(),day,today,today,4800.0,4800.0,24.0))
    }
}
