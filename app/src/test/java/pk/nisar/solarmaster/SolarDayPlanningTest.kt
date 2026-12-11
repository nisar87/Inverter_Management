package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class SolarDayPlanningTest {
    private val day = LocalDate.of(2026, 12, 10)
    private val start = day.atStartOfDay()
    private fun hours(radiation: (Int) -> Double = { i -> if(i in 8..16) 500.0 else 0.0 }): List<WeatherHour> =
        (1..24).map { i -> WeatherHour(start.plusHours(i.toLong()), 22.0, radiation(i), 30.0, 0.0) }
    private fun prediction(rows: List<WeatherHour>, ref: Double? = 10.0, harvest: Double? = 8.0, learned: Int = 20): SolarPrediction {
        val weather = WeatherDay(day, rows.filter { it.time > start && it.time <= start.plusDays(1) }.sumOf { it.radiationWm2 ?: 0.0 } * 0.0036,
            10.0, 25.0, 0.0, 10.0, 9.0, null, null, 0)
        return SolarPrediction(day,ref,harvest,null,null,learned,weather)
    }
    @Test fun precedingHourAndMidnightAreCorrect() {
        val h = hours()
        val old = WeatherHour(start,10.0,1600.0,0.0,0.0)
        val p = SolarDayPlanning.plan(prediction(h),h + old)!!
        assertEquals(start,p.hours.first().startsAt)
        assertEquals(start.plusDays(1),p.hours.last().endsAt)
        assertEquals(10.0,p.hours.sumOf { it.referenceKwh!! },1e-9)
        assertEquals(8.0,p.hours.sumOf { it.harvestKwh!! },1e-9)
    }
    @Test fun strongestAdjacentWindowAndDeterministicTie() {
        val h = hours { i -> when(i) { 11,12,13 -> 900.0; 8,9 -> 600.0; else -> 0.0 } }
        val p = SolarDayPlanning.plan(prediction(h),h.reversed())!!
        val w = p.productiveWindow!!
        assertEquals(start.plusHours(10),w.startsAt)
        assertEquals(start.plusHours(12),w.endsAt)
        assertEquals(900.0,w.meanRadiationWm2,0.0)
        assertEquals(8.0*1800/3900,w.harvestKwh!!,1e-9)
    }
    @Test fun isolatedBrightHoursDoNotInventContinuousWindow() {
        val h = hours { i -> if(i==8 || i==12) 900.0 else 0.0 }
        assertNull(SolarDayPlanning.plan(prediction(h),h)!!.productiveWindow)
    }
    @Test fun gapsDuplicatesAndInvalidIrradianceAreNotInterpolated() {
        val h = hours(); val p = prediction(h)
        assertNull(SolarDayPlanning.plan(p,h.dropLast(1)))
        assertNull(SolarDayPlanning.plan(p,h+h[5]))
        assertNull(SolarDayPlanning.plan(p,h.mapIndexed { i,x -> if(i==10) x.copy(radiationWm2=Double.NaN) else x }))
        assertNull(SolarDayPlanning.plan(p,h.mapIndexed { i,x -> if(i==10) x.copy(radiationWm2=-1.0) else x }))
    }
    @Test fun inconsistentDailyAndHourlyWeatherIsRejected() {
        val h = hours(); val p = prediction(h)
        assertNull(SolarDayPlanning.plan(p.copy(weather=p.weather.copy(radiationMj=1.0)),h))
    }
    @Test fun unknownHarvestStaysUnknownAndReferenceIsSeparate() {
        val h = hours()
        val p = SolarDayPlanning.plan(prediction(h,harvest=8.0,learned=3),h)!!
        assertNull(p.harvestKwh)
        assertTrue(p.hours.all { it.harvestKwh==null })
        assertNotNull(p.productiveWindow!!.referenceKwh)
        assertNull(p.productiveWindow!!.harvestKwh)
    }
    @Test fun measuredZeroForecastAndMissingEnergyDiffer() {
        val h = hours { 0.0 }
        val p = SolarDayPlanning.plan(prediction(h,ref=0.0,harvest=null),h)!!
        assertEquals(0.0,p.hours.sumOf { it.referenceKwh!! },0.0)
        assertNull(p.harvestKwh)
        assertNull(p.productiveWindow)
        assertNull(SolarDayPlanning.plan(prediction(h,ref=10.0,harvest=null),h))
    }
    @Test fun malformedOptionalWeatherDoesNotBecomeZero() {
        val h = hours().map { it.copy(temperatureC=Double.POSITIVE_INFINITY,cloudPct=101.0,rainMm=-1.0) }
        val p = SolarDayPlanning.plan(prediction(h),h)!!
        assertTrue(p.hours.all { it.temperatureC==null && it.cloudPct==null && it.rainMm==null })
    }
}
