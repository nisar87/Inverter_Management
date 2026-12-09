package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class ForecastAccuracyTest {
    private val date=LocalDate.of(2026,12,1)
    private val at=MeterAccounting.startOf(date)+12*3600_000L
    private fun prediction(day: LocalDate, value: Double=8.0, learned:Boolean=true): SolarPrediction {
        val weather=WeatherDay(day,15.0,null,null,null,null,null,null,null,null)
        return SolarPrediction(day,value,if(learned)value else null,
            if(learned)value-2 else null,if(learned)value+2 else null,if(learned)20 else 0,weather)
    }
    private fun record()=ForecastAccuracy.record(emptyList(),listOf(prediction(date.plusDays(1))),at,at)
    private fun actual(day: LocalDate, energy: Double?, covered: Int, gap:Int): PerformanceDay {
        val solar=EnergyObservation(energy,covered,1440,gap)
        val missing=EnergyObservation(null,0,1440,1440)
        return PerformanceDay(day,solar,missing,missing,missing,null,null,null)
    }

    @Test fun firstIssueWinsAndLeadTimesAreSeparate() {
        val first=ForecastAccuracy.record(emptyList(),listOf(prediction(date.plusDays(1)),prediction(date.plusDays(2))),at,at)
        val updated=ForecastAccuracy.record(first,listOf(prediction(date.plusDays(1),20.0)),at+60_000,at)
        assertEquals(first,updated)
        val later=ForecastAccuracy.record(updated,listOf(prediction(date.plusDays(2),10.0)),at+86_400_000,at+86_400_000)
        assertEquals(3,later.size)
        assertEquals(setOf(1,2),later.filter { it.date==date.plusDays(2) }.map { it.leadDays }.toSet())
    }

    @Test fun rejectPastSameDayAndStaleWeather() {
        val p=listOf(prediction(date.minusDays(1)),prediction(date),prediction(date.plusDays(7)))
        assertTrue(ForecastAccuracy.record(emptyList(),p,at,at).isEmpty())
        assertTrue(ForecastAccuracy.record(emptyList(),listOf(prediction(date.plusDays(1))),at,at-4*3600_000).isEmpty())
        assertTrue(ForecastAccuracy.record(emptyList(),listOf(prediction(date.plusDays(1))),at,at+1).isEmpty())
    }

    @Test fun referenceAndCalibratedNeverMixed() {
        val list=ForecastAccuracy.record(record(),listOf(prediction(date.plusDays(1),7.0,false)),at+1,at)
        val score=ForecastAccuracy.score(list,listOf(actual(date.plusDays(1),6.0,1440,0)),date.plusDays(2),4800.0)
        assertEquals(2,score.scores.size)
        assertEquals(2.0,score.scores.first { it.kind==ForecastKind.CALIBRATED }.maeLowKwh,1e-8)
        assertEquals(1.0,score.scores.first { it.kind==ForecastKind.REFERENCE }.maeLowKwh,1e-8)
    }

    @Test fun scoreAllowsZeroAndExcludesIncompleteOrNotEnded() {
        val r=record()
        assertTrue(ForecastAccuracy.score(r,listOf(actual(date.plusDays(1),6.0,1440,0)),date.plusDays(1),4800.0).scores.isEmpty())
        val zero=ForecastAccuracy.score(r,listOf(actual(date.plusDays(1),0.0,1440,0)),date.plusDays(2),4800.0)
        assertEquals(8.0,zero.scores.single().maeLowKwh,1e-8)
        assertEquals(1,zero.scores.single().outside)
        val bad=ForecastAccuracy.score(r,listOf(actual(date.plusDays(1),5.0,1400,6)),date.plusDays(2),4800.0)
        assertEquals(1,bad.excludedForCoverage)
        assertTrue(bad.scores.isEmpty())
    }

    @Test fun nearCompleteActualProducesAnErrorInterval() {
        val s=ForecastAccuracy.score(record(),listOf(actual(date.plusDays(1),5.8,1435,2)),date.plusDays(2),4800.0).scores.single()
        assertEquals(1.8,s.maeLowKwh,1e-8)
        assertEquals(2.2,s.maeHighKwh,1e-8)
        assertEquals(1,s.ambiguous)
        assertTrue(s.lowestCoveragePct<100)
    }

    @Test fun clockRollbackPreservesEarlierIssuanceHistory() {
        val r=record()
        val rollback=ForecastAccuracy.record(r,listOf(prediction(date.plusDays(1),20.0)),at-60_000,at-60_000)
        assertEquals(r,rollback)
    }

    @Test fun duplicateActualsCannotIncreaseScoreCount() {
        val a=actual(date.plusDays(1),8.0,1440,0)
        assertTrue(ForecastAccuracy.score(record(),listOf(a,a),date.plusDays(2),4800.0).scores.isEmpty())
    }
}
