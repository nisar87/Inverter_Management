package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.*

/**
 * The phone's Room tables as a [SyncStore]. Rows are append-only with increasing ids, so "sent" is a high-water id per table plus the
 * ids this phone inserted from the server (which must not be sent back). The meter selection a reading belongs to is exchanged by its
 * time, because local ids mean nothing on another phone.
 *
 * Everything this class remembers about the exchange (cursor, high-water marks, conflicts, sent values) lives under [scope], derived from
 * the server origin and this phone's device id, so switching to another server or installation never reuses another installation's
 * progress. A run that started for one scope keeps writing only to that scope.
 */
class RoomSyncStore private constructor(private val deviceId:String, private val scope:String,
    private val knowledgeInstallation:String?,
    private val billUploadable:(Long,Int)->Boolean):SyncStore {
    /** Existing local/fixture callers retain their original constructor. Production shared sync passes a bound knowledge installation. */
    constructor(deviceId:String,scope:String="x",billUploadable:(Long,Int)->Boolean={id,meter->BillAuthority.uploadable(id,meter)}):
        this(deviceId,scope,null,billUploadable)
    constructor(deviceId:String,scope:String,knowledgeInstallation:String):
        this(deviceId,scope,knowledgeInstallation,{id,meter->BillAuthority.uploadable(id,meter)}){
        require(knowledgeInstallation.isNotBlank())
    }
    override fun applyEquipment(current: Map<String, String>, since: Map<String, Long>) {
        for ((kind, id) in current) if (kind in setOf("inverter", "breaker")) {
            Store.quiet(ns + "equip_$kind", id)
            since[kind]?.let { Store.quiet(ns + "equip_${kind}_at", it) }
        }
    }
    // GAP-18: the equipment book travels with the shared data; this phone remembers what it has sent per installation scope.
    private fun sentBook(): Set<String> = Store.s(ns + "equipbook_sent", "").split(",").filter { it.isNotEmpty() }.toSet()
    override fun equipmentBook(): List<Triple<String, org.json.JSONObject, String>> {
        val sent = sentBook()
        return pk.nisar.solarmaster.data.db.EquipmentBookRepository.portable().map { (t, p) ->
            Triple(t, p, java.security.MessageDigest.getInstance("SHA-256").digest((t + p.toString()).toByteArray()).joinToString("") { "%02x".format(it) })
        }.filter { it.third !in sent }
    }
    override fun markEquipmentSent(hash: String) { Store.quiet(ns + "equipbook_sent", (sentBook() + hash).toList().takeLast(400).joinToString(",")) }
    override fun applyEquipmentBook(type: String, payload: org.json.JSONObject) {
        runCatching { pk.nisar.solarmaster.data.db.EquipmentBookRepository.applyRemote(type, payload) }
    }
    // LAI-11: independent cursor per table. The v2 namespace deliberately replays all historical rows
    // once to repair records skipped by the old timestamp-only watermark. Server upserts are idempotent.
    private val knowledgeTables=listOf("equipment_profile","knowledge_item","experience_episode","ai_consultation")
    // v3 scopes the forward cursor AND periodic repair pass to the exact logical installation.
    // Never reuse a legacy unscoped watermark when a phone is paired to a different site.
    private fun knowledgeNs()=if(knowledgeInstallation==null)ns+"kn_v2_" else ns+"kn_v3_"+knowledgeInstallation+"_"
    private fun cursorKey(table:String)=knowledgeNs()+table
    private fun knowledgeCursor(table:String):Pair<Long,String>{
        val saved=Store.s(cursorKey(table),"")
        return runCatching{org.json.JSONArray(saved).let{it.getLong(0) to it.getString(1)}}.getOrDefault(0L to "")
    }
    private fun saveKnowledgeCursor(table:String,at:Long,key:String){
        Store.quiet(cursorKey(table),org.json.JSONArray().put(at).put(key).toString())
    }
    override fun knowledge(limit:Int):List<Pair<org.json.JSONObject,Pair<String,Long>>> {
        val d=db();val out=ArrayList<Pair<org.json.JSONObject,Pair<String,Long>>>()
        val now=System.currentTimeMillis()
        for(t in knowledgeTables){
            if(out.size>=limit)break
            var (at,key)=knowledgeCursor(t)
            val sweepKey=knowledgeNs()+"sweep_"+t
            var rows=RecoveryRepository.changedRows(d,t,at,limit-out.size,key,knowledgeInstallation)
            val swept=Store.l(sweepKey,0)
            if(swept==0L)Store.quiet(sweepKey,now)
            // A bounded repair sweep also covers late backfill, clock rollback, and changes
            // with the same timestamp to a key already passed by the forward cursor.
            if(rows.isEmpty() && swept!=0L && (now<swept || now-swept>=86_400_000L)){
                saveKnowledgeCursor(t,0,"");Store.quiet(sweepKey,now)
                rows=RecoveryRepository.changedRows(d,t,0,limit-out.size,"",knowledgeInstallation)
            }
            for((stamp,row) in rows){
                val natural=RecoveryRepository.knowledgeKey(t,row)
                out+=org.json.JSONObject().put("table",t).put("key",natural).put("updatedAt",stamp).put("row",row) to (t to stamp)
            }
        }
        return out
    }
    override fun markKnowledgeRow(payload:org.json.JSONObject,table:String,updatedAt:Long){
        require(table in knowledgeTables && payload.getString("table")==table && payload.getLong("updatedAt")==updatedAt)
        require(knowledgeInstallation==null||payload.getJSONObject("row").opt("installation")==knowledgeInstallation)
        saveKnowledgeCursor(table,updatedAt,payload.getString("key"))
    }
    override fun applyKnowledge(payload: org.json.JSONObject) {
        val table=payload.getString("table")
        val row=payload.getJSONObject("row")
        require(table in knowledgeTables && RecoveryRepository.knowledgeKey(table,row)==payload.getString("key"))
        // Let database exceptions reach SharedSyncEngine; a failed apply must not silently advance its cursor.
        val changed=RecoveryRepository.upsertJson(db(),table,row,knowledgeInstallation)
        if(changed&&table=="knowledge_item")ExperienceRecall.invalidate()
    }
    override fun applyBudget(type: String, payload: org.json.JSONObject) {
        runCatching {
            if (type == "budget.exception.close") BudgetExceptionRepository.recordClose(payload.getString("exceptionId"))
            else BudgetExceptionRepository.record(pk.nisar.solarmaster.core.BudgetException(payload.getString("exceptionId"), payload.getInt("meter"),
                payload.getLong("upToHundredths"), payload.getString("reason"), payload.getLong("openedAtMs"), payload.getLong("expiresAtMs"), false,
                payload.optString("accountEpoch", "").ifEmpty { null }, payload.optString("periodStart", "").ifEmpty { null }))
        }
    }
    override fun applyAlertAck(alertId: String) = SharedAlerts.applyAck(alertId)
    override fun applyAlert(payload: org.json.JSONObject) { SharedAlerts.Alert.parse(payload)?.let { SharedAlerts.receive(it) } }
    override fun applyConfirmation(kind: String, equipment: String, range: pk.nisar.solarmaster.core.DayBinding.Range) =
        HistoryConfirmations.record(kind, equipment, range)
    private fun db() = History.meterDatabase() ?: error("History is not ready")
    private val ns = "sync_${scope}_"
    init { migrateLegacy() }

    /** The first build kept this state under global names. The first scope to open adopts it once (an explicit, one-time migration). */
    private fun migrateLegacy() {
        if (Store.s("sync_legacy_done", "").isNotEmpty()) return
        Store.quiet("sync_legacy_done", scope)
        val old = Store.l("shared_cursor", 0L)
        if (old > 0) Store.quiet(ns + "cursor", old)
        for (t in listOf("meter", "bill", "maint")) {
            Store.l("sync_pushed_$t", 0L).takeIf { it > 0 }?.let { Store.quiet(ns + "pushed_$t", it) }
            Store.s("sync_applied_$t", "").takeIf { it.isNotEmpty() }?.let { Store.quiet(ns + "applied_$t", it) }
        }
        Store.s("day_sent", "").takeIf { it.isNotEmpty() }?.let { Store.quiet(ns + "day_sent", it) }
    }

    override val cursor: Long get() = Store.l(ns + "cursor", 0L)
    override val installNonce: String get() = Store.s("sync_nonce", "").ifEmpty { java.util.UUID.randomUUID().toString().replace("-", "").also { Store.quiet("sync_nonce", it) } }

    private fun high(t: String) = Store.l(ns + "pushed_$t", 0L)
    private fun appliedIds(t: String): Set<Long> = Store.s(ns + "applied_$t", "").split(',').mapNotNull { it.toLongOrNull() }.toSet()
    private fun markApplied(t: String, id: Long) { Store.quiet(ns + "applied_$t", (appliedIds(t) + id).toList().sorted().takeLast(2000).joinToString(",")) }

    override fun markPushed(table: String, localId: Long) {
        // Only advance the high-water mark across ids that are sent or came from the server, never past an unsent local row.
        val applied = appliedIds(table); var h = high(table)
        if (localId > h) {
            val gaps = (h + 1 until localId).any { it !in applied }
            if (!gaps) { h = localId; while ((h + 1) in applied) h++ ; Store.quiet(ns + "pushed_$table", h); Store.quiet(ns + "applied_$table", applied.filter { it > h }.joinToString(",")) }
            else markApplied(table, localId)                                   // out-of-order success is remembered as "done"
        }
    }

    override fun markRefused(table: String, localId: Long, reason: String) {
        // The row is kept in its table and listed as a conflict; it is only removed from the "still to send" set so it is not retried every round.
        recordConflict(SyncConflict(table, "local#$localId", reason, System.currentTimeMillis()))
        if(table=="meter" && db().meterJournal().byId(localId)?.kind in setOf("selection","observation")){
            Store.markMeterSelectionConflict()
            MeterRepository.invalidateSelectionBudget()
        }
        markPushed(table, localId)
    }

    override fun conflicts(): List<SyncConflict> = Store.s(ns + "conflicts", "").split('\n').mapNotNull { l ->
        l.split('\t').takeIf { it.size == 4 }?.let { SyncConflict(it[0], it[1], it[2], it[3].toLongOrNull() ?: 0) } }
    override fun recordConflict(c: SyncConflict) {
        val all = (conflicts().filterNot { it.table == c.table && it.key == c.key } + c).takeLast(100)
        Store.quiet(ns + "conflicts", all.joinToString("\n") { listOf(it.table, it.key, it.reason.replace(Regex("[\\t\\n]"), " ").take(120), it.atMs).joinToString("\t") })
    }

    private fun failures(): Map<Long, Int> = Store.s(ns + "failures", "").split(',').mapNotNull { it.split(':').takeIf { p -> p.size == 2 }?.let { p -> (p[0].toLongOrNull() ?: return@let null) to (p[1].toIntOrNull() ?: 0) } }.toMap()
    override fun noteFailure(rev: Long): Int {
        val m = failures().toMutableMap(); val n = (m[rev] ?: 0) + 1; m[rev] = n
        Store.quiet(ns + "failures", m.entries.sortedBy { it.key }.takeLast(50).joinToString(",") { "${it.key}:${it.value}" }); return n
    }

    private fun <T> unsent(table: String, limit: Int, load: (Long, Int) -> List<Pair<Long, T>>): List<Pair<Long, T>> {
        val applied = appliedIds(table)
        return load(high(table), limit + applied.size).filter { it.first !in applied }.take(limit)
    }

    override fun pendingMeter(limit: Int): List<Pair<Long, PortableMeterRow>> = unsent("meter", limit) { after, n ->
        val dao = db().meterJournal()
        dao.pendingAfter(after, n).map { r ->
            val selection=if(r.kind=="observation" && r.generation!=0L)dao.byId(r.generation)?.takeIf{it.kind=="selection"}else null
            val portable=when(r.kind){"selection"->r.periodStart;"observation"->selection?.periodStart;else->null}
                ?.takeIf(SelectionIdentity::valid)
            val gen=selection?.atMs ?:0L
            val meter=if(r.kind=="observation" && (selection==null || selection.meter!=r.meter)) -1 else r.meter
            r.id to PortableMeterRow(meter,r.kind,r.atMs,r.value,if(meter==r.meter)gen else 0L,
                r.periodStart.take(80),r.uncertainty,deviceId,portable?.takeIf{meter==r.meter})
        }
    }

    // CP1-07: a bill goes up only under the authority that confirmed it; others wait for the owner's review on this controller.
    override fun pendingBills(limit: Int): List<Pair<Long, PortableBill>> = unsent("bill", limit) { after, n ->
        db().bills().pendingAfter(after, n).filter { billUploadable(it.id, it.meter) }
            .map { it.id to PortableBill(it.meter, it.revision, it.details.readingDate, it.savedAt, it.provenance, detailsOf(it.details), BillAuthority.accountOf(it.id)) }
    }

    /** CP1-07: what became of a local bill in this installation's outbox. */
    fun billStatus(id: Long, meter: Int? = null): BillAuthority.Status {
        val refusal = conflicts().lastOrNull { it.table == "bill" && it.key == "local#$id" }?.reason
        // Acknowledged by the server, or arrived from it: both are part of the installation's record.
        val sent = refusal == null && (id <= high("bill") || id in appliedIds("bill"))
        return BillAuthority.status(id, sent, refusal, fromServer = false, meter = meter)
    }

    override fun pendingMaint(limit: Int): List<Pair<Long, PortableMaint>> = unsent("maint", limit) { after, n ->
        db().maintenance().pendingAfter(after, n).map { it.id to PortableMaint(it.task.take(40), it.atMs, it.kind.take(24), it.dueDate.take(10), it.intervalDays, it.lastChecked.take(10), it.outcome.take(40), it.reason.take(300), it.note.take(500), it.profile.take(80)) }
    }

    override fun applyMeter(row:PortableMeterRow):Applied{
        val d=db();var result=Applied.EXISTS
        d.runInTransaction(Runnable{
            val dao=d.meterJournal()
            fun conflict(reason:String){
                recordConflict(SyncConflict("meter","${row.kind}|${row.selectionId ?: row.atMs}",reason,System.currentTimeMillis()))
                Store.markMeterSelectionConflict()
                result=Applied.CONFLICT
            }
            if(row.selectionId!=null && (!SelectionIdentity.valid(row.selectionId) ||
                row.kind !in setOf("selection","observation"))){
                conflict("Invalid physical selection identity");return@Runnable
            }
            if(row.kind=="selection" && row.selectionId!=null && row.periodStart!=row.selectionId){
                conflict("Selection identity disagrees with stored record");return@Runnable
            }
            val local=if(row.kind=="observation" && row.generation!=0L){
                val candidates=if(row.selectionId!=null)dao.selectionsByPortable(row.selectionId) else dao.selectionsAt(row.generation)
                val resolved=SelectionIdentity.resolve(candidates.map{
                    SelectionIdentity.Fact(it.id,it.atMs,it.meter,it.periodStart.takeIf(SelectionIdentity::valid))
                },row.selectionId,row.generation,row.meter,row.atMs)
                if(resolved.problem==SelectionIdentity.Problem.MISSING){result=Applied.DEFERRED;return@Runnable}
                if(resolved.id==null){conflict("Ambiguous or mismatched observation selection");return@Runnable}
                resolved.id
            }else{
                if(row.kind=="observation" && (row.selectionId!=null || row.meter!=-1)){
                    conflict("Counter observation has no confirmed selection");return@Runnable
                }
                0L
            }
            val portableRows=if(row.kind=="selection" && row.selectionId!=null)dao.selectionsByPortable(row.selectionId) else null
            if(portableRows!=null && portableRows.size>1){
                conflict("Duplicate local selection identity");return@Runnable
            }
            val same=if(portableRows!=null)portableRows.singleOrNull() else dao.find(row.kind,row.meter,row.atMs)
            if(same!=null){
                if(same.value!=row.value || same.periodStart!=row.periodStart || same.uncertainty!=row.uncertainty ||
                    same.atMs!=row.atMs || same.meter!=row.meter || same.generation!=local){
                    conflict("Two phones recorded different values or selection references")
                }
                return@Runnable
            }
            if(row.kind=="selection"){
                // Arrival order is not physical order. An already allocated
                // observation after a new selection, or two same-time selections,
                // requires owner review instead of retroactive reassignment.
                val newer=dao.selectionsAfter(row.atMs)
                val tied=dao.selectionsAt(row.atMs)
                val late=dao.latest("observation")?.atMs?.let{it>=row.atMs}==true
                if(newer.isNotEmpty() || tied.isNotEmpty() || late){
                    conflict("Physical selection chronology disagrees; confirm and reconcile both meters")
                }
            }
            val id=dao.insert(MeterJournalRow(atMs=row.atMs,kind=row.kind,meter=row.meter,value=row.value,
                generation=local,periodStart=row.periodStart,uncertainty=row.uncertainty))
            markApplied("meter",id)
            if(result!=Applied.CONFLICT)result=Applied.INSERTED
        })
        if(result==Applied.CONFLICT)MeterRepository.invalidateSelectionBudget()
        return result
    }

    override fun applyBill(bill: PortableBill): Applied {
        val d = db(); var result = Applied.EXISTS
        d.runInTransaction(Runnable {
            val dao = d.bills()
            val same = dao.exact(bill.meter, bill.readingDate, bill.revision)
            if (same != null) {
                if (detailsOf(same.details) != bill.details && !equalLoose(detailsOf(same.details), bill.details)) {
                    recordConflict(SyncConflict("bill", "${bill.meter}|${bill.readingDate}|r${bill.revision}", "two phones saved different bill values", System.currentTimeMillis())); result = Applied.CONFLICT
                }
                return@Runnable
            }
            val previous = dao.exact(bill.meter, bill.readingDate, bill.revision - 1)?.id
            val id = dao.add(BillRecord(meter = bill.meter, revision = bill.revision, previousId = previous, savedAt = bill.savedAt, provenance = bill.provenance, details = detailsFrom(bill.details)))
            d.billAuthority().put(pk.nisar.solarmaster.data.db.BillAuthorityRow(id, "remote", bill.accountEpoch))
            markApplied("bill", id); result = Applied.INSERTED
        })
        return result
    }

    override fun applyMaint(row: PortableMaint): Applied {
        val d = db(); var result = Applied.EXISTS
        d.runInTransaction(Runnable {
            val dao = d.maintenance()
            val have = dao.exact(row.task, row.atMs, row.kind)
            if (have != null) {
                if (have.dueDate != row.dueDate || have.intervalDays != row.intervalDays || have.lastChecked != row.lastChecked || have.outcome != row.outcome || have.reason != row.reason || have.note != row.note || have.profile != row.profile) {
                    recordConflict(SyncConflict("maintenance", "${row.task}|${row.atMs}|${row.kind}", "two phones recorded different details", System.currentTimeMillis())); result = Applied.CONFLICT
                }
                return@Runnable
            }
            val id = dao.insert(MaintenanceRow(task = row.task, atMs = row.atMs, kind = row.kind, dueDate = row.dueDate, intervalDays = row.intervalDays, lastChecked = row.lastChecked,
                outcome = row.outcome, reason = row.reason, note = row.note, profile = row.profile))
            markApplied("maint", id); result = Applied.INSERTED
        })
        return result
    }

    private val kinds = mapOf("rate" to 'f', "capacity_w" to 'f', "panel_w" to 'f', "lat" to 'f', "lon" to 'f', "reading_day" to 'i', "switch_a" to 'i', "switch_b" to 'i', "pump_month" to 'f', "warn_levels" to 's', "reminder_times" to 's', "ai_auto" to 'b')
    override fun prefs(): Map<String, String> = kinds.keys.mapNotNull { k -> Store.rawPref(k)?.let { k to it } }.toMap()
    override fun lastSeenPrefs(): Map<String, String> = kinds.keys.mapNotNull { k -> Store.s(ns + "seen_$k", "").takeIf { it.isNotEmpty() }?.let { k to it } }.toMap()
    override fun markPrefsSent(sent: Map<String, String>) { for ((k, v) in sent) if (k in kinds) Store.quiet(ns + "seen_$k", v) }
    override fun commitPage(prefs: Map<String, String>, cursor: Long) {
        // One synchronous write holds the received settings, what was last seen, and the cursor together.
        Store.commitShared(ns + "cursor", cursor, prefs.filterKeys { it in kinds }.mapValues { (k, v) -> v to kinds.getValue(k) }, ns + "seen_")
    }

    // Daily totals: sent again whenever they change (the current day keeps growing), received only by phones with no inverter key.
    private fun dayHash(d: DayUsage, tag: String?) = (tag ?: "") + listOf(d.pv, d.pvBatt, d.gridBatt, d.battLoad, d.gridLoad, d.outLoad, d.peakPv, d.peakLoad).joinToString(",") { "%.3f".format(java.util.Locale.US, it) }.hashCode().toString(16)
    private fun sentDays(): Map<String, String> = Store.s(ns + "day_sent", "").split(';').mapNotNull { it.split('=').takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap()
    override fun pendingDays(limit: Int): List<PortableDay> {
        val sent = sentDays()
        return Store.days.values.filter { sent[it.date] != dayHash(it, Store.dayTag(it.date)) }.take(limit)
            .map { PortableDay(it.date, it.pv, it.pvBatt, it.gridBatt, it.battLoad, it.gridLoad, it.outLoad, it.peakPv, it.peakLoad, Store.dayTag(it.date)) }
    }
    override fun markDayPushed(d: PortableDay) {
        val h = dayHash(DayUsage(d.date, d.pv, d.pvBatt, d.gridBatt, d.battLoad, d.gridLoad, d.outLoad, d.peakPv, d.peakLoad), d.equipment)
        val m = sentDays().toMutableMap(); m[d.date] = h
        Store.quiet(ns + "day_sent", m.entries.sortedBy { it.key }.takeLast(420).joinToString(";") { "${it.key}=${it.value}" })
    }
    override fun applyDay(d: PortableDay): Applied {
        if (Store.apiKey.isNotEmpty()) return Applied.EXISTS                 // a phone with its own inverter data keeps it
        val n = DayUsage(d.date, d.pv, d.pvBatt, d.gridBatt, d.battLoad, d.gridLoad, d.outLoad, d.peakPv, d.peakLoad)
        if (Store.days[d.date] == n && Store.dayTag(d.date) == d.equipment) return Applied.EXISTS
        Store.putDays(listOf(n)) { d.equipment }; return Applied.INSERTED
    }

    companion object {
        /** The installation's current equipment identity for [kind], as last read from the server under [scope]; null when unknown. */
        fun equipment(scope: String, kind: String): String? = Store.s("sync_${scope}_equip_$kind", "").ifEmpty { null }
        fun equipmentSince(scope: String, kind: String): Long? = Store.l("sync_${scope}_equip_${kind}_at", 0).takeIf { it > 0 }
        fun detailsOf(d: BillDetails): Map<String, Any?> = linkedMapOf("readingDate" to d.readingDate, "units" to d.units, "amount" to d.amount, "previous" to d.previous, "current" to d.current,
            "classification" to d.classification, "fpa" to d.fpa, "taxes" to d.taxes, "fees" to d.fees, "subsidy" to d.subsidy)
        private fun num(v: Any?): Long? = (v as? Number)?.toLong()
        /** Units, amount and the date are required: a bill with a missing figure is refused, never stored as zero. */
        fun detailsFrom(m: Map<String, Any?>) = BillDetails(m["readingDate"] as? String ?: error("bill without a date"), num(m["units"]) ?: error("bill without units"), num(m["amount"]) ?: error("bill without an amount"),
            num(m["previous"]), num(m["current"]), (m["classification"] as? String) ?: "Unknown", num(m["fpa"]), num(m["taxes"]), num(m["fees"]), num(m["subsidy"]))
        /** JSON hands back Int where the phone holds Long; compare by value. */
        fun equalLoose(a: Map<String, Any?>, b: Map<String, Any?>) = a.keys == b.keys && a.keys.all { k -> val x = a[k]; val y = b[k]; if (x is Number && y is Number) x.toLong() == y.toLong() else x == y }
    }
}
