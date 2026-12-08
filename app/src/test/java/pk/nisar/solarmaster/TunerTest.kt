package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Setting
import java.time.LocalDate

class TunerTest {
    private val en = listOf("Enable", "Disable")
    private fun s(k: String, v: String, o: List<String>) = Setting(k, k, v, o)
    private val chg = listOf("2", "10", "20", "30", "40", "60")
    private fun settings(acChg: String = "2", cut: String = "21.0") = listOf(
        s("battery_cut-off_volt", cut, listOf("21.0", "22.0", "23.0", "24.0")), s("ac_charging_current", acChg, chg),
        s("overload_restart", "Disable", en), s("over_temperature_restart", "Disable", en), s("overload_bypass", "Disable", en),
        s("output_source_priority", "SBU First", listOf("Utility First", "Solar First", "SBU First")),
        s("charger_source_priority", "Solar First", listOf("Solar First", "Solar and Utility")),
        s("bulk_charging_volt", "28.2", listOf("28.2"))
    )
    private fun stats(full: Int, n: Int = 15) = (1..n).map { i ->
        DayStat(LocalDate.parse("2026-12-15").minusDays(i.toLong()).toString(), 24.0, 28.0, if (i <= full) 120.0 else 0.0, 440.0, 50.0, 1500.0, 0.0, 800)
    }
    private fun input(st: List<Setting>, days: List<DayStat> = stats(9)) = AdviceInput(st, SystemProfile(), days, emptyList(), "2026-12-15")

    @Test fun oneStepOnly() {
        assertEquals("10", Tuner.oneStep(s("a", "2", chg), "20"))      // 2 to 20 would skip 10
        assertEquals("20", Tuner.oneStep(s("a", "10", chg), "20"))
        assertEquals("30", Tuner.oneStep(s("a", "40", chg), "10"))     // down one step
        assertEquals("Enable", Tuner.oneStep(s("a", "Disable", en), "Enable"))
        assertNull(Tuner.oneStep(s("a", "Disable", en), "Maybe"))
    }

    @Test fun reportOnlyNeverApplies() {
        val d = Tuner.plan(input(settings()), emptySet(), applyMode = false)
        assertTrue(d.isNotEmpty())
        assertTrue(d.none { it.status == Tuner.STATUS_APPLY })
        assertTrue(d.filter { it.auto }.all { it.status == Tuner.STATUS_SUGGESTED })
    }

    @Test fun onlyTheFiveSettingsApplyByThemselves() {
        val d = Tuner.plan(input(settings()), emptySet(), applyMode = true)
        val applying = d.filter { it.status == Tuner.STATUS_APPLY }.map { it.key }
        assertTrue(applying.all { it in Tuner.autoKeys })
        val cut = d.first { it.key == "battery_cut-off_volt" }
        assertFalse(cut.auto); assertEquals(Tuner.STATUS_APPROVE, cut.status)
        assertEquals(Tuner.STATUS_APPROVE, d.first { it.key == "output_source_priority" }.status)
        assertTrue(d.none { it.key == "bulk_charging_volt" })
    }

    @Test fun atMostThreeChangesPerRun() {
        val d = Tuner.plan(input(settings()), emptySet(), applyMode = true)
        assertEquals(3, d.count { it.status == Tuner.STATUS_APPLY })
        assertTrue(d.any { it.status == Tuner.STATUS_NEXT })
    }

    @Test fun gridChargingStepsOneOptionAtATime() {
        val d = Tuner.plan(input(settings(acChg = "2")), emptySet(), applyMode = true).first { it.key == "ac_charging_current" }
        assertEquals("10", d.to)
    }

    @Test fun settingsTheOwnerChangedAreLeftAlone() {
        val d = Tuner.plan(input(settings()), setOf("overload_bypass"), applyMode = true).first { it.key == "overload_bypass" }
        assertEquals(Tuner.STATUS_MANUAL, d.status)
        val snap = mapOf("overload_bypass" to "Enable", "ac_charging_current" to "2")
        assertEquals(setOf("overload_bypass"), Tuner.ownerChanged(snap, settings()))
    }

    @Test fun dueOnFirstAndFifteenthAfterTen() {
        assertTrue(Tuner.due(LocalDate.parse("2026-12-15"), 10, ""))
        assertFalse(Tuner.due(LocalDate.parse("2026-12-15"), 9, ""))
        assertFalse(Tuner.due(LocalDate.parse("2026-12-15"), 12, "2026-12-15"))
        assertTrue(Tuner.due(LocalDate.parse("2027-01-01"), 11, "2026-12-15"))
        assertFalse(Tuner.due(LocalDate.parse("2026-12-20"), 11, "2026-12-15"))
        assertTrue(Tuner.due(LocalDate.parse("2026-12-20"), 11, "2026-11-01"))   // missed runs are caught up
    }

    @Test fun threeDayCheckRestoresWhenHealthGotWorse() {
        val before = stats(9, 3); val after = stats(9, 3)
        assertNull(Tuner.healthWorse(before, after, 0, 0))
        assertTrue(Tuner.healthWorse(before, after, 0, 1)!!.contains("Battery low"))
        val lower = after.map { it.copy(minV = 23.0) }
        assertTrue(Tuner.healthWorse(before, lower, 0, 0)!!.contains("lowest battery voltage"))
        val slightly = after.map { it.copy(minV = 23.8) }
        assertNull(Tuner.healthWorse(before, slightly, 0, 0))
    }

    @Test fun reportsSurviveStorage() {
        val r = TunerReport(1L, "2026-12-01", "2026-12-15", 14, true, 9, 14, 23.4, 3, 240, 61.5, false,
            listOf(TunerDecision("ac_charging_current", "Grid charging current", "10", "20", "Reason, with | and = signs", "9 of 14", true, Tuner.STATUS_SUGGESTED)), "")
        val back = Tuner.decode(Tuner.encode(listOf(r, r.copy(time = 2L, decisions = emptyList()))))
        assertEquals(2, back.size); assertEquals(r, back[0]); assertTrue(back[1].decisions.isEmpty())
    }

    @Test fun applyMayBeSwitchedOnOnlyAfterTwoReports() {
        val r = TunerReport(1L, "a", "b", 14, true, 9, 14, 23.4, 3, 240, 61.5, false, emptyList())
        assertFalse(Tuner.mayEnableApply(emptyList())); assertFalse(Tuner.mayEnableApply(listOf(r)))
        assertFalse(Tuner.mayEnableApply(listOf(r.copy(enough = false), r.copy(enough = false))))
        assertTrue(Tuner.mayEnableApply(listOf(r, r)))
    }

    @Test fun dailyLineReadsPlainly() {
        val l = Tuner.dailyLine("2026-12-14", DayStat("2026-12-14", 24.6, 28.0, 150.0, 450.0, 50.0, 1500.0, 0.0, 900), 8.2, 3.0, 7.4, 4.0)
        assertTrue(l.contains("battery full for 2.5 h") && l.contains("lowest 24.6 V") && l.contains("solar 8.2 units (average 7.4)"))
    }
}
