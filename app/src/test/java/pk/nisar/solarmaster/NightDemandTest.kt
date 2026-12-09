package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

class NightDemandTest {
    private val zone = ZoneId.of("Asia/Karachi")
    private val date = LocalDate.of(2026, 12, 9)
    private val now = date.atTime(12, 0).atZone(zone).toEpochSecond()/60
    private val windows = (1L..14L).map { NightDemand.window(date.minusDays(it),33.7,72.9)!! }
    private fun points(w: List<NightWindow> = windows, watts: Double = 420.0) =
        w.flatMap { x -> (x.startMinute..x.endMinute).map { DemandMinute(it,watts) } }

    @Test fun fullNightDemandAndRemainingNight() {
        val profile = NightDemand.learn(points(),windows,now,4800.0)!!
        assertEquals(14,profile.nights)
        assertEquals(100.0,profile.lowestCoveragePct,1e-8)
        val w = NightDemand.nextWindow(now,33.7,72.9)!!
        val full = NightDemand.forecast(profile,w,now)!!
        val later = NightDemand.forecast(profile,w,w.startMinute+120)!!
        assertEquals(w.minutes*420/60_000.0,full.typicalKwh,1e-7)
        assertEquals(0.84,full.typicalKwh-later.typicalKwh,1e-7)
        assertEquals(full.lowKwh,full.highKwh,1e-7)
        assertNull(NightDemand.forecast(profile,w,w.endMinute))
    }

    @Test fun windowsIndependentOfPhoneTimezone() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            val a = NightDemand.window(date,33.7,72.9)
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Auckland"))
            assertEquals(a,NightDemand.window(date,33.7,72.9))
        } finally { TimeZone.setDefault(original) }
        assertNull(NightDemand.window(date,Double.NaN,72.9))
    }

    @Test fun insufficientIncompleteOrFutureNightsDoNotQualify() {
        assertNull(NightDemand.learn(points(),windows.take(6),now,4800.0))
        val upcoming = NightDemand.nextWindow(now,33.7,72.9)!!
        assertNull(NightDemand.learn(points(windows.take(6)+upcoming),windows.take(6)+upcoming,now,4800.0))
        val w = windows.first()
        val gap = points().filterNot { it.minute in w.startMinute+50..w.startMinute+70 }
        assertEquals(13,NightDemand.learn(gap,windows,now,4800.0)!!.nights)
    }

    @Test fun duplicatesAndInvalidSamplesAreNotCountedAsZero() {
        val w = windows.first()
        val x = points(windows)
        val duplicateRun = (w.startMinute+30..w.startMinute+45).map { DemandMinute(it,420.0) }
        assertEquals(13,NightDemand.learn(x+duplicateRun,windows,now,4800.0)!!.nights)
        val invalid = x.map { if(it.minute in w.startMinute+30..w.startMinute+45) it.copy(watts=Double.NaN) else it }
        assertEquals(13,NightDemand.learn(invalid,windows,now,4800.0)!!.nights)
        val zero = NightDemand.learn(points(watts=0.0),windows,now,4800.0)!!
        assertEquals(0.0,zero.overall.typicalW,1e-8)
    }

    @Test fun smallGapsWidenScenarios() {
        val missing = windows.map { it.startMinute+60 }.toSet()
        val p = NightDemand.learn(points().filterNot { it.minute in missing },windows,now,4800.0)!!
        assertEquals(420.0,p.overall.typicalW,1e-8)
        assertTrue(p.overall.lowW<420)
        assertTrue(p.overall.highW>420)
        assertTrue(p.lowestCoveragePct<100)
    }

    @Test fun nighttimeProfileUsesTimeOfDayNotDaytimeAverages() {
        val nights = points().map {
            val h=java.time.Instant.ofEpochSecond(it.minute*60).atZone(zone).hour
            it.copy(watts=if(h in 0..5) 200.0 else 900.0)
        }
        val day = windows.map { DemandMinute(it.startMinute-180,3000.0) }
        val p = NightDemand.learn(nights+day,windows,now,4800.0)!!
        assertEquals(200.0,p.halfHours.getValue(4).typicalW,1e-8)
        assertEquals(900.0,p.halfHours.getValue(42).typicalW,1e-8)
    }

    @Test fun impossibleFullBatteryNeedIsNotClamped() {
        val f=NightDemandForecast(now,now+720,4.0,5.0,6.0,14,0)
        val a=NightBatteryPlanning.assess(f,5520.0,45.0,null,now)!!
        assertEquals(BackupFeasibility.FULL_BANK_SHORTFALL,a.outcome)
        assertTrue(a.typicalRequiredPct>100)
        assertEquals(2.8842,a.fullBankHighKwh,1e-6)
        assertNull(a.currentLowKwh)
    }

    @Test fun currentChargeMustBeFreshAndBounded() {
        val f=NightDemandForecast(now,now+180,0.4,0.5,0.6,14,0)
        val c=ReserveEstimate(now,90.0,85.0,95.0,10.0)
        assertEquals(BackupFeasibility.POSSIBLY_COVERED,NightBatteryPlanning.assess(f,5520.0,45.0,c,now)!!.outcome)
        assertEquals(BackupFeasibility.CHARGE_UNKNOWN,NightBatteryPlanning.assess(f,5520.0,45.0,c,now+3)!!.outcome)
        assertEquals(BackupFeasibility.CHARGE_UNKNOWN,NightBatteryPlanning.assess(f,5520.0,45.0,c.copy(lowPct=10.0,highPct=99.0),now)!!.outcome)
        assertEquals(BackupFeasibility.CURRENT_CHARGE_SHORTFALL,NightBatteryPlanning.assess(f,5520.0,45.0,
            ReserveEstimate(now,40.0,35.0,42.0,7.0),now)!!.outcome)
        assertNull(NightBatteryPlanning.assess(f.copy(lowKwh=Double.NaN),5520.0,45.0,c,now))
        assertNull(NightBatteryPlanning.assess(f,5520.0,101.0,c,now))
    }
}
