package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate
import java.time.LocalDateTime

class CalibrationSeedTest {
    private fun days(month: Int, n: Int, forecast: Double, actual: Double) =
        (1..n).map { SeedDay(LocalDate.of(2026, month, it), forecast, actual) }
    private fun score(kind: ForecastKind, count: Int, mae: Double) =
        ForecastScore(1, kind, count, mae, mae, 0.0, 0.0, 100.0, count, 0, 0)
    private fun summary(vararg s: ForecastScore) = ForecastAccuracySummary(s.sumOf { it.count }, s.sumOf { it.count }, 0, s.toList())

    @Test fun thinDataIsShrunkTowardOne() {
        val f = CalibrationSeed.monthlyFactors(days(6, 2, 10.0, 5.0))[6]!!
        assertEquals(1.0 + (-0.5) * (2.0 / 12.0), f, 1e-9)
        val many = CalibrationSeed.monthlyFactors(days(6, 30, 10.0, 5.0))[6]!!
        assertTrue(many < f && many >= 0.5)
    }
    @Test fun boundsAndInvalidDaysAreHandled() {
        val low = CalibrationSeed.monthlyFactors(days(1, 28, 10.0, 0.0))[1]!!
        assertTrue(low >= 0.5)
        val bad = days(2, 3, 10.0, 9.0) + SeedDay(LocalDate.of(2026, 2, 20), Double.NaN, 5.0) +
            SeedDay(LocalDate.of(2026, 2, 21), 0.1, 5.0) + SeedDay(LocalDate.of(2026, 2, 22), 10.0, -1.0)
        val m = CalibrationSeed.monthlyFactors(bad)
        assertEquals(CalibrationSeed.monthlyFactors(days(2, 3, 10.0, 9.0)), m)
        assertTrue(CalibrationSeed.monthlyFactors(emptyList()).isEmpty())
    }
    @Test fun tableParsingDropsInvalidEntries() {
        val t = CalibrationSeed.parseTable("1=0.9, 2:1.1;13=1.0,3=2.0,4=abc,5=NaN,junk,6=0.5")
        assertEquals(mapOf(1 to 0.9, 2 to 1.1, 6 to 0.5), t)
        assertTrue(CalibrationSeed.parseTable("").isEmpty())
        assertEquals(t, CalibrationSeed.parseTable(CalibrationSeed.formatTable(t)))
    }
    @Test fun seedAppliesOnlyWithoutLearnedCalibration() {
        val today = LocalDate.of(2026, 12, 9)
        val wx = WeatherDay(today.plusDays(1), 18.0, null, null, null, null, null, null, null, null)
        val plain = SolarForecast.predict(wx, 3.2, null, today)
        assertNull(plain.harvestKwh)
        val seeded = SolarForecast.predict(wx, 3.2, null, today, mapOf(12 to 0.8))
        assertEquals(plain.referenceKwh!! * 0.8, seeded.harvestKwh!!, 1e-9)
        assertNull(SolarForecast.predict(wx, 3.2, null, today, mapOf(12 to 9.0)).harvestKwh)
        val cal = Calibration(0.5, 20, 5, 0.0)
        assertEquals(SolarForecast.predict(wx, 3.2, cal, today).harvestKwh!!, SolarForecast.predict(wx, 3.2, cal, today, mapOf(12 to 0.8)).harvestKwh!!, 1e-9)
    }
    @Test fun hourlyRadiationFillsOnlyMissingDailyValue() {
        val day = LocalDate.of(2026, 12, 10)
        val hrs = (0..23).map { WeatherHour(day.atTime(it, 0), null, null, null, null, 100.0, 38.0) }
        val mj = SolarForecast.hourlyRadiationMj(hrs, day)!!
        assertEquals(24 * 138.0 * 3600 / 1e6, mj, 1e-9)
        val missing = WeatherDay(day, null, null, null, null, null, null, null, null, null)
        assertEquals(mj, SolarForecast.withHourlyRadiation(missing, hrs).radiationMj!!, 1e-9)
        val present = missing.copy(radiationMj = 10.0)
        assertEquals(10.0, SolarForecast.withHourlyRadiation(present, hrs).radiationMj!!, 1e-9)
        assertNull(SolarForecast.hourlyRadiationMj(hrs.drop(1), day))
        assertNull(SolarForecast.hourlyRadiationMj(hrs.map { it.copy(diffuseWm2 = null) }, day))
        assertNull(SolarForecast.hourlyRadiationMj(hrs.map { it.copy(directWm2 = -5.0) }, day))
        assertSame(missing, SolarForecast.withHourlyRadiation(missing, hrs.take(3)))
    }
    @Test fun calibratedPreferredOnlyAfterBeatingReference() {
        val good = summary(score(ForecastKind.CALIBRATED, 6, 1.0), score(ForecastKind.REFERENCE, 6, 2.0))
        assertTrue(ForecastChoice.calibratedBeatsReference(good))
        assertEquals(8.0, ForecastChoice.chooseKwh(8.0, 6.0, good)!!, 0.0)
        val worse = summary(score(ForecastKind.CALIBRATED, 6, 3.0), score(ForecastKind.REFERENCE, 6, 2.0))
        assertEquals(6.0, ForecastChoice.chooseKwh(8.0, 6.0, worse)!!, 0.0)
        val tie = summary(score(ForecastKind.CALIBRATED, 6, 2.0), score(ForecastKind.REFERENCE, 6, 2.0))
        assertFalse(ForecastChoice.calibratedBeatsReference(tie))
        val thin = summary(score(ForecastKind.CALIBRATED, 2, 0.1), score(ForecastKind.REFERENCE, 6, 2.0))
        assertFalse(ForecastChoice.calibratedBeatsReference(thin))
        assertFalse(ForecastChoice.calibratedBeatsReference(summary(score(ForecastKind.CALIBRATED, 9, 0.1))))
        assertEquals(6.0, ForecastChoice.chooseKwh(8.0, 6.0, null)!!, 0.0)
        assertEquals(8.0, ForecastChoice.chooseKwh(8.0, null, null)!!, 0.0)
        assertNull(ForecastChoice.chooseKwh(null, null, good))
    }
}
