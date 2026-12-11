package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate
import kotlin.math.abs

class InstallationReviewAnalysisTest {
    private val today=LocalDate.of(2026,12,9)
    private val dates=(1L..30L).map{today.minusDays(it)}
    private fun e(kwh:Double,minutes:Int=1440)=EnergyObservation(kwh,minutes,1440,1440-minutes)
    private fun d(date:LocalDate,solar:Double=10.0,load:Double=8.0)=
        PerformanceDay(date,e(solar),e(load),e(2.0),e(1.0),null,null,null)
    private fun w(date:LocalDate,rad:Double=18.0)=WeatherDay(date,rad,15.0,25.0,0.0,10.0,8.0,null,null,0)
    private fun review(days:List<PerformanceDay> = dates.map{d(it)},
        weather:List<WeatherDay> = dates.map{w(it)},from:LocalDate=today.minusDays(30))=
        InstallationReviewAnalysis.review(days,weather,today,4.0,3200.0,24.0,from)!!

    @Test fun exactDatedWeeklyAndThirtyDayPeriods(){
        val r=review()
        assertEquals(today.minusDays(7),r.week.from);assertEquals(today.minusDays(1),r.week.through)
        assertEquals(today.minusDays(14),r.previousWeek.from);assertEquals(today.minusDays(8),r.previousWeek.through)
        assertEquals(70.0,r.week.solar.observedKwh!!,0.0)
        assertEquals(56.0,r.week.output.observedKwh!!,0.0)
        assertEquals(300.0,r.month.solar.observedKwh!!,0.0)
        assertEquals(100.0,r.month.solar.coveragePct,0.0)
        assertEquals(30,r.month.solar.completeDays)
    }
    @Test fun absentHistoryAndMeasuredZeroAreDifferent(){
        val empty=review(emptyList())
        assertNull(empty.week.solar.observedKwh);assertEquals(0,empty.week.solar.coveredMinutes)
        val zero=review(listOf(d(today.minusDays(1),0.0,0.0)))
        assertEquals(0.0,zero.week.solar.observedKwh!!,0.0);assertEquals(1,zero.week.solar.completeDays)
        assertFalse(zero.demand.repeated)
    }
    @Test fun incompleteDuplicateInvalidAndFutureDaysDoNotFillGaps(){
        val a=d(today.minusDays(1)).copy(solar=e(1.0,720))
        val b=d(today.minusDays(2)).copy(solar=e(Double.NaN))
        val c=d(today.minusDays(3))
        val r=review(listOf(a,b,c,c,d(today),d(today.plusDays(1))))
        assertEquals(1.0,r.week.solar.observedKwh!!,0.0)
        assertEquals(720,r.week.solar.coveredMinutes)
        assertEquals(0,r.week.solar.completeDays)
    }
    @Test fun repeatedDemandComparedToEarlierSameWeekdays(){
        val r=review(dates.map{d(it,load=if(it>=today.minusDays(2))12.0 else 8.0)})
        assertEquals(7,r.demand.checkedDays);assertEquals(2,r.demand.examples.size)
        assertTrue(r.demand.repeated)
        assertTrue(r.demand.examples.all{it.reference==8.0 && it.referenceDays>=3})
        assertFalse(review(dates.map{d(it,load=if(it==today.minusDays(1))12.0 else 8.0)}).demand.repeated)
    }
    @Test fun demandRequiresCompleteDaysAndAbsoluteAndRelativeChange(){
        val incomplete=dates.map{date->d(date,load=12.0).let{
            if(date>=today.minusDays(7))it.copy(output=e(12.0,1439))else it
        }}
        assertEquals(0,review(incomplete).demand.checkedDays)
        assertFalse(review(dates.map{d(it,load=if(it>=today.minusDays(7))8.8 else 8.0)}).demand.repeated)
        assertFalse(review(dates.map{d(it,load=if(it>=today.minusDays(7))1.0 else 0.5)}).demand.repeated)
        assertEquals(0,review(from=today.minusDays(14)).demand.checkedDays)
    }
    @Test fun repeatedSolarYieldDeclineUsesAvailableArchiveAndEarlierConditions(){
        val last=today.minusDays(7)
        val wx=dates.filter{it<=last}.map{w(it)}
        val r=review(dates.map{d(it,solar=if(it in last.minusDays(1)..last)6.0 else 10.0)},wx)
        assertEquals(last,r.latestWeather);assertEquals(7,r.solar.checkedDays)
        assertTrue(r.solar.repeated);assertEquals(2,r.solar.examples.size)
        assertTrue(r.solar.examples.all{abs(it.reference-0.5)<1e-9 && abs(it.observed-0.3)<1e-9})
    }
    @Test fun differentConditionsOrStaleWeatherCannotCreateSolarFinding(){
        val last=today.minusDays(7)
        val wx=dates.filter{it<=last}.map{w(it)}
        val rows=dates.map{date->d(date,solar=if(date>=last.minusDays(6))4.0 else 10.0,
            load=if(date>=last.minusDays(6))20.0 else 8.0)}
        assertEquals(0,review(rows,wx).solar.checkedDays)
        assertEquals(0,review(weather=wx.filter{it.date<=today.minusDays(10)}).solar.checkedDays)
        assertEquals(0,review(weather=wx+wx).solar.checkedDays)
    }
    @Test fun partialSolarAndBatteryDataCannotEstablishComparableOperation(){
        val last=today.minusDays(7)
        val wx=dates.filter{it<=last}.map{w(it)}
        val rows=dates.map{date->d(date).let{
            if(date>=last.minusDays(6))it.copy(solar=e(1.0),batteryCharge=e(2.0,1439))else it
        }}
        assertEquals(0,review(rows,wx).solar.checkedDays)
        assertFalse(review(weather=emptyList()).solar.repeated)
    }
    @Test fun deterministicOrderingAndConfigurationBoundary(){
        val r=review()
        assertEquals(r,review(dates.reversed().map{d(it)},dates.reversed().map{w(it)}))
        val limited=review(from=today.minusDays(5))
        assertEquals(5,limited.month.output.completeDays)
        assertEquals(0,limited.demand.checkedDays)
        assertEquals(0,limited.solar.checkedDays)
        assertNull(InstallationReviewAnalysis.review(emptyList(),emptyList(),today,Double.NaN,3200.0,24.0,today))
    }
}
