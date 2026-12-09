package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class WeatherArchiveViewTest {
    private val today=LocalDate.of(2026,12,9)
    private val now=MeterAccounting.startOf(today)+60_000
    private val site="synthetic-site"
    private fun day(d:LocalDate)=WeatherDay(d,10.0,10.0,20.0,0.0,10.0,5.0,null,null,0)
    private val rows=(1..20).reversed().map{day(today.minusDays(it.toLong()))}
    @Test fun onlyCompletedDaysInTrainingEpoch(){
        val v=WeatherArchiveView(site,now-1,rows+day(today)+day(today.plusDays(1)))
        val selected=v.select(site,now,today.minusDays(5))
        assertEquals(5,selected.size);assertEquals(today.minusDays(1),selected.last().date)
    }
    @Test fun revokedConsentForeignSiteFutureAndExpiredCacheAreRejected(){
        val v=WeatherArchiveView(site,now-1,rows)
        assertTrue(v.select(null,now,today.minusDays(30)).isEmpty())
        assertTrue(v.select("other",now,today.minusDays(30)).isEmpty())
        assertTrue(v.copy(fetchedAt=now+1).select(site,now,today.minusDays(30)).isEmpty())
        assertTrue(v.copy(fetchedAt=now-7L*86_400_000-1).select(site,now,today.minusDays(30)).isEmpty())
        assertEquals(20,v.copy(fetchedAt=now-7L*86_400_000).select(site,now,today.minusDays(30)).size)
    }
    @Test fun malformedDateSequenceCannotBecomeLearningEvidence(){
        val v=WeatherArchiveView(site,now-1,rows)
        assertTrue(v.copy(rows=rows+rows.last()).select(site,now,today.minusDays(30)).isEmpty())
        assertTrue(v.copy(rows=rows.reversed()).select(site,now,today.minusDays(30)).isEmpty())
        assertTrue(v.copy(rows=rows.filterIndexed{i,_->i!=5}).select(site,now,today.minusDays(30)).isEmpty())
    }
}
