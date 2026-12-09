package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class PeriodicHealthReportsTest {
    private fun time(d:LocalDate,h:Int=13)=MeterAccounting.startOf(d)+h*3600_000L
    private val today=LocalDate.of(2026,12,7) // Monday
    private val now=time(today)
    private val week=PeriodicHealthReports.due(now).single{it.kind==HealthReportKind.WEEKLY}
    private val month=PeriodicHealthReports.due(now).single{it.kind==HealthReportKind.MONTHLY}
    private fun e(v:Double,minutes:Int=1440)=EnergyObservation(v,minutes,1440,1440-minutes)
    private fun day(d:LocalDate,load:Double=8.0)=PerformanceDay(d,e(10.0),e(load),e(2.0),e(1.0),null,null,null)
    private fun rows(w:HealthReportWindow)= (0L..32L).map{day(w.through.minusDays(it))}
    private fun create(w:HealthReportWindow=week,at:Long=now,raw:List<PerformanceDay> = rows(w),
        weather:List<WeatherDay> = emptyList(),from:LocalDate=w.from.minusDays(30))=
        PeriodicHealthReports.create(w,at,raw,weather,4.0,3200.0,24.0,from)!!

    @Test fun canonicalPeriodsUseKarachiAndWaitAfterClosure(){
        assertEquals(LocalDate.of(2026,11,30),week.from)
        assertEquals(LocalDate.of(2026,12,6),week.through)
        assertEquals(LocalDate.of(2026,11,1),month.from)
        assertEquals(LocalDate.of(2026,11,30),month.through)
        assertFalse(PeriodicHealthReports.due(time(today,11)).any{it.kind==HealthReportKind.WEEKLY})
        assertTrue(PeriodicHealthReports.due(time(today,12)).contains(week))
        val march=PeriodicHealthReports.due(time(LocalDate.of(2028,3,1))).single{it.kind==HealthReportKind.MONTHLY}
        assertEquals(29,march.days)
        assertEquals(LocalDate.of(2028,2,29),march.through)
    }
    @Test fun exactMonthlyPeriodNotRollingThirtyDays(){
        val december=PeriodicHealthReports.due(time(LocalDate.of(2027,1,1))).single{it.kind==HealthReportKind.MONTHLY}
        val r=create(december,time(LocalDate.of(2027,1,1)))
        assertEquals(31,r.period.solar.expectedDays)
        assertEquals(310.0,r.period.solar.observedKwh!!,0.0)
        assertEquals(31,r.period.solar.completeDays)
    }
    @Test fun emptyAndPartialPeriodsPreserveDenominators(){
        val empty=create(raw=emptyList())
        assertNull(empty.period.solar.observedKwh)
        assertEquals(7*1440,empty.period.solar.expectedMinutes)
        assertEquals(ReportAttention.COVERAGE,empty.attention.first())
        val partial=day(week.through).copy(solar=e(1.0,720))
        val r=create(raw=listOf(partial))
        assertEquals(1.0,r.period.solar.observedKwh!!,0.0)
        assertEquals(720,r.period.solar.coveredMinutes)
        assertEquals(0,r.period.solar.completeDays)
    }
    @Test fun laterOrDuplicateDaysAndKnownEpochDoNotBecomeEvidence(){
        val one=day(week.through)
        val dup=create(raw=listOf(one,one,day(today),day(today.plusDays(1))))
        assertNull(dup.period.output.observedKwh)
        val epoch=create(from=week.through)
        assertEquals(1,epoch.period.output.completeDays)
        assertEquals(0,epoch.demandChecked)
    }
    @Test fun repeatedDemandIsAnchoredToReportDates(){
        val changed=rows(week).map{if(it.date>=week.through.minusDays(1))day(it.date,12.0)else it}
        val r=create(raw=changed)
        assertEquals(2,r.demandHigher)
        assertEquals(7,r.demandChecked)
        assertTrue(r.attention.contains(ReportAttention.HIGH_DEMAND))
        assertFalse(r.attention.contains(ReportAttention.COVERAGE))
        assertTrue(r.attention.contains(ReportAttention.LIMITED_COMPARISONS))
    }
    @Test fun olderWeatherDoesNotBecomeCurrentWeekSolarSignal(){
        val wx=(1L..30L).map{i->WeatherDay(week.through.minusDays(i),18.0,15.0,25.0,0.0,10.0,8.0,null,null,0)}
        val r=create(weather=wx)
        assertNull(r.solarThrough);assertEquals(0,r.solarChecked)
    }
    @Test fun firstIssueRetainedAndRetentionBounded(){
        var stored=emptyList<PeriodicHealthReport>()
        for(i in 0L..20L){
            val at=time(today.plusWeeks(i))
            val w=PeriodicHealthReports.due(at).single{it.kind==HealthReportKind.WEEKLY}
            val r=create(w,at)
            stored=PeriodicHealthReports.append(stored,r)
            assertEquals(stored,PeriodicHealthReports.append(stored,create(w,at+1000,emptyList())))
        }
        assertEquals(7,stored.size)
        assertEquals(today.plusWeeks(13),stored.first().window.from)
        assertEquals(stored,PeriodicHealthReports.append(stored,create()))
    }
    @Test fun codecRoundTripAndCorruptionRejected(){
        val ledger=HealthReportLedger("a".repeat(64),listOf(create(),create(month,now,emptyList())))
        val encoded=HealthReportCodec.encode(ledger)
        assertEquals(ledger,HealthReportCodec.decode(encoded))
        for(bad in listOf("",encoded.replace("\"version\":1","\"version\":2"),
            encoded.replace("2026-11-30","2026-11-29"),encoded.dropLast(2))){
            assertTrue(runCatching{HealthReportCodec.decode(bad)}.isFailure)
        }
    }
    @Test fun invalidReportCannotBePersistedAndClockRollbackFailsClosed(){
        val r=create()
        assertFalse(PeriodicHealthReports.valid(r.copy(issuedAt=week.endsAt+1)))
        assertFalse(PeriodicHealthReports.valid(r.copy(demandHigher=8)))
        assertFalse(PeriodicHealthReports.valid(r.copy(period=r.period.copy(solar=r.period.solar.copy(observedKwh=Double.NaN)))))
        assertEquals(listOf(r),PeriodicHealthReports.append(listOf(r),r.copy(issuedAt=now-1)))
        assertNull(PeriodicHealthReports.create(week,time(today.plusWeeks(1)),rows(week),emptyList(),4.0,3200.0,24.0,week.from))
    }
}
