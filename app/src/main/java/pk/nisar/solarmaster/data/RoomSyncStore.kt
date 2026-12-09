package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.*

/**
 * The phone's Room tables as a [SyncStore]. Rows are append-only with increasing ids, so "sent" is a high-water id per table plus the
 * ids this phone inserted from the server (which must not be sent back). The meter selection a reading belongs to is exchanged by its
 * time, because local ids mean nothing on another phone.
 */
class RoomSyncStore(private val deviceId: String) : SyncStore {
    private fun db() = History.meterDatabase() ?: error("History is not ready")

    override var cursor: Long
        get() = Store.l("shared_cursor", 0L)
        set(v) = Store.quiet("shared_cursor", v)
    override val installNonce: String get() = Store.s("sync_nonce", "").ifEmpty { java.util.UUID.randomUUID().toString().replace("-", "").also { Store.quiet("sync_nonce", it) } }

    private fun high(t: String) = Store.l("sync_pushed_$t", 0L)
    private fun appliedIds(t: String): Set<Long> = Store.s("sync_applied_$t", "").split(',').mapNotNull { it.toLongOrNull() }.toSet()
    private fun markApplied(t: String, id: Long) { Store.quiet("sync_applied_$t", (appliedIds(t) + id).toList().sorted().takeLast(2000).joinToString(",")) }

    override fun markPushed(table: String, localId: Long) {
        // Only advance the high-water mark across ids that are sent or came from the server, never past an unsent local row.
        val applied = appliedIds(table); var h = high(table)
        if (localId > h) {
            val gaps = (h + 1 until localId).any { it !in applied }
            if (!gaps) { h = localId; while ((h + 1) in applied) h++ ; Store.quiet("sync_pushed_$table", h); Store.quiet("sync_applied_$table", applied.filter { it > h }.joinToString(",")) }
            else markApplied(table, localId)                                   // out-of-order success is remembered as "done"
        }
    }

    private fun <T> unsent(table: String, limit: Int, load: (Long, Int) -> List<Pair<Long, T>>): List<Pair<Long, T>> {
        val applied = appliedIds(table)
        return load(high(table), limit + applied.size).filter { it.first !in applied }.take(limit)
    }

    override fun pendingMeter(limit: Int): List<Pair<Long, PortableMeterRow>> = unsent("meter", limit) { after, n ->
        val dao = db().meterJournal()
        dao.pendingAfter(after, n).map { r ->
            val gen = if (r.kind == "observation" && r.generation != 0L) dao.byId(r.generation)?.atMs ?: 0L else 0L
            r.id to PortableMeterRow(r.meter, r.kind, r.atMs, r.value, gen, r.periodStart.take(80), r.uncertainty, deviceId)
        }
    }

    override fun pendingBills(limit: Int): List<Pair<Long, PortableBill>> = unsent("bill", limit) { after, n ->
        db().bills().pendingAfter(after, n).map { it.id to PortableBill(it.meter, it.revision, it.details.readingDate, it.savedAt, it.provenance, detailsOf(it.details)) }
    }

    override fun pendingMaint(limit: Int): List<Pair<Long, PortableMaint>> = unsent("maint", limit) { after, n ->
        db().maintenance().pendingAfter(after, n).map { it.id to PortableMaint(it.task.take(40), it.atMs, it.kind.take(24), it.dueDate.take(10), it.intervalDays, it.lastChecked.take(10), it.outcome.take(40), it.reason.take(300), it.note.take(500), it.profile.take(80)) }
    }

    override fun applyMeter(row: PortableMeterRow): Applied {
        val d = db(); var result = Applied.EXISTS
        d.runInTransaction(Runnable {
            val dao = d.meterJournal()
            if (dao.find(row.kind, row.meter, row.atMs) != null) return@Runnable
            val local = if (row.kind == "observation" && row.generation != 0L) (dao.selectionAt(row.generation)?.id ?: run { result = Applied.DEFERRED; return@Runnable }) else 0L
            val id = dao.insert(MeterJournalRow(atMs = row.atMs, kind = row.kind, meter = row.meter, value = row.value, generation = local, periodStart = row.periodStart, uncertainty = row.uncertainty))
            markApplied("meter", id); result = Applied.INSERTED
        })
        return result
    }

    override fun applyBill(bill: PortableBill): Applied {
        val d = db(); var result = Applied.EXISTS
        d.runInTransaction(Runnable {
            val dao = d.bills()
            val same = dao.exact(bill.meter, bill.readingDate, bill.revision)
            if (same != null) { if (detailsOf(same.details) != bill.details && !equalLoose(detailsOf(same.details), bill.details)) result = Applied.CONFLICT; return@Runnable }
            val previous = dao.exact(bill.meter, bill.readingDate, bill.revision - 1)?.id
            val id = dao.add(BillRecord(meter = bill.meter, revision = bill.revision, previousId = previous, savedAt = bill.savedAt, provenance = bill.provenance, details = detailsFrom(bill.details)))
            markApplied("bill", id); result = Applied.INSERTED
        })
        return result
    }

    override fun applyMaint(row: PortableMaint): Applied {
        val d = db(); var result = Applied.EXISTS
        d.runInTransaction(Runnable {
            val dao = d.maintenance()
            if (dao.exact(row.task, row.atMs, row.kind) != null) return@Runnable
            val id = dao.insert(MaintenanceRow(task = row.task, atMs = row.atMs, kind = row.kind, dueDate = row.dueDate, intervalDays = row.intervalDays, lastChecked = row.lastChecked,
                outcome = row.outcome, reason = row.reason, note = row.note, profile = row.profile))
            markApplied("maint", id); result = Applied.INSERTED
        })
        return result
    }

    private val kinds = mapOf("rate" to 'f', "capacity_w" to 'f', "panel_w" to 'f', "lat" to 'f', "lon" to 'f', "reading_day" to 'i', "switch_a" to 'i', "switch_b" to 'i', "pump_month" to 'f', "warn_levels" to 's', "reminder_times" to 's', "ai_auto" to 'b')
    override fun prefs(): Map<String, String> = kinds.keys.mapNotNull { k -> Store.rawPref(k)?.let { k to it } }.toMap()
    override fun lastSeenPrefs(): Map<String, String> = kinds.keys.mapNotNull { k -> Store.s("seen_pref_$k", "").takeIf { it.isNotEmpty() }?.let { k to it } }.toMap()
    override fun setPrefs(applied: Map<String, String>) {
        for ((k, v) in applied) { val kind = kinds[k] ?: continue; Store.setRawPref(k, v, kind); Store.quiet("seen_pref_$k", v) }
    }

    // Daily totals: sent again whenever they change (the current day keeps growing), received only by phones with no inverter key.
    private fun dayHash(d: DayUsage) = listOf(d.pv, d.pvBatt, d.gridBatt, d.battLoad, d.gridLoad, d.outLoad, d.peakPv, d.peakLoad).joinToString(",") { "%.3f".format(java.util.Locale.US, it) }.hashCode().toString(16)
    private fun sentDays(): Map<String, String> = Store.s("day_sent", "").split(';').mapNotNull { it.split('=').takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap()
    override fun pendingDays(limit: Int): List<PortableDay> {
        val sent = sentDays()
        return Store.days.values.filter { sent[it.date] != dayHash(it) }.take(limit).map { PortableDay(it.date, it.pv, it.pvBatt, it.gridBatt, it.battLoad, it.gridLoad, it.outLoad, it.peakPv, it.peakLoad) }
    }
    override fun markDayPushed(d: PortableDay) {
        val h = dayHash(DayUsage(d.date, d.pv, d.pvBatt, d.gridBatt, d.battLoad, d.gridLoad, d.outLoad, d.peakPv, d.peakLoad))
        val m = sentDays().toMutableMap(); m[d.date] = h
        Store.quiet("day_sent", m.entries.sortedBy { it.key }.takeLast(420).joinToString(";") { "${it.key}=${it.value}" })
    }
    override fun applyDay(d: PortableDay): Applied {
        if (Store.apiKey.isNotEmpty()) return Applied.EXISTS                 // a phone with its own inverter data keeps it
        val n = DayUsage(d.date, d.pv, d.pvBatt, d.gridBatt, d.battLoad, d.gridLoad, d.outLoad, d.peakPv, d.peakLoad)
        if (Store.days[d.date] == n) return Applied.EXISTS
        Store.putDays(listOf(n)); return Applied.INSERTED
    }

    companion object {
        fun detailsOf(d: BillDetails): Map<String, Any?> = linkedMapOf("readingDate" to d.readingDate, "units" to d.units, "amount" to d.amount, "previous" to d.previous, "current" to d.current,
            "classification" to d.classification, "fpa" to d.fpa, "taxes" to d.taxes, "fees" to d.fees, "subsidy" to d.subsidy)
        private fun num(v: Any?): Long? = (v as? Number)?.toLong()
        fun detailsFrom(m: Map<String, Any?>) = BillDetails(m["readingDate"] as String, num(m["units"]) ?: 0, num(m["amount"]) ?: 0, num(m["previous"]), num(m["current"]),
            (m["classification"] as? String) ?: "Unknown", num(m["fpa"]), num(m["taxes"]), num(m["fees"]), num(m["subsidy"]))
        /** JSON hands back Int where the phone holds Long; compare by value. */
        fun equalLoose(a: Map<String, Any?>, b: Map<String, Any?>) = a.keys == b.keys && a.keys.all { k -> val x = a[k]; val y = b[k]; if (x is Number && y is Number) x.toLong() == y.toLong() else x == y }
    }
}
