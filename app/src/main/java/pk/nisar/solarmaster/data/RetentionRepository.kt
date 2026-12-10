package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.*

/**
 * LAI-07: applies [Retention] once a day on the deciding phone (a secondary phone holds only what it received). Summaries come
 * first, day by day; raw data is pruned only when every day before the cutoff is summarised, the archive (when configured) has
 * verifiably stored it, and no open episode still depends on it. Permanent tables are never touched here.
 */
object RetentionRepository {
    data class Report(val hold: DataRetention.Hold, val summarised: Int, val telemetry: Int, val breaker: Int, val load: Int, val decisions: Int)
    @Volatile internal var database: () -> HistoryDatabase? = { History.meterDatabase() }
    /** Set by the archive (LAI-08): the last date whose raw data is verifiably stored in the archive; null when not configured. */
    @Volatile var archive: () -> Pair<Boolean, java.time.LocalDate?> = { false to null }

    @Volatile var last: Report? = null; private set
    /** Once a day, on the experience worker; safe to call every tick. */
    fun maybeRun(now: Long) {
        val day = MeterAccounting.date(now).toString()
        if (Store.s("retention_last_day", "") == day) return
        Store.quiet("retention_last_day", day)
        ExperienceRepository.run { last = run(now) }
    }

    fun run(now: Long = System.currentTimeMillis()): Report? {
        if (DeviceLinkRepository.member && !DeviceLinkRepository.mayDecide()) return null
        val db = database() ?: return null
        val r = db.retention(); val zone = MeterAccounting.zone
        val today = MeterAccounting.date(now)
        fun minute(d: java.time.LocalDate) = d.atStartOfDay(zone).toEpochSecond() / 60
        val oldest = r.firstMinute()?.let { java.time.Instant.ofEpochSecond(it * 60).atZone(zone).toLocalDate() }
        val (configured, through) = archive()
        var plan = DataRetention.plan(today, oldest, { r.summary(it.toString()) != null }, configured, through, 0)
        var made = 0
        if (plan.hold == DataRetention.Hold.SUMMARIES_MISSING) {
            for (d in plan.summariseDates.take(400)) {
                val rows = History.everything(db, minute(d), minute(d.plusDays(1)))
                val s = DataRetention.summarise(rows.map { DataRetention.Minute(it.pvW, it.loadW, it.chargeA, it.dischargeA, it.battV, it.reportedSoc) })
                r.insertSummary(DailySummary(d.toString(), rows.size, s["pvKwh"], s["loadKwh"], s["chargeAh"], s["dischargeAh"], s["battMinV"], s["battMaxV"],
                    s["socMin"], s["socMax"], rows.map { it.sourceKey }.distinct().joinToString(",").take(400), now)); made++
            }
            plan = DataRetention.plan(today, oldest, { r.summary(it.toString()) != null }, configured, through, 0)
        }
        val cutoffMs = plan.cutoffDate.atStartOfDay(zone).toInstant().toEpochMilli()
        val open = r.openEpisodesBefore(cutoffMs)
        if (plan.hold == DataRetention.Hold.NONE && open > 0) plan = plan.copy(hold = DataRetention.Hold.OPEN_EPISODES)
        if (plan.hold != DataRetention.Hold.NONE) return Report(plan.hold, made, 0, 0, 0, 0)
        var t = 0; var b = 0; var l = 0; var dcs = 0
        db.runInTransaction(Runnable {
            t = r.pruneTelemetry(cutoffMs / 60_000); b = r.pruneBreaker(cutoffMs / 1000); l = r.pruneLoad(cutoffMs); dcs = r.pruneRoutineDecisions(cutoffMs)
        })
        return Report(DataRetention.Hold.NONE, made, t, b, l, dcs)
    }

    /**
     * The owner's explicit deletion of raw readings before [before] (LAI-07 owner control). Each day is summarised first, so the
     * permanent summaries, episodes, knowledge, bills, ledger and equipment history are unaffected. Returns rows deleted.
     */
    fun ownerDeleteRaw(before: java.time.LocalDate, now: Long = System.currentTimeMillis()): Int {
        val db = database() ?: return 0
        val r = db.retention(); val zone = MeterAccounting.zone
        fun minute(d: java.time.LocalDate) = d.atStartOfDay(zone).toEpochSecond() / 60
        val oldest = r.firstMinute()?.let { java.time.Instant.ofEpochSecond(it * 60).atZone(zone).toLocalDate() } ?: return 0
        var d = oldest
        while (d.isBefore(before)) {
            if (r.summary(d.toString()) == null) {
                val rows = History.everything(db, minute(d), minute(d.plusDays(1)))
                val s = DataRetention.summarise(rows.map { DataRetention.Minute(it.pvW, it.loadW, it.chargeA, it.dischargeA, it.battV, it.reportedSoc) })
                r.insertSummary(DailySummary(d.toString(), rows.size, s["pvKwh"], s["loadKwh"], s["chargeAh"], s["dischargeAh"], s["battMinV"], s["battMaxV"],
                    s["socMin"], s["socMax"], rows.map { it.sourceKey }.distinct().joinToString(",").take(400), now))
            }
            d = d.plusDays(1)
        }
        var n = 0
        val ms = before.atStartOfDay(zone).toInstant().toEpochMilli()
        db.runInTransaction(Runnable { n = r.pruneTelemetry(ms / 60_000) + r.pruneBreaker(ms / 1000) + r.pruneLoad(ms) })
        return n
    }
}
