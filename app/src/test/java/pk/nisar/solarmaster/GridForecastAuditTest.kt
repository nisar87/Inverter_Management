package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class GridForecastAuditTest {
    private val today=LocalDate.of(2026,12,9)
    private val now=MeterAccounting.startOf(today)+3600_000
    private val band=GridUseBand(4.0,6.0,8.0)
    private val adjusted=GridUseBand(3.0,5.0,9.0)
    private fun forecast(date:LocalDate=today,b:GridUseBand=band,w:GridUseBand?=adjusted)=
        GridUseForecast(14,date.minusDays(1),(1L..6L).map{GridUsePrediction(date.plusDays(it),b,w)},null,14)
    private fun record(f:GridUseForecast?=forecast(),at:Long=now,wx:Long?=now)=
        GridForecastAudit.record(emptyList(),f,at,wx)
    @Test fun firstIssuedPredictionAndItsBaselineAreNeverReplaced(){
        val rows=record()
        assertEquals(6,rows.size)
        val later=GridForecastAudit.record(rows,forecast(b=GridUseBand(1.0,1.0,1.0)),now+60_000,now)
        assertEquals(rows,later)
        val next=GridForecastAudit.record(rows,forecast(today.plusDays(1)),now+86_400_000,now+86_400_000)
        assertEquals(12,next.size)
        assertTrue(next.containsAll(rows))
        assertEquals(2,next.count{it.date==today.plusDays(2)})
    }
    @Test fun missingOrStaleWeatherRecordsBaselineOnly(){
        for(wx in listOf(null,now-WeatherPolicy.FRESH_AGE_MS-1,now+1)){
            val rows=record(wx=wx)
            assertEquals(6,rows.size)
            assertTrue(rows.all{it.weather==null && it.weatherAt==null && it.baseline==band})
        }
    }
    @Test fun onlyFutureTargetsAndQualifiedForecastsCanBeRecorded(){
        assertTrue(record(forecast(today.minusDays(6))).isEmpty())
        assertTrue(record(forecast().copy(qualifiedDays=6)).isEmpty())
        assertTrue(record(forecast().copy(lastQualified=today.minusDays(4))).isEmpty())
        val bad=forecast().predictions.first()
        assertEquals(5,record(forecast().copy(predictions=forecast().predictions+bad)).size)
        assertTrue(record(forecast(b=GridUseBand(0.0,Double.NaN,5.0))).isEmpty())
    }
    @Test fun clockRollbackOrCorruptLedgerCannotRewriteHistory(){
        val rows=record()
        assertEquals(rows,GridForecastAudit.record(rows,forecast(),now-1,now-1))
        assertEquals(rows+rows.first(),GridForecastAudit.record(rows+rows.first(),forecast(),now+1,now))
    }
    @Test fun exactActualAndSameTargetPairedModelComparison(){
        val rows=record()
        val day=today.plusDays(1)
        val summary=GridForecastAudit.score(rows,listOf(GridUseDay(day,500.0,500.0,500.0)),day.plusDays(1))
        assertEquals(1,summary.completed);assertEquals(0,summary.unscored)
        val s=summary.scores.single()
        assertEquals(1,s.lead);assertEquals(1,s.pairedCount)
        assertEquals(0.0,s.selected.maeHigh,0.0)
        assertEquals(1.0,s.pairedBaseline!!.maeLow,0.0)
        assertEquals(0.0,s.pairedWeather!!.maeHigh,0.0)
        assertEquals(1,s.selectedRange.inside)
    }
    @Test fun uncertainActualProducesErrorBoundsAndAmbiguousRange(){
        val rows=record(forecast(b=GridUseBand(4.0,5.0,5.2),w=null))
        val day=today.plusDays(1)
        val s=GridForecastAudit.score(rows,listOf(GridUseDay(day,480.0,510.0,550.0)),day.plusDays(1)).scores.single()
        assertEquals(0.0,s.selected.maeLow,1e-9)
        assertEquals(0.5,s.selected.maeHigh,1e-9)
        assertEquals(-0.5,s.selected.biasLow,1e-9);assertEquals(0.2,s.selected.biasHigh,1e-9)
        assertEquals(1,s.selectedRange.ambiguous);assertEquals(0,s.pairedCount)
        assertNull(s.pairedWeather)
    }
    @Test fun zeroMeasuredConsumptionCountsAndOutsideRangeIsNotHidden(){
        val day=today.plusDays(1)
        val s=GridForecastAudit.score(record(),listOf(GridUseDay(day,0.0,0.0,0.0)),day.plusDays(1)).scores.single()
        assertEquals(5.0,s.selected.maeLow,0.0);assertEquals(5.0,s.selected.biasHigh,0.0)
        assertEquals(1,s.selectedRange.outside)
    }
    @Test fun missingDuplicateFutureAndInvalidActualsRemainUnscored(){
        val day=today.plusDays(1)
        val good=GridUseDay(day,500.0,500.0,500.0)
        assertEquals(0,GridForecastAudit.score(record(),listOf(good),day).completed)
        for(a in listOf(emptyList(),listOf(good,good),listOf(good.copy(upper=Double.NaN)),
            listOf(good.copy(upper=601.0)))){
            val r=GridForecastAudit.score(record(),a,day.plusDays(1))
            assertEquals(1,r.unscored);assertTrue(r.scores.isEmpty())
        }
    }
    @Test fun retentionIsBoundedAndExpiredPredictionsNeverScore(){
        var rows=emptyList<IssuedGridForecast>()
        for(i in 0L..70L){
            val at=now+i*86_400_000
            rows=GridForecastAudit.record(rows,forecast(today.plusDays(i)),at,at)
        }
        assertTrue(rows.size<=GridForecastAudit.MAX_RECORDS)
        assertTrue(rows.all{it.date>=today.plusDays(42)})
    }
}
