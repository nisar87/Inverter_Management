package pk.nisar.solarmaster.core

import android.content.Context
import kotlinx.coroutines.delay
import pk.nisar.solarmaster.data.SolarApi
import pk.nisar.solarmaster.data.Store
import java.time.LocalDate
import java.time.LocalTime

/**
 * Runs the tuner from a scheduled job (not from the live loop), so it works when the phone has been asleep.
 * Apply mode is off until the owner switches it on, and it can be switched on only after two reports exist.
 */
object TunerRun {
    const val CH = Notifier.CH_ALERT
    private const val NID = 90

    var applyOn: Boolean
        get() = Store.b("tuner_apply", false) && Tuner.mayEnableApply(reports())
        set(v) = Store.set("tuner_apply", v)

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
        val use = Store.days[y]
        val before = (2..16).mapNotNull { Store.days[today.minusDays(it.toLong()).toString()] }
        if (day == null && use == null) return
        val line = Tuner.dailyLine(y, day, use?.pv, use?.gridUnits, before.takeIf { it.isNotEmpty() }?.map { it.pv }?.average(), before.takeIf { it.isNotEmpty() }?.map { it.gridUnits }?.average())
        Store.set("tuner_daily", (listOf(line) + dailyLines()).take(40).joinToString("\n"))
        Store.set("tuner_daily_for", y)
    }

    private fun lowEvents(from: String, to: String) =
        FaultLog.all().count { FaultLog.isBatteryLow(it) && FaultDate.inRange(it, java.time.LocalDate.parse(from), java.time.LocalDate.parse(to)) }

    /** Three days after a run: restore what was applied if the battery did worse. */
    private suspend fun threeDayCheck(ctx: Context) {
        val last = Store.s("tuner_last_run", "")
        if (last.isEmpty() || Store.s("tuner_checked_for", "") == last) return
        val ran = runCatching { LocalDate.parse(last) }.getOrNull() ?: return
        if (LocalDate.now().isBefore(ran.plusDays(3))) return
        val list = reports().toMutableList()
        val r = list.firstOrNull() ?: return
        Store.set("tuner_checked_for", last)
        val applied = r.decisions.filter { it.status == Tuner.STATUS_APPLIED }
        if (applied.isEmpty()) return
        val stats = DayStats.all()
        val before = stats.filter { it.date >= ran.minusDays(3).toString() && it.date < ran.toString() }
        val after = stats.filter { it.date >= ran.toString() && it.date < ran.plusDays(3).toString() }
        val worse = Tuner.healthWorse(before, after, lowEvents(ran.minusDays(3).toString(), ran.toString()), lowEvents(ran.toString(), ran.plusDays(3).toString()))
        val settings = SolarApi.settings()
        val notes = ArrayList<String>()
        val newDec = r.decisions.map { d ->
            if (d.status != Tuner.STATUS_APPLIED) return@map d
            if (worse == null) return@map d.copy(status = Tuner.STATUS_KEPT)
            val cur = settings.firstOrNull { it.key == d.key }
            if (cur == null || cur.value != d.to) return@map d.copy(status = Tuner.STATUS_KEPT)   // changed since: leave it
            delay(20_000)
            val ok = try { send(cur, d.from, "(tuner restore)") } catch (e: Exception) { false }
            notes += "${d.label}: back to ${d.from}"
            d.copy(status = if (ok) Tuner.STATUS_RESTORED else Tuner.STATUS_FAILED, reason = d.reason + " " + (worse ?: ""))
        }
        list[0] = r.copy(decisions = newDec, checkDone = worse ?: "The battery did not do worse after the changes.")
        saveReports(list)
        if (worse != null) Notifier.show(ctx, NID + 1, CH, "tuner", "Tuner restored ${notes.size} setting(s)", (worse + " " + notes.joinToString("; ")).trim())
    }

    /** Sends one value, waits, reads it back and writes the change log. True when the inverter shows the new value. */
    private suspend fun send(s: pk.nisar.solarmaster.data.Setting, value: String, tag: String): Boolean {
        Commands.send(if (tag.contains("restor", true)) Source.RESTORE else Source.TUNER, s.key, s.value, value, pk.nisar.solarmaster.service.Engine.status.value)
        delay(4000)
        val shown = try { SolarApi.settings().firstOrNull { it.key == s.key }?.value } catch (e: Exception) { null }
        val ok = shown == value
        Commands.result(s.key, ok)
        ChangeLog.add(Change(System.currentTimeMillis(), s.key, "${s.label} $tag", s.value, value, ok))
        return ok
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
        val solar = (1..15).sumOf { Store.days[today.minusDays(it.toLong()).toString()]?.pv ?: 0.0 }
        val m = MeterEngine.activeMeter()
        val over = try { MeterEngine.forecast(m).crossDate != null } catch (e: Exception) { null }
        val applyMode = applyOn && enough
        val snapshot = Tuner.decodeSnapshot(Store.s("tuner_snapshot", ""))
        val decisions = if (!enough) emptyList() else Tuner.plan(AdviceInput(settings, p, stats, faults, today.toString(), over), Tuner.ownerChanged(snapshot, settings), applyMode)
        var report = TunerReport(System.currentTimeMillis(), from, today.minusDays(1).toString(), period.size, enough, full, have,
            period.minOfOrNull { it.minV } ?: 0.0, out.count, out.totalMin, solar, applyMode, decisions)
        Store.set("tuner_last_run", today.toString())
        Store.set("tuner_snapshot", Tuner.encodeSnapshot(settingsMap(settings)))
        saveReports(listOf(report) + reports())     // saved first so a failure below cannot lose the report

        var failed = false
        if (applyMode) {
            val done = ArrayList<TunerDecision>()
            var current = settings
            for (d in report.decisions) {
                if (d.status != Tuner.STATUS_APPLY || failed) { done += if (failed && d.status == Tuner.STATUS_APPLY) d.copy(status = Tuner.STATUS_FAILED) else d; continue }
                val s = current.firstOrNull { it.key == d.key }
                if (s == null || s.value != d.from) { done += d.copy(status = Tuner.STATUS_FAILED); failed = true; continue }
                if (done.any { it.status == Tuner.STATUS_APPLIED || it.status == Tuner.STATUS_NOT_CONFIRMED }) delay(20_000)
                try {
                    val ok = send(s, d.to, "(tuner)")
                    done += d.copy(status = if (ok) Tuner.STATUS_APPLIED else Tuner.STATUS_NOT_CONFIRMED)
                    if (!ok) failed = true
                    current = try { SolarApi.settings() } catch (e: Exception) { current }
                } catch (e: Exception) { done += d.copy(status = Tuner.STATUS_FAILED, reason = d.reason + " (" + (e.message ?: "send failed") + ")"); failed = true }
            }
            report = report.copy(decisions = done)
            val l = reports().toMutableList(); if (l.isNotEmpty()) l[0] = report; saveReports(l)
            Store.set("tuner_snapshot", Tuner.encodeSnapshot(settingsMap(current)))
        }
        val applied = report.decisions.count { it.status == Tuner.STATUS_APPLIED }
        val title = if (!enough) "Tuning report: not enough data yet" else if (applyMode) "Tuning report: $applied change(s) made" else "Tuning report ready"
        val text = if (!enough) "Only ${period.size} days of data. At least ${Tuner.MIN_DAYS} are needed. Nothing was changed."
            else "Battery full on ${report.fullDays} of ${report.fullOf} days. ${report.decisions.size} suggestion(s). " + if (applyMode) "Open the report to undo any change." else "Nothing was changed."
        Notifier.show(ctx, NID, CH, "tuner", title, text)
    }
}
