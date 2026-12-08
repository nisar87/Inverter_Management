package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class WeatherPolicyTest {
    @Test fun tomorrowPlusFiveMoreDays() {
        val day=LocalDate.of(2026,12,9)
        assertEquals(6,WeatherPolicy.dates(day).size)
        assertEquals(day.plusDays(1),WeatherPolicy.dates(day).first())
        assertEquals(day.plusDays(6),WeatherPolicy.dates(day).last())
    }
    @Test fun expiredOrFutureWeatherIsNotCurrent() {
        val now=200_000_000L
        assertFalse(WeatherPolicy.usable(0,now))
        assertFalse(WeatherPolicy.usable(now+1,now))
        assertTrue(WeatherPolicy.usable(now-WeatherPolicy.MAX_AGE_MS,now))
        assertFalse(WeatherPolicy.usable(now-WeatherPolicy.MAX_AGE_MS-1,now))
        assertFalse(WeatherPolicy.fresh(now-WeatherPolicy.FRESH_AGE_MS-1,now))
    }
    @Test fun unknownRadiationIsNotSuggested() {
        val date=LocalDate.of(2026,12,9)
        val hours=listOf(WeatherHour(date.atTime(10,0),20.0,null,0.0,0.0),WeatherHour(date.atTime(11,0),20.0,550.0,0.0,0.0),WeatherHour(date.atTime(12,0),20.0,700.0,0.0,0.0))
        assertEquals(listOf(11,12),WeatherPolicy.sunnyHours(hours,date).map { it.time.hour })
    }
}
