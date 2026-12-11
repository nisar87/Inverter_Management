package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class GridUsePlanningTest {
    private val today=LocalDate.of(2026,12,9)
    private val end=MeterAccounting.startOf(today)
    private val hour=3600_000L
    private fun counters(days: Int,perHour: Long=25)=
        (0..days*24).map { i->CounterObservation(end-days*24*hour+i*hour,10000L+i*perHour,
            if(i%48<24) 0 else 1,if(i%48<24) 1 else 2) }
    private fun measure(rows: List<CounterObservation>,now: Long=end)=GridUsePlanning.measuredDays(rows,today,now)
    private fun day(i: Int, kwh: Double)=GridUseDay(today.minusDays((20-i).toLong()),kwh*100,kwh*100,kwh*100)
    private fun weather(date: LocalDate,t: Double,r: Double)=WeatherDay(date,r,t-2,t+2,0.0,10.0,6.0,null,null,0)

    @Test fun exactCounterIncludesAllMeterSelectionsAndNoPumpAddition() {
        val d=measure(counters(7))
        assertEquals(7,d.size)
        assertTrue(d.all { it.lower==600.0 && it.typical==600.0 && it.upper==600.0 })
        val f=GridUsePlanning.forecast(today,d,emptyList(),emptyList())!!
        assertEquals(6,f.predictions.size)
        assertEquals(6.0,f.predictions.first().baseline.typicalKwh,0.0)
    }
    @Test fun zeroIsMeasuredWhenCounterIsUnchanged() {
        val d=measure(counters(7,0))
        assertEquals(7,d.size)
        assertTrue(d.all { it.upper==0.0 })
    }
    @Test fun duplicateOrResetDisqualifiesAffectedDay() {
        val rows=counters(8)
        val i=rows.lastIndex-12
        assertEquals(7,measure(rows+rows[i]).size)
        assertEquals(7,measure(rows.mapIndexed { n,x->if(n==i) x.copy(raw=x.raw-50) else x }).size)
    }
    @Test fun missingLongInteriorGapIsNotFabricated() {
        val rows=counters(8)
        assertEquals(7,measure(rows.filterNot { it.atMs in end-14*hour..end-12*hour }).size)
    }
    @Test fun boundaryUncertaintyAndFutureReadingsAreHandled() {
        // Regular 15-minute samples offset from midnight; last endpoint is in the future.
        val shifted=(0..97).map { i->CounterObservation(end-24*hour-10*60_000L+i*15*60_000L,1000L+i*5,0,1) }
        assertTrue(measure(shifted).isEmpty()) // future endpoint must not count
        val d=measure(shifted,end+15*60_000L).single()
        assertTrue(d.lower<d.typical && d.typical<d.upper)
        assertTrue(d.upper-d.lower<=100.0)
    }
    @Test fun excessiveBoundaryStepDoesNotBecomeExactConsumption() {
        val rows=(0..97).map { i->CounterObservation(end-24*hour-5*60_000L+i*15*60_000L,1000L+i*60,0,1) }
        assertTrue(measure(rows,end+15*60_000L).isEmpty())
    }
    @Test fun sparseStaleDuplicateOrInvalidDaysDoNotQualify() {
        assertNull(GridUsePlanning.forecast(today,measure(counters(6)),emptyList(),emptyList()))
        val rows=measure(counters(10)).filter { it.date<today.minusDays(3) }
        assertNull(GridUsePlanning.forecast(today,rows,emptyList(),emptyList()))
        val d=measure(counters(7))
        assertNull(GridUsePlanning.forecast(today,d+d.first(),emptyList(),emptyList()))
        assertNull(GridUsePlanning.forecast(today,d.mapIndexed { i,x->if(i==0)x.copy(upper=Double.NaN)else x },emptyList(),emptyList()))
    }
    private fun matched(): Pair<List<GridUseDay>,List<WeatherDay>> {
        val ds=(0..18).map { i->day(i,2.0+(i%4)*4.0) }
        val ws=ds.mapIndexed { i,d->weather(d.date,10.0+(i%4)*5,5.0+(i%4)*5) }
        return ds to ws
    }
    @Test fun weatherRequiresBetterChronologicalHoldoutAndStaysInDomain() {
        val (d,w)=matched()
        val f=GridUsePlanning.forecast(today,d,w,listOf(weather(today.plusDays(1),25.0,20.0),
            weather(today.plusDays(2),60.0,20.0)))!!
        assertEquals(5,f.validation!!.days)
        assertTrue(f.validation.weatherMaeKwh<f.validation.baselineMaeKwh)
        assertEquals(14.0,f.predictions[0].weather!!.typicalKwh,0.0)
        assertTrue(f.predictions[0].weather!!.lowKwh<=f.predictions[0].baseline.lowKwh)
        assertNull(f.predictions[1].weather)
    }
    @Test fun constantDemandDoesNotAdoptWeatherModel() {
        val (d,w)=matched()
        val constant=d.map { it.copy(lower=500.0,typical=500.0,upper=500.0) }
        val f=GridUsePlanning.forecast(today,constant,w,listOf(weather(today.plusDays(1),15.0,10.0)))!!
        assertTrue(f.predictions.all { it.weather==null })
        assertEquals(0.0,f.validation!!.baselineMaeKwh,0.0)
    }
    @Test fun uncertainHoldoutAndSparseWeatherFallBackWithoutClaims() {
        val (d,w)=matched()
        val future=listOf(weather(today.plusDays(1),15.0,10.0))
        val uncertain=d.mapIndexed { i,x->if(i==d.lastIndex)x.copy(upper=x.upper+5)else x }
        val f=GridUsePlanning.forecast(today,uncertain,w,future)!!
        assertNull(f.validation);assertNull(f.predictions.first().weather)
        assertNull(GridUsePlanning.forecast(today,d,w.take(10),future)!!.validation)
    }
}
