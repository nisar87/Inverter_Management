package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class MaintenanceOutcomeAnalysisTest {
    private val service=LocalDate.of(2026,11,20)
    private val today=service.plusDays(16)
    private val from=service.minusDays(15)
    private val dates=(-7L..7L).filter{it!=0L}.map{service.plusDays(it)}
    private fun base(area:ServiceArea)=MaintenanceOutcomeAnalysis.window(area,listOf(ServiceMark(service,area)),today,from)
    private fun weather(d:LocalDate,rad:Double=18.0,temp:Double=20.0)=WeatherDay(d,rad,temp,temp+8,0.0,10.0,8.0,null,null,0)
    private fun energy(v:Double,complete:Boolean=true)=EnergyObservation(v,if(complete)1440 else 1439,1440,if(complete)0 else 1)
    private fun day(d:LocalDate,pv:Double,load:Double=8.0,complete:Boolean=true)=
        PerformanceDay(d,energy(pv,complete),energy(load),energy(2.0),energy(1.0),null,null,null)
    private fun daily()=dates.map{day(it,if(it<service)10.0 else 12.0)}
    private fun panels(days:List<PerformanceDay> = daily(),wx:List<WeatherDay> = dates.map{weather(it)})=
        MaintenanceOutcomeAnalysis.panels(base(ServiceArea.PANELS),days,wx,4.0)
    @Test fun fixedWindowsExcludeServiceDayAndRequireCompleteAfterPeriod(){
        val w=base(ServiceArea.PANELS).window!!
        assertEquals(service.minusDays(7),w.beforeFrom)
        assertEquals(service.minusDays(1),w.beforeThrough)
        assertEquals(service.plusDays(1),w.afterFrom)
        assertEquals(service.plusDays(7),w.afterThrough)
        assertEquals(OutcomeState.WAITING,MaintenanceOutcomeAnalysis.window(ServiceArea.PANELS,
            listOf(ServiceMark(service,ServiceArea.PANELS)),service.plusDays(7),from).state)
    }
    @Test fun overlappingInterventionAndConfigurationBoundaryAreRejected(){
        val marks=listOf(ServiceMark(service,ServiceArea.PANELS),ServiceMark(service,ServiceArea.OTHER))
        assertEquals(OutcomeState.OVERLAPPING_SERVICE,MaintenanceOutcomeAnalysis.window(ServiceArea.PANELS,marks,today,from).state)
        assertEquals(OutcomeState.OUTSIDE_HISTORY,MaintenanceOutcomeAnalysis.window(ServiceArea.PANELS,marks.take(1),today,service.minusDays(6)).state)
        assertEquals(OutcomeState.NO_SERVICE,MaintenanceOutcomeAnalysis.window(ServiceArea.INVERTER,marks,today,from).state)
        assertEquals(OutcomeState.INSUFFICIENT_EVIDENCE,MaintenanceOutcomeAnalysis.window(ServiceArea.PANELS,
            listOf(marks.first(),marks.first()),today,from).state)
    }
    @Test fun normalizedPanelYieldUsesUniquePairs(){
        val r=panels()
        assertEquals(OutcomeState.READY,r.state);assertEquals(7,r.pairs.size)
        assertEquals(7,r.pairs.map{it.before}.distinct().size)
        assertEquals(7,r.pairs.map{it.after}.distinct().size)
        assertEquals(0.5,r.beforeMedian!!,1e-9);assertEquals(0.6,r.afterMedian!!,1e-9)
        assertEquals(10.0,r.typicalChange!!,1e-9)
        assertEquals(r,panels(daily().reversed(),dates.reversed().map{weather(it)}))
    }
    @Test fun incompleteDuplicateOrInvalidDaysCannotBePaired(){
        val after=dates.filter{it>service}
        val days=daily().map{if(it.date in after.take(5))day(it.date,12.0,complete=false)else it}
        val r=panels(days)
        assertEquals(OutcomeState.INSUFFICIENT_EVIDENCE,r.state);assertEquals(2,r.pairs.size)
        assertNull(r.typicalChange)
        val dup=panels(daily()+daily().filter{it.date>service})
        assertTrue(dup.pairs.isEmpty())
    }
    @Test fun changesInDemandOrWeatherBlockPanelMatch(){
        assertTrue(panels(dates.map{day(it,10.0,if(it>service)20.0 else 8.0)}).pairs.isEmpty())
        assertTrue(panels(wx=dates.map{weather(it,if(it>service)35.0 else 18.0)}).pairs.isEmpty())
        assertTrue(panels(wx=dates.map{weather(it)}+dates.filter{it>service}.map{weather(it)}).pairs.isEmpty())
    }
    @Test fun measuredDeclineIsNotHidden(){
        val r=panels(dates.map{day(it,if(it>service)8.0 else 10.0)})
        assertEquals(-10.0,r.typicalChange!!,1e-9)
    }
    private fun coolingRows()=dates.flatMap{date->
        (10..11).flatMap{hour->(0..24).map{m->
            CoolingMinute(MeterAccounting.startOf(date)/60_000+hour*60+m,
                if(date<service)55.0 else 48.0,1600.0,1500.0,10.0,0.0,"Solar","00")
        }}
    }
    private fun cooling(rows:List<CoolingMinute> = coolingRows())=
        MaintenanceOutcomeAnalysis.cooling(base(ServiceArea.INVERTER),rows,dates.map{weather(it)},3200.0,4000.0,200.0)
    @Test fun coolingUsesComparableOperatingBins(){
        val r=cooling()
        assertEquals(OutcomeState.READY,r.state);assertEquals(7,r.pairs.size)
        assertEquals(-7.0,r.typicalChange!!,1e-9)
        assertTrue(r.pairs.all{it.matchedBins==2})
    }
    @Test fun changedModeFaultOrLoadCannotEstablishCoolingChange(){
        val start=MeterAccounting.startOf(service.plusDays(1))/60_000
        val rows=coolingRows()
        for(bad in listOf(rows.map{if(it.minute>=start)it.copy(mode="Grid")else it},
            rows.map{if(it.minute>=start)it.copy(fault="1")else it},
            rows.map{if(it.minute>=start)it.copy(loadW=300.0)else it},
            rows.map{if(it.minute>=start)it.copy(inverterC=Double.NaN)else it})){
            assertTrue(cooling(bad).pairs.isEmpty())
        }
    }
    @Test fun twoHoursAndEnoughDistinctSamplesAreRequired(){
        val rows=coolingRows()
        assertTrue(cooling(rows.filter{(it.minute%1440)%60<19}).pairs.isEmpty())
        assertTrue(cooling(rows+rows).pairs.isEmpty())
        val firstHour=rows.filter{InstantHour(it.minute)==10}
        assertTrue(cooling(firstHour).pairs.isEmpty())
    }
    private fun InstantHour(minute:Long)=java.time.Instant.ofEpochSecond(minute*60).atZone(MeterAccounting.zone).hour
}
