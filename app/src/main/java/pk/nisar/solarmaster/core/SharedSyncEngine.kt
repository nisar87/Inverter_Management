package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject

/** Portable forms of the phone's own rows: no local database ids, and the meter selection a reading belongs to is named by its time. */
data class PortableMeterRow(val meter: Int, val kind: String, val atMs: Long, val value: Long, val generation: Long, val periodStart: String, val uncertainty: Long, val source: String, val selectionId:String?=null)
data class PortableBill(val meter: Int, val revision: Int, val readingDate: String, val savedAt: Long, val provenance: String, val details: Map<String, Any?>,
                        /** FINAL-05: the billing account the bill was confirmed for; null while the meter had no bound account. */
                        val accountEpoch: String? = null)
data class PortableMaint(val task: String, val atMs: Long, val kind: String, val dueDate: String, val intervalDays: Int, val lastChecked: String, val outcome: String, val reason: String, val note: String, val profile: String)

data class PortableDay(val date: String, val pv: Double, val pvBatt: Double, val gridBatt: Double, val battLoad: Double, val gridLoad: Double, val outLoad: Double, val peakPv: Double, val peakLoad: Double,
                       /** The inverter identity the day was measured by (CP1-04); null = unknown. */
                       val equipment: String? = null)

enum class Applied { INSERTED, EXISTS, DEFERRED, CONFLICT }

/** A record that needs a person: a refused upload, or two phones that disagree. Kept durably; never silently dropped or marked as sent. */
data class SyncConflict(val table: String, val key: String, val reason: String, val atMs: Long)

/** What the sync needs from a phone's local storage. The Room-backed version lives in the data layer; tests use memory. */
interface SyncStore {
    /** Last server revision whose events were applied AND committed. Only [commitPage] may move it. */
    val cursor: Long
    /** Random per installation, so a reinstall that reuses the device id never repeats an old operation id. */
    val installNonce: String
    fun pendingMeter(limit: Int): List<Pair<Long, PortableMeterRow>>
    fun pendingBills(limit: Int): List<Pair<Long, PortableBill>>
    fun pendingMaint(limit: Int): List<Pair<Long, PortableMaint>>
    /** The server accepted this row (or already had it). */
    fun markPushed(table: String, localId: Long)
    /** The server refused this row for a reason that will not change. It stays on the phone, is recorded as a conflict, and is not retried. */
    fun markRefused(table: String, localId: Long, reason: String)
    fun conflicts(): List<SyncConflict>
    fun recordConflict(c: SyncConflict)
    fun applyMeter(row: PortableMeterRow): Applied
    fun applyBill(bill: PortableBill): Applied
    fun applyMaint(row: PortableMaint): Applied
    /** Shared (installation-wide, non-secret) preference values this phone holds now, and the last values it saw from the server. */
    fun prefs(): Map<String, String>
    fun lastSeenPrefs(): Map<String, String>
    /** Remember what this phone has sent (so it is not sent again). Never touches the cursor. */
    fun markPrefsSent(sent: Map<String, String>)
    /** One atomic step: take the server's preference values for this page AND move the cursor. A crash leaves both or neither. */
    fun commitPage(prefs: Map<String, String>, cursor: Long)
    /** Durable count of failed attempts to apply the event at [rev]; after a few, the event is quarantined as a conflict instead of blocking everything. */
    fun noteFailure(rev: Long): Int
    /** Daily energy totals. Only the phone that holds the inverter key has them first-hand; others receive them. */
    fun pendingDays(limit: Int): List<PortableDay> = emptyList()
    fun markDayPushed(d: PortableDay) {}
    fun applyDay(d: PortableDay): Applied = Applied.EXISTS
    /** The server's current installation-wide equipment identity per kind, as of the page just read. */
    fun applyEquipment(current: Map<String, String>, since: Map<String, Long> = emptyMap()) {}
    /** GAP-18: equipment-book entries this master has not sent yet: (type, payload, content hash). */
    fun equipmentBook(): List<Triple<String, JSONObject, String>> = emptyList()
    fun markEquipmentSent(hash: String) {}
    fun applyEquipmentBook(type: String, payload: JSONObject) {}
    /** LAI-11: permanent knowledge rows this controller has not sent yet: (payload, (table, updatedAt) to mark). */
    fun knowledge(limit: Int): List<Pair<JSONObject, Pair<String, Long>>> = emptyList()
    fun markKnowledgeSent(table: String, updatedAt: Long) {}
    /** Acknowledge this exact row, not every row sharing its timestamp. */
    fun markKnowledgeRow(payload: JSONObject, table: String, updatedAt: Long) = markKnowledgeSent(table,updatedAt)
    fun applyKnowledge(payload: JSONObject) {}
    /** GAP-07: the owner's budget exception opened or closed. */
    fun applyBudget(type: String, payload: JSONObject) {}
    /** GAP-04: an alert the master raised or cleared. */
    fun applyAlert(payload: JSONObject) {}
    fun applyAlertAck(alertId: String) {}
    /** CP1-04: the owner's shared history confirmation. */
    fun applyConfirmation(kind: String, equipment: String, range: DayBinding.Range) {}
}

data class SyncReport(val pushed: Int = 0, val applied: Int = 0, val deferred: Int = 0, val skipped: Int = 0, val conflicts: List<String> = emptyList(), val error: String? = null,
                      /** The round stopped on its time budget or because it was cancelled; the rest continues next round. */
                      val partial: Boolean = false) {
    val ok: Boolean get() = error == null
}

/**
 * One synchronization round: send what this phone has not sent, then take what others sent. Every write has a durable operation id
 * and a natural key on the server, so a retry, a second phone, or a reinstall can never count a reading, bill or inspection twice.
 *
 * - A row the server refuses for good is recorded as a conflict and kept (never marked as sent). A row refused because this phone is not
 *   the master is left for a later round.
 * - An unreachable server stops the round and leaves the rest for the next one.
 * - Received events are applied, then their page is committed together with the cursor; an event that cannot be applied holds the cursor
 *   back (and is quarantined after repeated failure), so nothing is skipped silently.
 * - The round is bounded in time and checks [valid] before every change, so a slow network cannot hold a heartbeat or outlive an
 *   unlink, re-enrolment or change of server. Nothing here can switch equipment.
 */
class SharedSyncEngine(private val link: DeviceLink, private val store: SyncStore, private val me: String, private val generation: () -> Long?, private val isMaster: () -> Boolean = { false },
                       private val valid: () -> Boolean = { true }, private val budgetMs: Long = 20_000L, private val clock: () -> Long = System::currentTimeMillis) {
    companion object {
        /** Settings every phone shares. Secrets (inverter, Tuya, OpenAI keys) and per-phone choices are deliberately absent. */
        val SHARED_PREFS = setOf("rate", "capacity_w", "panel_w", "lat", "lon", "reading_day", "switch_a", "switch_b", "pump_month", "warn_levels", "reminder_times", "ai_auto")
        private val PERMANENT = setOf("invalid", "fact_conflict", "too_old", "op_conflict", "expected_rev_required")
        private const val BATCH = 100
        private const val QUARANTINE_AFTER = 5
        fun meterPayload(r: PortableMeterRow): JSONObject = JSONObject().put("meter", r.meter).put("kind", r.kind).put("atMs", r.atMs).put("value", r.value)
            .put("generation", r.generation).put("uncertainty", r.uncertainty).put("source", r.source).apply { if (r.periodStart.isNotEmpty()) put("periodStart", r.periodStart); r.selectionId?.let{put("selectionId",it)} }
        fun billPayload(b: PortableBill): JSONObject = JSONObject().put("meter", b.meter).put("revision", b.revision).put("readingDate", b.readingDate).put("savedAt", b.savedAt)
            .also { j -> b.accountEpoch?.let { j.put("accountEpoch", it) } }
            .put("provenance", b.provenance).put("details", JSONObject().apply { b.details.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } })
        fun maintPayload(m: PortableMaint): JSONObject = JSONObject().put("task", m.task).put("atMs", m.atMs).put("kind", m.kind).put("dueDate", m.dueDate).put("intervalDays", m.intervalDays)
            .put("lastChecked", m.lastChecked).put("outcome", m.outcome).put("reason", m.reason).put("note", m.note).put("profile", m.profile)
        fun parseMeter(p: JSONObject) = PortableMeterRow(p.getInt("meter"), p.getString("kind"), p.getLong("atMs"), p.getLong("value"), p.optLong("generation", 0), p.optString("periodStart", ""), p.optLong("uncertainty", 0), p.optString("source", ""), if(p.isNull("selectionId"))null else p.getString("selectionId"))
        fun parseBill(p: JSONObject): PortableBill {
            val d = p.getJSONObject("details"); val m = HashMap<String, Any?>()
            d.keys().forEach { k -> m[k] = if (d.isNull(k)) null else d.get(k) }
            return PortableBill(p.getInt("meter"), p.getInt("revision"), p.getString("readingDate"), p.getLong("savedAt"), p.getString("provenance"), m,
                p.optString("accountEpoch", "").ifEmpty { null })
        }
        fun parseMaint(p: JSONObject) = PortableMaint(p.getString("task"), p.getLong("atMs"), p.getString("kind"), p.getString("dueDate"), p.getInt("intervalDays"), p.getString("lastChecked"), p.getString("outcome"), p.getString("reason"), p.getString("note"), p.getString("profile"))
    }


    private fun opId(prefix: String, id: Long) = "$prefix-${store.installNonce.take(12)}-$id".take(64)

    private enum class Sent { OK, REFUSED, LATER, STOP }

    private fun send(type: String, payload: JSONObject, op: String, reason: (String) -> Unit): Sent {
        val r = link.sharedEvent(type, payload, op, generation())
        return when {
            r.ok -> Sent.OK
            r.unreachable || r.code >= 500 || r.code == 429 || r.reason == "journal_fault" || r.reason == "journal_corrupt" || r.reason == "not_linked" || r.code == 401 -> Sent.STOP
            r.reason in setOf("not_controller","selection_missing") -> Sent.LATER                      // this phone is not the master (now): keep the row, try again later
            r.reason in PERMANENT || r.code in 400..409 -> { reason(r.reason ?: "refused"); Sent.REFUSED }
            else -> Sent.STOP
        }
    }

    fun cycle(): SyncReport {
        val deadline = clock() + budgetMs
        var pushed = 0; var skipped = 0; var later = 0; val conflicts = ArrayList<String>()
        fun stopped(why: String) = SyncReport(pushed, 0, later, skipped, conflicts, why)
        fun partial() = SyncReport(pushed, 0, later, skipped, conflicts, null, partial = true)
        fun more() = valid() && clock() < deadline
        for ((id, row) in store.pendingMeter(BATCH)) {
            if (!more()) return partial()
            var why = ""
            when (send("meter.row", meterPayload(row), opId("m", id)) { why = it }) {
                Sent.OK -> { store.markPushed("meter", id); pushed++ }
                Sent.REFUSED -> { store.markRefused("meter", id, why); conflicts += "meter ${row.kind} ${row.atMs}: $why"; skipped++ }
                Sent.LATER -> later++
                Sent.STOP -> return stopped("The server did not take the meter records. They stay on this phone and will be sent again.")
            }
        }
        for ((id, b) in store.pendingBills(BATCH)) {
            if (!more()) return partial()
            var why = ""
            when (send("bill.record", billPayload(b), opId("b", id)) { why = it }) {
                Sent.OK -> { store.markPushed("bill", id); pushed++ }
                Sent.REFUSED -> { store.markRefused("bill", id, why); conflicts += "bill ${b.readingDate}: $why"; skipped++ }
                Sent.LATER -> later++
                Sent.STOP -> return stopped("The server did not take the bills.")
            }
        }
        for ((id, m) in store.pendingMaint(BATCH)) {
            if (!more()) return partial()
            var why = ""
            when (send("maint.row", maintPayload(m), opId("t", id)) { why = it }) {
                Sent.OK -> { store.markPushed("maint", id); pushed++ }
                Sent.REFUSED -> { store.markRefused("maint", id, why); conflicts += "maintenance ${m.task}: $why"; skipped++ }
                Sent.LATER -> later++
                Sent.STOP -> return stopped("The server did not take the maintenance records.")
            }
        }
        if (isMaster()) for (d in store.pendingDays(60)) {
            if (!more()) return partial()
            val ok = listOf(d.pv, d.pvBatt, d.gridBatt, d.battLoad, d.gridLoad, d.outLoad, d.peakPv, d.peakLoad).all { it.isFinite() && it >= 0 && it < 1_000_000 }
            if (!ok) { store.markDayPushed(d); skipped++; continue }
            val p = JSONObject().put("date", d.date).put("pv", d.pv).put("pvBatt", d.pvBatt).put("gridBatt", d.gridBatt).put("battLoad", d.battLoad).put("gridLoad", d.gridLoad).put("outLoad", d.outLoad).put("peakPv", d.peakPv).put("peakLoad", d.peakLoad)
            d.equipment?.takeIf { Regex("^[a-f0-9]{32}$").matches(it) }?.let { p.put("equipment", it) }
            when (send("day.row", p, "d-${store.installNonce.take(8)}-${d.date}-${(d.hashCode().toLong() and 0xffffffffL).toString(16)}") { }) {
                Sent.OK, Sent.REFUSED -> { store.markDayPushed(d); pushed++ }
                Sent.LATER -> later++
                Sent.STOP -> return stopped("The server did not take the daily totals.")
            }
        }
        // GAP-18: the equipment book, assets before their records; the server drops what it already holds.
        if (isMaster()) for ((type, p, hash) in store.equipmentBook()) {
            if (!more()) return partial()
            var why = ""
            when (send(type, p, "eb-" + hash.take(40)) { why = it }) {
                Sent.OK -> { store.markEquipmentSent(hash); pushed++ }
                Sent.REFUSED -> { store.markEquipmentSent(hash); conflicts += "equipment ${p.optString("assetId", p.optString("id"))}: $why"; skipped++ }
                Sent.LATER -> later++
                Sent.STOP -> return stopped("The server did not take the equipment book.")
            }
        }
        // LAI-11: acknowledge exact records, including every equal-time row across partial batches.
        if (isMaster()) for ((p, mark) in store.knowledge(BATCH)) {
            if (!more()) return partial()
            if (!isMaster()) break
            val key=p.getString("key")
            // A stable digest covers the writer and entire payload, not a collidable 32-bit key hash.
            val op="kn-"+java.security.MessageDigest.getInstance("SHA-256")
                .digest((me+"|"+store.installNonce+"|"+p.toString()).toByteArray(Charsets.UTF_8))
                .take(30).joinToString(""){"%02x".format(it)}
            var why=""
            val result=if(key.length>200 || p.getJSONObject("row").toString().length>24_000) {
                why="knowledge_row_too_large";Sent.REFUSED
            } else send("knowledge.row",p,op){why=it}
            when(result){
                Sent.OK->{store.markKnowledgeRow(p,mark.first,mark.second);pushed++}
                Sent.REFUSED->{
                    // Only a genuinely newer server revision supersedes a local row. All other
                    // refusals remain visible conflicts; the original local record is retained.
                    if(why!="stale_revision"){
                        store.recordConflict(SyncConflict(mark.first,key.take(200),why,clock()))
                        conflicts+="knowledge "+key.take(200)+": "+why;skipped++
                    }
                    store.markKnowledgeRow(p,mark.first,mark.second)
                }
                Sent.LATER->{later++;break}
                Sent.STOP->return stopped("The server did not take the learned knowledge.")
            }
        }
        // Preferences: a value changed on this phone since it last saw the server's value is sent; the server keeps the latest write.
        val seen = store.lastSeenPrefs(); val sent = LinkedHashMap<String, String>()
        for ((k, v) in store.prefs()) if (k in SHARED_PREFS && seen[k] != v && v.length <= 200) {
            if (!more()) { if (sent.isNotEmpty()) store.markPrefsSent(sent); return partial() }
            when (send("pref.set", JSONObject().put("key", k).put("value", v), "p-${java.util.UUID.randomUUID().toString().replace("-", "").take(40)}") { conflicts += "setting $k: $it" }) {
                Sent.OK -> sent[k] = v
                Sent.REFUSED -> { sent[k] = v; skipped++ }
                Sent.LATER -> later++
                Sent.STOP -> { if (sent.isNotEmpty()) store.markPrefsSent(sent); return stopped("The server did not take the shared settings.") }
            }
        }
        if (sent.isNotEmpty()) store.markPrefsSent(sent)
        var applied = 0; var deferredCount = later
        var since = store.cursor
        while (true) {
            if (!valid()) return SyncReport(pushed, applied, deferredCount, skipped, conflicts, null, partial = true)
            val page = link.sharedState(since).value ?: return SyncReport(pushed, applied, deferredCount, skipped, conflicts, "The server could not be read just now.")
            val pagePrefs = LinkedHashMap<String, String>()
            var firstHeld: Long? = null
            for (e in page.events) {
                if (!valid()) return SyncReport(pushed, applied, deferredCount, skipped, conflicts, null, partial = true)   // nothing more is applied or committed
                val a = try {
                    when (e.type) {
                        "meter.row" -> store.applyMeter(parseMeter(e.payload))
                        "bill.record" -> store.applyBill(parseBill(e.payload))
                        "maint.row" -> store.applyMaint(parseMaint(e.payload))
                        "day.row" -> { val q = e.payload; store.applyDay(PortableDay(q.getString("date"), q.getDouble("pv"), q.getDouble("pvBatt"), q.getDouble("gridBatt"), q.getDouble("battLoad"), q.getDouble("gridLoad"), q.getDouble("outLoad"), q.getDouble("peakPv"), q.getDouble("peakLoad"), q.optString("equipment", "").ifEmpty { null })) }
                        "alert.event" -> { store.applyAlert(e.payload); Applied.EXISTS }
                        "alert.ack" -> { store.applyAlertAck(e.payload.optString("alertId")); Applied.EXISTS }
                        "equipment.asset", "equipment.record" -> { store.applyEquipmentBook(e.type, e.payload); Applied.EXISTS }
                        "knowledge.row" -> { store.applyKnowledge(e.payload); Applied.EXISTS }
                        "budget.exception", "budget.exception.close" -> { store.applyBudget(e.type, e.payload); Applied.EXISTS }
                        "history.confirm" -> { val q = e.payload
                            DayBinding.Range.parse(q.optString("from") + ".." + q.optString("to"))?.let { store.applyConfirmation(q.optString("kind"), q.optString("equipment"), it) }
                            Applied.EXISTS }
                        "pref.set" -> { if (e.payload.getString("key") in SHARED_PREFS) pagePrefs[e.payload.getString("key")] = e.payload.getString("value"); Applied.EXISTS }
                        else -> Applied.EXISTS
                    }
                } catch (x: Exception) {
                    // Not applied. Hold the cursor here and try again; after repeated failure record it for a person and move on.
                    if (store.noteFailure(e.rev) >= QUARANTINE_AFTER) { store.recordConflict(SyncConflict(e.type, "#${e.rev}", "could not be applied: ${x.javaClass.simpleName}", clock())); conflicts += "${e.type} #${e.rev}"; Applied.EXISTS }
                    else Applied.DEFERRED
                }
                when (a) {
                    Applied.INSERTED -> applied++
                    Applied.DEFERRED -> { deferredCount++; if (firstHeld == null) firstHeld = e.rev }
                    Applied.CONFLICT -> conflicts += "${e.type} #${e.rev}"
                    Applied.EXISTS -> {}
                }
            }
            // Never move past something that could not be applied yet; it is re-read (safely, by natural key) next round.
            val next = if (firstHeld != null) minOf(page.upTo, firstHeld - 1) else page.upTo
            if (!valid()) return SyncReport(pushed, applied, deferredCount, skipped, conflicts, null, partial = true)
            store.commitPage(pagePrefs, maxOf(store.cursor, next))
            if (page.equipment.isNotEmpty()) store.applyEquipment(page.equipment, page.equipmentAt)
            since = maxOf(since, next)
            if (firstHeld != null || !page.more) break
            if (clock() >= deadline) return SyncReport(pushed, applied, deferredCount, skipped, conflicts, null, partial = true)
        }
        return SyncReport(pushed, applied, deferredCount, skipped, conflicts, null)
    }
}
