package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class SolarForecastTest {
    private val today = LocalDate.of(2026,12,9)
    private fun weather(d: LocalDate, radiation: Double? = 18.0) =
        WeatherDay(d,radiation,8.0,20.0,0.0,10.0,7.0,null,null,0)

    @Test fun referenceUsesMjPerSquareMeterNotWattHours() {
        val p = SolarForecast.predict(weather(today.plusDays(1)),3.2,null,today)
        assertEquals(12.0,p.referenceKwh!!,1e-8)
        assertNull(p.harvestKwh)
        assertNull(p.lowKwh)
        assertNull(SolarForecast.predict(weather(today,null),3.2,null,today).referenceKwh)
    }

    @Test fun rejectsInvalidSiteAndRadiation() {
        assertFalse(SolarSite(Double.NaN,72.0,3.2).valid)
        assertFalse(SolarSite(33.0,181.0,3.2).valid)
        assertNull(SolarForecast.rawReference(weather(today,-1.0),3.2))
        assertNull(SolarForecast.rawReference(weather(today,Double.NaN),3.2))
    }

    @Test fun fullMinuteCoverageAndKnownGaps() {
        val start = MeterAccounting.startOf(today)/60000
        val all = (0L..1439L).map { PvMinute(start+it,1000.0) }
        val full = SolarForecast.harvestDays(all,3.2).single()
        assertEquals(1439.0/60.0,full.kwh,1e-6)
        assertTrue(full.usable)
        val gap = SolarForecast.harvestDays(all.filter { it.minute !in start+500..start+520 },3.2).single()
        assertFalse(gap.usable)
        val invalid = SolarForecast.harvestDays(all.map { it.copy(watts=Double.NaN) },3.2).single()
        assertFalse(invalid.usable); assertEquals(0,invalid.coveredMinutes)
    }

    @Test fun learningRequiresFifteenMatchingCompletePastDays() {
        val days = (1L..20L).map { HarvestDay(today.minusDays(it),8.0,1439,0) }
        val wx = days.map { weather(it.date) }
        assertNull(SolarForecast.calibrate(days.take(14),wx,3.2,today))
        assertNull(SolarForecast.calibrate(days,wx.take(14),3.2,today))
        val learned = SolarForecast.calibrate(days,wx,3.2,today)!!
        assertEquals(20,learned.days)
        assertEquals(5,learned.validationDays)
        assertEquals(0.5,learned.factor,1e-8)
        assertEquals(0.0,learned.validationMaeKwh!!,1e-8)
        val estimate = SolarForecast.predict(weather(today.plusDays(1)),3.2,learned,today)
        assertEquals(8.0,estimate.harvestKwh!!,1e-8)
        assertTrue(estimate.lowKwh!! < 8.0 && estimate.highKwh!! > 8.0)
        val later = SolarForecast.predict(weather(today.plusDays(6)),3.2,learned,today)
        assertTrue(later.highKwh!! > estimate.highKwh!!)
    }

    @Test fun incompleteAndFutureDataAreNotTrainingDays() {
        val days = (1L..16L).map { HarvestDay(today.minusDays(it),8.0,1439,0) }
        val changed = days.take(14) + days[14].copy(coveredMinutes=200) + HarvestDay(today,8.0,1439,0)
        assertNull(SolarForecast.calibrate(changed,changed.map { weather(it.date) },3.2,today))
    }
}
