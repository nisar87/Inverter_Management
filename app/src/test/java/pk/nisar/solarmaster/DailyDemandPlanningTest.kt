package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class DailyDemandPlanningTest {
    private val today = LocalDate.of(2026,12,9)
    private val end = MeterAccounting.startOf(today)/60_000
    private fun readings(days: Int, w: (Int) -> Double = { 500.0 }) =
        (0..days*1440).map { i -> DemandMinute(end-days*1440+i,w(i)) }
    private fun learn(rows: List<DemandMinute>, from: LocalDate=today.minusDays(28), now: Long=end) =
        DailyDemandPlanning.learn(rows,today,now,from,5000.0)

    @Test fun exactDailyEnergyAndHourlyBoundary() {
        val p=learn(readings(7))!!
        assertEquals(7,p.qualifiedDays)
        assertEquals(100.0,p.lowestCoveragePct,0.0)
        assertEquals(12.0,p.daily.typicalKwh,1e-9)
        assertEquals(0.5,p.hours[0].typicalKwh,1e-9)
        assertEquals(0.5,p.hours[23].typicalKwh,1e-9)
        assertEquals(today.plusDays(1),DailyDemandPlanning.tomorrow(p,today)!!.date)
    }
    @Test fun fewerThanSevenQualifiedDaysDoesNotForecast() {
        assertNull(learn(readings(6)))
        assertNull(learn(readings(7),today.minusDays(6)))
        assertNull(learn(readings(7).dropLast(7)))
    }
    @Test fun invalidAndDuplicateSamplesNeverBecomeObservedZero() {
        val all=readings(8)
        val minute=end-720
        val bad=all.map { if(it.minute in minute..minute+4) it.copy(watts=Double.NaN) else it }
        val p=learn(bad+DemandMinute(minute-1,500.0))!!
        assertEquals(7,p.qualifiedDays)
        assertEquals(12.0,p.daily.typicalKwh,1e-9)
    }
    @Test fun smallMissingIntervalWidensScenario() {
        val all=readings(7).filterNot { (end-it.minute)%1440 == 700L }
        val p=learn(all)!!
        assertTrue(p.daily.lowKwh < 12.0)
        assertEquals(12.0,p.daily.typicalKwh,1e-9)
        assertTrue(p.daily.highKwh > 12.0)
        assertTrue(p.lowestCoveragePct < 100)
    }
    @Test fun chronologicalValidationUsesOnlyEarlierTrainingAndCompleteTargets() {
        val rows=readings(12) { i -> if(i<7*1440) 500.0 else 1000.0 }
        val p=learn(rows)!!
        assertEquals(5,p.validationDays)
        // Boundary interpolation changes the seventh day slightly; its median is still 12 kWh.
        assertEquals(12.0,p.validationMaeKwh!!,1e-9)
        val q=learn(rows.filterNot { it.minute==end-720 })!!
        assertEquals(4,q.validationDays)
    }
    @Test fun futureAndUnqualifiedTodayAreNotTrainingData() {
        val rows=readings(7)
        assertEquals(learn(rows),learn(rows+DemandMinute(end+10,4000.0),now=end+20))
        assertNull(learn(rows,now=end-1))
        assertNull(DailyDemandPlanning.tomorrow(learn(rows)!!,today.plusDays(1)))
    }
    @Test fun observedZeroIsARealDemandValue() {
        val p=learn(readings(7){0.0})!!
        assertEquals(0.0,p.daily.typicalKwh,0.0)
        assertEquals(0.0,p.hours.sumOf { it.highKwh },0.0)
    }
    private fun solar(harvest: Double?, date: LocalDate=today.plusDays(1)): SolarDayPlan {
        val h=(0 until 24).map { i ->
            val t=date.atStartOfDay().plusHours(i.toLong())
            SolarPlanningHour(t,t.plusHours(1),if(i in 10..13) 800.0 else 0.0,
                if(i in 10..13) 2.0 else 0.0,harvest?.let { if(i in 10..13) it/4 else 0.0 },
                null,null,null)
        }
        return SolarDayPlan(h,null,8.0,harvest)
    }
    @Test fun hourlySolarGapIsNotDailyNetOrGridPrediction() {
        val d=DailyDemandPlanning.tomorrow(learn(readings(7))!!,today)!!
        val p=DailyDemandPlanning.compare(d,solar(8.0))!!
        assertEquals(7.2,p.solarAcKwh,1e-9)
        assertEquals(12.0,p.demandKwh,1e-9)
        // A solar-rich hour does not cover nighttime without a storage model.
        assertEquals(10.0,p.directSolarGapKwh,1e-9)
        assertEquals(20,p.hoursWithGap)
    }
    @Test fun uncalibratedOrMisalignedSolarDoesNotMakeComparison() {
        val d=DailyDemandPlanning.tomorrow(learn(readings(7))!!,today)!!
        assertNull(DailyDemandPlanning.compare(d,solar(null)))
        assertNull(DailyDemandPlanning.compare(d,solar(8.0,today)))
    }
}
