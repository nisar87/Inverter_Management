package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Fault
import pk.nisar.solarmaster.data.Setting

/** The owner's equipment and settings are one fixture; each rule of the specification has a test. */
class AdvisorTest {
    private val en = listOf("Enable", "Disable")
    private val volts = listOf("21.0", "22.0", "22.5", "23.0", "23.5", "24.0")
    private fun s(k: String, v: String, o: List<String>) = Setting(k, k, v, o)

    private fun settings(
        cut: String = "21.0", acChg: String = "10", maxChg: String = "60", out: String = "Solar First", charger: String = "Solar First",
        btg: String = "23.0", ovr: String = "Disable", ovt: String = "Disable", byp: String = "Disable", eq: String = "Disable", range: String = "UPS"
    ) = listOf(
        s("battery_cut-off_volt", cut, volts),
        s("ac_charging_current", acChg, listOf("2", "10", "20", "30", "40", "60")),
        s("max_charging_current", maxChg, listOf("10", "20", "30", "40", "60", "80")),
        s("output_source_priority", out, listOf("Utility First", "Solar First", "SBU First")),
        s("charger_source_priority", charger, listOf("Utility First", "Solar First", "Solar and Utility", "Only Solar")),
        s("back_to_grid_volt", btg, volts), s("overload_restart", ovr, en), s("over_temperature_restart", ovt, en),
        s("overload_bypass", byp, en), s("battery_equalization", eq, en), s("ac_input_range", range, listOf("Appliance", "UPS")),
        s("bulk_charging_volt", "28.2", listOf("28.2")), s("float_charging_volt", "27.0", listOf("27.0"))
    )

    /** [fullDays] of [n] days where the battery reached full. Newest first. */
    private fun stats(n: Int, fullDays: Int, weak: Double = 0.0): List<DayStat> = (1..n).map { i ->
        val d = java.time.LocalDate.parse("2026-12-08").minusDays(i.toLong()).toString()
        DayStat(d, 24.0, 28.0, if (i <= fullDays) 120.0 else 0.0, 440.0, 50.0, 1500.0, weak, 800)
    }

    private fun advise(st: List<Setting> = settings(), days: List<DayStat> = stats(15, 9), faults: List<Fault> = emptyList(), p: SystemProfile = SystemProfile(), over: Boolean? = null) =
        Advisor.advise(AdviceInput(st, p, days, faults, "2026-12-08", over))

    @Test fun cutoffTargetsTheReserve() {
        assertEquals(23.0, Advisor.cutoffTarget(SystemProfile()), 0.001)          // 45% on 24 V
        assertEquals(46.0, Advisor.cutoffTarget(SystemProfile(series = 4)), 0.001) // scales with bank voltage
        val a = advise().first { it.key == "battery_cut-off_volt" }
        assertEquals("23.0", a.advised); assertTrue(a.oneTap)
        assertTrue(advise(settings(cut = "23.0")).none { it.key == "battery_cut-off_volt" })
    }

    @Test fun cutoffNeverBelow22ForLeadAcid() {
        val a = advise(p = SystemProfile(reservePct = 10.0)).first { it.key == "battery_cut-off_volt" }
        assertEquals("22.0", a.advised)
    }

    @Test fun gridChargingRaisedOnlyWhenBatteryFailsToFill() {
        // full on 9 of 15 days: 6 not full, so the owner's 10 A goes to 20 A (10% of 230 Ah = 23 A, rounded down to an option)
        val a = advise().first { it.key == "ac_charging_current" }
        assertEquals("20", a.advised)
        assertTrue(a.data.contains("9 of the last 15"))
        // full every day: nothing to raise
        assertTrue(advise(days = stats(15, 15)).none { it.key == "ac_charging_current" })
        // too little data: nothing
        assertTrue(advise(days = stats(3, 0)).none { it.key == "ac_charging_current" })
    }

    @Test fun gridChargingLoweredWhenMeterOverLimitAndBatteryAlwaysFull() {
        val a = advise(settings(acChg = "40"), stats(15, 15), over = true).first { it.key == "ac_charging_current" }
        assertEquals("30", a.advised)
        val tooFast = advise(settings(acChg = "60"), stats(15, 9)).first { it.key == "ac_charging_current" }
        assertEquals("20", tooFast.advised)   // above the 46 A ceiling
    }

    @Test fun maxChargingKeptInsideTheBand() {
        assertTrue(advise(settings(maxChg = "40")).none { it.key == "max_charging_current" })
        assertEquals("40", advise(settings(maxChg = "80")).first { it.key == "max_charging_current" }.advised)   // above 46 A
        assertEquals("30", advise(settings(maxChg = "10")).first { it.key == "max_charging_current" }.advised)   // below 23 A
    }

    @Test fun batteryHealthKeepsSolarPriority() {
        val a = advise(settings(out = "SBU First")).first { it.key == "output_source_priority" }
        assertEquals("Solar First", a.advised)
        assertTrue(advise().none { it.key == "output_source_priority" })
        val units = advise(p = SystemProfile(goal = "units")).first { it.key == "output_source_priority" }
        assertEquals("SBU First", units.advised)
    }

    @Test fun chargerPriorityNeedsThreeNotFullDays() {
        assertEquals("Solar and Utility", advise().first { it.key == "charger_source_priority" }.advised)
        assertTrue(advise(days = stats(15, 14)).none { it.key == "charger_source_priority" })
        assertEquals("Solar First", advise(settings(charger = "Solar and Utility"), stats(15, 15)).first { it.key == "charger_source_priority" }.advised)
    }

    @Test fun backToGridAtLeastOneVoltAboveCutoff() {
        val a = advise(settings(cut = "22.5", btg = "23.0")).first { it.key == "back_to_grid_volt" }
        assertEquals("23.5", a.advised)
        assertTrue(advise(settings(cut = "21.0", btg = "23.0")).none { it.key == "back_to_grid_volt" })
    }

    @Test fun batteryLowErrorsNoLongerRaiseBackToGrid() {
        val f = listOf(Fault("2026-12-05", "01:00", "02:00", "Battery Low (04)"))
        assertTrue(advise(settings(cut = "23.0", btg = "24.0"), faults = f).none { it.key == "back_to_grid_volt" })
    }

    @Test fun restartAndBypassAdvisedWhenOff() {
        val keys = advise().map { it.key }
        assertTrue("overload_restart" in keys && "over_temperature_restart" in keys && "overload_bypass" in keys)
        assertTrue(advise(settings(ovr = "Enable", ovt = "Enable", byp = "Enable")).none { it.key.startsWith("over") })
    }

    @Test fun equalizationOnlyForFloodedTypes() {
        assertTrue(advise().any { it.key == "battery_equalization" })
        assertTrue(advise(p = SystemProfile(battType = "AGM")).none { it.key == "battery_equalization" })
    }

    @Test fun chargingVoltagesAreInformationOnly() {
        val bulk = advise().first { it.key == "bulk_charging_volt" }
        assertTrue(bulk.info); assertFalse(bulk.oneTap); assertNull(bulk.advised)
        assertTrue(bulk.reason.contains("factory value"))
        val maker = advise(p = SystemProfile(makerBulk = 28.8)).first { it.key == "bulk_charging_volt" }
        assertTrue(maker.reason.contains("28.8")); assertFalse(maker.oneTap)
        val same = advise(p = SystemProfile(makerBulk = 28.2, makerFloat = 27.0))
        assertTrue(same.none { it.key.endsWith("charging_volt") })
    }

    @Test fun acRangeOnlyChangesForWeakGrid() {
        assertTrue(advise().none { it.key == "ac_input_range" })
        val a = advise(days = stats(15, 9, weak = 10.0)).first { it.key == "ac_input_range" }
        assertEquals("Appliance", a.advised); assertFalse(a.oneTap)
        assertEquals("UPS", advise(settings(range = "Appliance"), stats(15, 9, 0.0)).first { it.key == "ac_input_range" }.advised)
    }

    @Test fun rankedBatteryHealthFirstAndInfoLast() {
        val l = advise()
        assertEquals("battery_cut-off_volt", l.first().key)
        assertTrue(l.last().info)
    }

    @Test fun dayStatsBuildFromStatusChecks() {
        var log = ""
        val t0 = 1_700_000_000_000L
        log = DayStats.update(log, "2026-12-08", t0, 26.0, false, 300.0, 40.0, 500.0, false)
        log = DayStats.update(log, "2026-12-08", t0 + 60_000, 27.5, true, 470.0, 45.0, 900.0, false)
        log = DayStats.update(log, "2026-12-08", t0 + 120_000, 27.4, true, 460.0, 44.0, 700.0, true)
        val d = DayStats.parse(log).single()
        assertEquals(26.0, d.minV, 0.01); assertEquals(27.5, d.maxV, 0.01)
        assertEquals(2.0, d.fullMin, 0.01); assertEquals(470.0, d.maxPvV, 0.01)
        assertEquals(900.0, d.maxLoad, 0.01); assertEquals(1.0, d.weakGridMin, 0.01); assertEquals(3, d.samples)
        // a long gap is not counted as time in a state
        log = DayStats.update(log, "2026-12-08", t0 + 120_000 + 3_600_000, 27.0, true, 0.0, 40.0, 100.0, false)
        assertEquals(22.0, DayStats.parse(log).single().fullMin, 0.01)
        // next day starts a new line
        log = DayStats.update(log, "2026-12-09", t0 + 90_000_000, 25.0, false, 0.0, 30.0, 100.0, false)
        assertEquals(2, DayStats.parse(log).size)
    }

    @Test fun faultLogKeepsEntriesWithDates() {
        val f = listOf(Fault("2026-12-05", "01:00", "02:00", "Battery Low (04)"), Fault("2026-12-06", "03:00", "03:01", "Grid Line Fail (xx)"))
        val log = FaultLog.merge("", f)
        assertEquals(1, FaultLog.parse(log).size)
        assertEquals(log, FaultLog.merge(log, f))   // no duplicates
        assertTrue(FaultLog.isBatteryLow(FaultLog.parse(log).first()))
    }
}
