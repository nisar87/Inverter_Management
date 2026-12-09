package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class SunsetReadinessPlanningTest {
    private val today=LocalDate.of(2026,12,9)
    private val now=MeterAccounting.startOf(today)/60_000+15*60
    private val sunset=now+120
    private val r=ReserveEstimate(now,60.0,55.0,65.0,10.0)
    private val night=NightDemandForecast(sunset,sunset+780,0.6,1.2,1.8,10,0)
    private fun weather(d:LocalDate,rad:Double=15.0)=WeatherDay(d,rad,15.0,25.0,0.0,10.0,8.0,
        d.atTime(7,0),d.atTime(17,0),0)
    private val days=(1L..4L).map{today.minusDays(it)}
    private val history=days.map{weather(it)}
    private fun data(c:Double=10.0,d:Double=0.0)= (days+today).flatMap{date->
        val start=MeterAccounting.startOf(date)/60_000+15*60
        (-4..if(date==today)0 else 120).map{i->
            BatteryMinute(start+i,24.0,if(i<=0)5.0 else c,if(i<=0)0.0 else d,50.0)
        }
    }
    private fun assess(rows:List<BatteryMinute> = data(),wx:List<WeatherDay> = history,
        charge:ReserveEstimate?=r,demand:NightDemandForecast=night,
        current:WeatherDay=weather(today),from:LocalDate=today.minusDays(14),reserve:Double=45.0)=
        SunsetReadinessPlanning.assess(charge,demand,current,wx,rows,24.0,100.0,reserve,now,from)
    @Test fun matchingHistoricalPathsProduceBoundedScenarios(){
        val s=assess()!!
        assertEquals(4,s.analogs.size)
        assertEquals(now,s.basedOnMinute);assertEquals(sunset,s.sunsetMinute)
        assertEquals(60+0.85*(119*10+7.5)/60,s.typicalPct,1e-8)
        assertTrue(s.lowPct<=s.typicalPct && s.typicalPct<=s.highPct)
        assertEquals(s,assess(data().reversed(),history.reversed()))
    }
    @Test fun missingOrDuplicateSamplesDoNotBecomeZeroCurrent(){
        val rows=data();val start=MeterAccounting.startOf(days.first())/60_000+15*60
        val bad=rows.filter{it.minute!=start+30}
        assertEquals(3,assess(bad)!!.analogs.size)
        val next=MeterAccounting.startOf(days[1])/60_000+15*60
        assertNull(assess(bad+rows.first{it.minute==next+30}))
        assertNull(assess(rows+rows.first{it.minute==now}))
    }
    @Test fun similarWeatherAndInitialCurrentsRequired(){
        assertNull(assess(wx=history.map{it.copy(radiationMj=40.0)}))
        assertNull(assess(wx=history+history))
        assertNull(assess(data().map{if(it.minute<now-1440)it.copy(volts=28.0)else it}))
        assertNull(assess(from=today.minusDays(2)))
    }
    @Test fun noVendorSocFallbackOrStaleCharge(){
        assertNull(assess(charge=null))
        assertNull(assess(charge=r.copy(minute=now-3)))
        assertNull(assess(charge=r.copy(highPct=100.0)))
        assertEquals(assess(),assess(data().map{it.copy(reportedPct=null)}))
    }
    @Test fun sunsetAlignmentAndDaylightRequired(){
        assertNull(assess(current=weather(today).copy(sunset=today.atTime(19,0))))
        assertNull(assess(current=weather(today).copy(sunrise=today.atTime(16,0))))
        assertNull(assess(demand=night.copy(fromMinute=now-1)))
        assertNull(assess(demand=night.copy(fromMinute=now+10)))
        assertNull(assess(current=weather(today.minusDays(1))))
    }
    @Test fun dischargeCanShowShortfallWithoutAlteringReserveTarget(){
        val s=assess(data(0.0,20.0))!!
        assertTrue(s.typicalPct<r.percent)
        assertEquals(SunsetFeasibility.SCENARIO_SHORTFALL,s.feasibility)
        assertTrue(s.highRequiredPct>100.0)
        assertTrue(s.minimumRequiredPct>45.0)
    }
    @Test fun modeledDemandMayBeCoveredButIsNotGuaranteed(){
        val d=night.copy(lowKwh=0.0,typicalKwh=0.1,highKwh=0.2)
        val s=assess(data(50.0),demand=d,reserve=10.0)!!
        assertEquals(SunsetFeasibility.WITHIN_SCENARIOS,s.feasibility)
        assertTrue(s.lowPct in 0.0..100.0 && s.highPct<=100)
    }
    @Test fun invalidCurrentAndUncertainWeatherPreventAnalog(){
        assertNull(assess(data().map{if(it.minute<=now-1440)it.copy(chargeA=Double.NaN)else it}))
        assertNull(assess(wx=history.map{it.copy(sunset=null)}))
    }
}
