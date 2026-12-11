package pk.nisar.solarmaster.data

import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.*

/**
 * LAI-07, revised for LAI-FINAL-05: applies [DataRetention] once a day on the deciding phone (a secondary phone holds only what it
 * received).
 *
 * A day's permanent summary is made from QUALIFIED evidence only: verified sources of this installation (any inverter epoch), one
 * reading per minute, conflicts left out and counted, unconfirmed sources kept apart; battery figures are tied to the bank in use
 * that day and withheld when the bank changed during it. The summary is (re)made from the raw data in the same transaction that
 * prunes that day, so whatever arrived or was re-qualified before pruning — late imports, corrections, a source the owner has since
 * confirmed — is in it. Readings that arrive for a day already pruned are counted on that day's summary, never merged into it.
 *
 * Nothing is pruned while the archive (when configured) has not verifiably stored it: rows changed since the last verified archive
 * stay, whatever their age; and nothing before the cutoff goes while an open episode depends on it. Every step is per day and
 * atomic, so an interruption leaves either the day as it was or the day summarised and pruned. Permanent tables are never touched.
 */
object RetentionRepository {
    data class Report(val hold: DataRetention.Hold, val summarised: Int, val telemetry: Int, val breaker: Int, val load: Int, val decisions: Int)
    @Volatile internal var database: () -> HistoryDatabase? = { History.meterDatabase() }
    /** Set by the archive (LAI-08): the last date whose raw data is verifiably stored in the archive; null when not configured. */
    @Volatile var archive: () -> Pair<Boolean, java.time.LocalDate?> = { false to null }
    /** Set by the archive: change-capture entries up to this are verifiably archived; null when no archive is configured. */
    @Volatile var archivedChanges: () -> Long? = { null }

    @Volatile var last: Report? = null; private set
    /** Once a day, on the experience worker; safe to call every tick. */
    fun maybeRun(now: Long) {
        val day = MeterAccounting.date(now).toString()
        if (Store.s("retention_last_day", "") == day) return
        Store.quiet("retention_last_day", day)
        ExperienceRepository.run { last = run(now) }
    }

    private fun minute(d: java.time.LocalDate) = d.atStartOfDay(MeterAccounting.zone).toEpochSecond() / 60

    /** The qualified permanent summary of [d] from what is stored now. */
    internal fun summarise(db: HistoryDatabase, d: java.time.LocalDate, now: Long, previous: DailySummary?): DailySummary {
        val all = db.sources().all()
        val inverterKeys = all.filter { it.kind == HistoryIdentity.INVERTER }.map { it.sourceKey }
        val origin = all.associate { it.sourceKey to it.model().origin }
        val epoch = all.associate { it.sourceKey to it.equipmentEpoch }
        val trusted = HistorySources.household(db, HistoryIdentity.INVERTER).toSet()
        val raw = if (inverterKeys.isEmpty()) emptyList() else db.telemetry().rangeFor(inverterKeys, minute(d), minute(d.plusDays(1)))
        val q = DataRetention.qualify(raw.map { DataRetention.RawMinute(it.sourceKey, it.minute, origin[it.sourceKey] ?: SourceOrigin.LEGACY,
            History.fingerprint(it), DataRetention.Minute(it.pvW, it.loadW, it.chargeA, it.dischargeA, it.battV, it.reportedSoc)) }, trusted)
        val s = DataRetention.summarise(q.trusted)
        val dayStart = d.atStartOfDay(MeterAccounting.zone).toInstant().toEpochMilli(); val dayEnd = dayStart + 86_400_000L
        val banks = db.experience().profilesForInstallation("battery",DeviceLinkRepository.installationScope()).filter { it.startedAt < dayEnd && (it.retiredAt == null || it.retiredAt > dayStart) }.map { it.epochId }
        // A bank change during the day mixes two batteries: the battery figures of that day are not attributed to either.
        val oneBank = banks.size <= 1
        val unverified = if (q.unverified.isEmpty()) null else DataRetention.summarise(q.unverified).filterValues { it != null }
            .let { m -> JSONObject().apply { m.forEach { (k, v) -> put(k, v) }; put("minutes", q.unverified.size) }.toString() }
        return DailySummary(d.toString(), q.trusted.size, s["pvKwh"], s["loadKwh"], if (oneBank) s["chargeAh"] else null, if (oneBank) s["dischargeAh"] else null,
            if (oneBank) s["battMinV"] else null, if (oneBank) s["battMaxV"] else null, if (oneBank) s["socMin"] else null, if (oneBank) s["socMax"] else null,
            q.trustedSources.sorted().joinToString(",").take(400), previous?.createdAt ?: now,
            quality = DataRetention.quality(q), installation = DeviceLinkRepository.installationScope(), batteryEpoch = banks.joinToString(",").ifEmpty { null },
            inverterEpochs = q.trustedSources.mapNotNull { epoch[it] }.distinct().sorted().joinToString(",").ifEmpty { null },
            unverifiedMinutes = q.unverified.size, conflictMinutes = q.conflictMinutes, lateRows = previous?.lateRows ?: 0, unverified = unverified,
            version = (previous?.version ?: 0) + 1, updatedAt = now)
    }

    /** Rows of [table] in [where] that may go: not changed since the last verified archive (when an archive is configured). */
    private fun deleteGated(sql: SupportSQLiteDatabase, table: String, where: String, args: Array<Any?>, mark: Long?): Int =
        sql.delete(table, where + (mark?.let { " AND " + "rowid NOT IN (SELECT rid FROM archive_change WHERE tbl = '$table' AND seq > $it)" } ?: ""), args)

    /**
     * One day, inside the caller's transaction. A day whose raw data was already pruned only counts what arrived since (its summary
     * is final). Otherwise the summary is re-made from what is stored now, and the day's raw rows are removed only when none of them
     * is still waiting for the archive ([mark]); a day with waiting rows keeps all of them and is re-summarised next time.
     */
    private fun pruneDay(db: HistoryDatabase, sql: SupportSQLiteDatabase, day: java.time.LocalDate, now: Long, mark: Long?): Int {
        val r = db.retention()
        val existing = r.summary(day.toString())
        val window = "minute >= ? AND minute < ?"; val args = arrayOf<Any?>(minute(day), minute(day.plusDays(1)))
        fun count(extra: String = "") = sql.query("SELECT COUNT(*) FROM telemetry WHERE $window$extra", args).use { it.moveToFirst(); it.getInt(0) }
        val waiting = mark?.let { count(" AND rowid IN (SELECT rid FROM archive_change WHERE tbl = 'telemetry' AND seq > $it)") } ?: 0
        // Summaries from before this distinction: if fewer rows remain than it counted, its raw data has already gone.
        val final = existing != null && (existing.rawPruned || (existing.quality == "LEGACY" && count() < existing.minutes))
        if (final) {
            val n = deleteGated(sql, "telemetry", window, args, mark)
            if (n > 0) r.putSummary(existing!!.copy(lateRows = existing.lateRows + n, rawPruned = true, updatedAt = now))
            return n
        }
        val s = summarise(db, day, now, existing)
        if (waiting > 0) { r.putSummary(s); return 0 }
        val n = sql.delete("telemetry", window, args)
        r.putSummary(s.copy(rawPruned = true))
        return n
    }

    fun run(now: Long = System.currentTimeMillis()): Report? {
        val db = database() ?: return null
        if (DeviceLinkRepository.member && !DeviceLinkRepository.mayDecide()) {
            // A phone without authority prunes nothing, but its change-capture bookkeeping must not grow without end: it is cleared,
            // and should this phone archive again later, its next archive is a full snapshot (nothing changed is ever missed).
            runCatching { val sql = db.openHelper.writableDatabase; if (ChangeCapture.maxSeq(sql) > 0) { ChangeCapture.trim(sql, ChangeCapture.maxSeq(sql)); Store.quiet(ArchiveRepository.CAPTURE_GAP, true) } }
            return null
        }
        val r = db.retention(); val zone = MeterAccounting.zone
        val sql = db.openHelper.writableDatabase
        val today = MeterAccounting.date(now)
        val mark = archivedChanges()
        // Without an archive, change-capture entries serve nobody: they are cleared (the first archive will be a full snapshot).
        if (mark == null) runCatching { ChangeCapture.trim(sql, ChangeCapture.maxSeq(sql)) }
        val oldest = r.firstMinute()?.let { java.time.Instant.ofEpochSecond(it * 60).atZone(zone).toLocalDate() }
        val (configured, through) = archive()
        var plan = DataRetention.plan(today, oldest, { r.summary(it.toString()) != null }, configured, through, 0)
        var made = 0
        // Summaries first, even while pruning is held, so nothing old is ever without one.
        for (d in plan.summariseDates.take(400)) { r.putSummary(summarise(db, d, now, null)); made++ }
        if (made > 0) plan = DataRetention.plan(today, oldest, { r.summary(it.toString()) != null }, configured, through, 0)
        val cutoffMs = plan.cutoffDate.atStartOfDay(zone).toInstant().toEpochMilli()
        if (plan.hold == DataRetention.Hold.NONE && r.openEpisodesBefore(cutoffMs) > 0) plan = plan.copy(hold = DataRetention.Hold.OPEN_EPISODES)
        if (plan.hold != DataRetention.Hold.NONE) return Report(plan.hold, made, 0, 0, 0, 0)
        var t = 0
        var d = oldest!!
        var days = 0
        while (d.isBefore(plan.cutoffDate) && ++days <= 400) {
            // LAI-FINAL-06: a phone that loses authority mid-run stops; the next controller continues from where the days stand.
            if (DeviceLinkRepository.member && !DeviceLinkRepository.mayDecide()) break
            val day = d
            db.runInTransaction(Runnable { t += pruneDay(db, sql, day, now, mark) })
            d = d.plusDays(1)
        }
        var b = 0; var l = 0; var dcs = 0
        db.runInTransaction(Runnable {
            b = deleteGated(sql, "breaker", "epochSec < ?", arrayOf(cutoffMs / 1000), mark)
            l = deleteGated(sql, "load_sample", "atMs < ?", arrayOf(cutoffMs), mark)
            // Routine HOLD traces only: requests, alerts and anything an interlock touched are significant and stay.
            dcs = deleteGated(sql, "decision", "time < ? AND action = 'HOLD' AND reasons NOT LIKE '%INTERLOCK%' AND reasons NOT LIKE '%FAULT%'", arrayOf(cutoffMs), mark)
        })
        return Report(DataRetention.Hold.NONE, made, t, b, l, dcs)
    }

    /**
     * The owner's explicit deletion of raw readings before [before] (LAI-07 owner control). Each day is summarised from qualified
     * evidence in the same transaction that deletes it, so the permanent summaries, episodes, knowledge, bills, ledger and equipment
     * history are unaffected. This is the owner's decision: it does not wait for the archive. Returns rows deleted.
     */
    fun ownerDeleteRaw(before: java.time.LocalDate, now: Long = System.currentTimeMillis()): Int {
        val db = database() ?: return 0
        val r = db.retention(); val zone = MeterAccounting.zone
        val sql = db.openHelper.writableDatabase
        var d = r.firstMinute()?.let { java.time.Instant.ofEpochSecond(it * 60).atZone(zone).toLocalDate() } ?: return 0
        var n = 0
        while (d.isBefore(before)) {
            val day = d
            db.runInTransaction(Runnable { n += pruneDay(db, sql, day, now, null) })
            d = d.plusDays(1)
        }
        val ms = before.atStartOfDay(zone).toInstant().toEpochMilli()
        db.runInTransaction(Runnable { n += r.pruneBreaker(ms / 1000) + r.pruneLoad(ms) })
        return n
    }
}
