package pk.nisar.solarmaster.core

import android.content.Context
import pk.nisar.solarmaster.data.SolarApi
import pk.nisar.solarmaster.data.Store
import java.time.LocalDate
import java.time.LocalTime

/**
 * Runs the tuner from a scheduled job (not from the live loop), so it works when the phone has been asleep.
 * The tuner is report-only. Historical apply preferences cannot enable unattended writes.
 */
object TunerRun {
    const val CH = Notifier.CH_ALERT
    private const val NID = 90

    var applyOn: Boolean
        get() = false
        set(v) = Store.set("tuner_apply", false)

    fun reports(): List<TunerReport> = Tuner.decode(Store.s("tuner_reports", ""))
    fun dailyLines(): List<String> = Store.s("tuner_daily", "").lines().filter { it.isNotBlank() }

    private fun saveReports(l: List<TunerReport>) = Store.set("tuner_reports", Tuner.encode(l))

    private fun settingsMap(l: List<pk.nisar.solarmaster.data.Setting>) = l.associate { it.key to it.value }

    /** Called about once a day. Does the daily line, the 3-day check and, on the 1st and 15th, the run itself. */
    suspend fun daily(ctx: Context) {
        if (!Store.ready || Store.apiKey.isEmpty()) return
        dailyAnalysis()
        try { threeDayCheck(ctx) } catch (e: Exception) { }
        val today = LocalDate.now()
        if (Tuner.due(today, LocalTime.now().hour, Store.s("tuner_last_run", ""))) {
            try { run(ctx) } catch (e: Exception) {
                Store.quiet("tuner_last_error", e.message ?: "failed")
            }
        }
    }

    private fun dailyAnalysis() {
        val today = LocalDate.now()
        val y = today.minusDays(1).toString()
        if (Store.s("tuner_daily_for", "") == y) return
        val stats = DayStats.all()
        val day = stats.firstOrNull { it.date == y }
        // CP1-04: learning uses only days measured by the current inverter (or confirmed by the owner).
        val trusted = Store.trustedDayMap()
        val use = trusted[y]
        val before = (2..16).mapNotNull { trusted[today.minusDays(it.toLong()).toString()] }
        if (day == null && use == null) return
        val line = Tuner.dailyLine(y, day, use?.pv, use?.gridUnits, before.takeIf { it.isNotEmpty() }?.map { it.pv }?.average(), before.takeIf { it.isNotEmpty() }?.map { it.gridUnits }?.average())
        Store.set("tuner_daily", (listOf(line) + dailyLines()).take(40).joinToString("\n"))
        Store.set("tuner_daily_for", y)
    }

    private fun lowEvents(from: String, to: String) =
        FaultLog.all().count { FaultLog.isBatteryLow(it) && FaultDate.inRange(it, java.time.LocalDate.parse(from), java.time.LocalDate.parse(to)) }

    /** Review previously applied settings without restoring anything automatically. */
    private suspend fun threeDayCheck(ctx: Context) {
        val last = Store.s("tuner_last_run", "")
        if (last.isEmpty() || Store.s("tuner_checked_for", "") == last) return
        val ran = runCatching { LocalDate.parse(last) }.getOrNull() ?: return
        if (LocalDate.now().isBefore(ran.plusDays(3))) return
        val list = reports().toMutableList()
        val r = list.firstOrNull() ?: return
        val applied = r.decisions.filter { it.status == Tuner.STATUS_APPLIED }
        if (applied.isEmpty()) { Store.set("tuner_checked_for", last); return }
        val stats = DayStats.all()
        val before = stats.filter { it.date >= ran.minusDays(3).toString() && it.date < ran.toString() }
        val after = stats.filter { it.date >= ran.toString() && it.date < ran.plusDays(3).toString() }
        val worse = Tuner.healthWorse(before, after, lowEvents(ran.minusDays(3).toString(), ran.toString()), lowEvents(ran.toString(), ran.plusDays(3).toString()))
        val note = if (worse == null) "No deterioration was identified by the available observations. No settings changed."
            else "$worse Review previous settings manually. No settings changed."
        list[0] = r.copy(checkDone = note)
        saveReports(list)
        Store.set("tuner_checked_for", last)
        if (worse != null) Notifier.show(ctx, NID + 1, CH, "tuner", "Review previously applied settings", note)
    }

    suspend fun run(ctx: Context) {
        val today = LocalDate.now()
        val from = today.minusDays(15).toString()
        val p = SystemProfile.current()
        val stats = DayStats.all()
        val period = DayStats.lastDays(stats, today.toString(), 15).filter { it.samples >= 20 }
        val enough = period.size >= Tuner.MIN_DAYS
        val (full, have) = Advisor.fullDays(stats, today.toString(), 15)
        val settings = SolarApi.settings()
        val faults = FaultLog.all()
        val fromMs = today.minusDays(15).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val out = Insights.outageStats(Insights.decodeOutages(Store.s("outages", "")), fromMs)
        val trustedSolar = Store.trustedDayMap()
        val solar = (1..15).sumOf { trustedSolar[today.minusDays(it.toLong()).toString()]?.pv ?: 0.0 }
        val meters = pk.nisar.solarmaster.data.db.MeterRepository.state.value
        val over = meters.active?.let { meters.current(it)?.let { left -> left == 0L } }
        val applyMode = false
        val snapshot = Tuner.decodeSnapshot(Store.s("tuner_snapshot", ""))
        val decisions = if (!enough) emptyList() else Tuner.plan(AdviceInput(settings, p, stats, faults, today.toString(), over), Tuner.ownerChanged(snapshot, settings), applyMode)
        val report = TunerReport(System.currentTimeMillis(), from, today.minusDays(1).toString(), period.size, enough, full, have,
            period.minOfOrNull { it.minV } ?: 0.0, out.count, out.totalMin, solar, applyMode, decisions)
        Store.set("tuner_last_run", today.toString())
        Store.set("tuner_snapshot", Tuner.encodeSnapshot(settingsMap(settings)))
        saveReports(listOf(report) + reports())     // saved first so a failure below cannot lose the report

        val title = if (!enough) "Tuning report: not enough data yet" else "Tuning report ready"
        val text = if (!enough) "Only ${period.size} days of data. At least ${Tuner.MIN_DAYS} are needed. Nothing was changed."
            else "Battery full on ${report.fullDays} of ${report.fullOf} days. ${report.decisions.size} suggestion(s). Nothing was changed."
        Notifier.show(ctx, NID, CH, "tuner", title, text)
    }
}
