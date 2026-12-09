package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject

/** Portable forms of the phone's own rows: no local database ids, and the meter selection a reading belongs to is named by its time. */
data class PortableMeterRow(val meter: Int, val kind: String, val atMs: Long, val value: Long, val generation: Long, val periodStart: String, val uncertainty: Long, val source: String)
data class PortableBill(val meter: Int, val revision: Int, val readingDate: String, val savedAt: Long, val provenance: String, val details: Map<String, Any?>)
data class PortableMaint(val task: String, val atMs: Long, val kind: String, val dueDate: String, val intervalDays: Int, val lastChecked: String, val outcome: String, val reason: String, val note: String, val profile: String)

data class PortableDay(val date: String, val pv: Double, val pvBatt: Double, val gridBatt: Double, val battLoad: Double, val gridLoad: Double, val outLoad: Double, val peakPv: Double, val peakLoad: Double)

enum class Applied { INSERTED, EXISTS, DEFERRED, CONFLICT }

/** What the sync needs from a phone's local storage. The Room-backed version lives in the data layer; tests use memory. */
interface SyncStore {
    var cursor: Long
    /** Random per installation, so a reinstall that reuses the device id never repeats an old operation id. */
    val installNonce: String
    fun pendingMeter(limit: Int): List<Pair<Long, PortableMeterRow>>
    fun pendingBills(limit: Int): List<Pair<Long, PortableBill>>
    fun pendingMaint(limit: Int): List<Pair<Long, PortableMaint>>
    fun markPushed(table: String, localId: Long)
    fun applyMeter(row: PortableMeterRow): Applied
    fun applyBill(bill: PortableBill): Applied
    fun applyMaint(row: PortableMaint): Applied
    /** Shared (installation-wide, non-secret) preference values this phone holds now, and the last values it saw from the server. */
    fun prefs(): Map<String, String>
    fun lastSeenPrefs(): Map<String, String>
    fun setPrefs(applied: Map<String, String>)
    /** Daily energy totals. Only the phone that holds the inverter key has them first-hand; others receive them. */
    fun pendingDays(limit: Int): List<PortableDay> = emptyList()
    fun markDayPushed(d: PortableDay) {}
    fun applyDay(d: PortableDay): Applied = Applied.EXISTS
}

data class SyncReport(val pushed: Int = 0, val applied: Int = 0, val deferred: Int = 0, val skipped: Int = 0, val conflicts: List<String> = emptyList(), val error: String? = null) {
    val ok: Boolean get() = error == null
}

/**
 * One synchronization round: send what this phone has not sent, then take what others sent. Every write has a durable operation id
 * and a natural key on the server, so a retry, a second phone, or a reinstall can never count a reading, bill or inspection twice.
 * A refused row is skipped with a note rather than blocking everything behind it; an unreachable server stops the round and
 * leaves the rest for the next one. Nothing here can switch equipment.
 */
class SharedSyncEngine(private val link: DeviceLink, private val store: SyncStore, private val me: String, private val generation: () -> Long?, private val isMaster: () -> Boolean = { false }) {
    companion object {
        /** Settings every phone shares. Secrets (inverter, Tuya, OpenAI keys) and per-phone choices are deliberately absent. */
        val SHARED_PREFS = setOf("rate", "capacity_w", "panel_w", "lat", "lon", "reading_day", "switch_a", "switch_b", "pump_month", "warn_levels", "reminder_times", "ai_auto")
        private val PERMANENT = setOf("invalid", "fact_conflict", "not_controller", "too_old", "op_conflict", "expected_rev_required")
        private const val BATCH = 100
        fun meterPayload(r: PortableMeterRow): JSONObject = JSONObject().put("meter", r.meter).put("kind", r.kind).put("atMs", r.atMs).put("value", r.value)
            .put("generation", r.generation).put("uncertainty", r.uncertainty).put("source", r.source).apply { if (r.periodStart.isNotEmpty()) put("periodStart", r.periodStart) }
        fun billPayload(b: PortableBill): JSONObject = JSONObject().put("meter", b.meter).put("revision", b.revision).put("readingDate", b.readingDate).put("savedAt", b.savedAt)
            .put("provenance", b.provenance).put("details", JSONObject().apply { b.details.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } })
        fun maintPayload(m: PortableMaint): JSONObject = JSONObject().put("task", m.task).put("atMs", m.atMs).put("kind", m.kind).put("dueDate", m.dueDate).put("intervalDays", m.intervalDays)
            .put("lastChecked", m.lastChecked).put("outcome", m.outcome).put("reason", m.reason).put("note", m.note).put("profile", m.profile)
        fun parseMeter(p: JSONObject) = PortableMeterRow(p.getInt("meter"), p.getString("kind"), p.getLong("atMs"), p.getLong("value"), p.optLong("generation", 0), p.optString("periodStart", ""), p.optLong("uncertainty", 0), p.optString("source", ""))
        fun parseBill(p: JSONObject): PortableBill {
            val d = p.getJSONObject("details"); val m = HashMap<String, Any?>()
            d.keys().forEach { k -> m[k] = if (d.isNull(k)) null else d.get(k) }
            return PortableBill(p.getInt("meter"), p.getInt("revision"), p.getString("readingDate"), p.getLong("savedAt"), p.getString("provenance"), m)
        }
        fun parseMaint(p: JSONObject) = PortableMaint(p.getString("task"), p.getLong("atMs"), p.getString("kind"), p.getString("dueDate"), p.getInt("intervalDays"), p.getString("lastChecked"), p.getString("outcome"), p.getString("reason"), p.getString("note"), p.getString("profile"))
    }

    private fun opId(prefix: String, id: Long) = "$prefix-${store.installNonce.take(12)}-$id".take(64)

    /** Returns true to keep going, false to stop the round (the server could not be reached or is not ready). */
    private fun send(type: String, payload: JSONObject, op: String, onPermanent: (String) -> Unit): Boolean? {
        val r = link.sharedEvent(type, payload, op, generation())
        return when {
            r.ok -> true
            r.unreachable || r.code >= 500 || r.code == 429 || r.reason == "journal_fault" || r.reason == "journal_corrupt" || r.reason == "not_linked" -> null
            r.code == 401 -> null
            r.reason in PERMANENT || r.code in 400..409 -> { onPermanent(r.reason ?: "refused"); true }
            else -> null
        }
    }

    fun cycle(): SyncReport {
        var pushed = 0; var skipped = 0; val conflicts = ArrayList<String>()
        fun stopped(why: String) = SyncReport(pushed, 0, 0, skipped, conflicts, why)
        for ((id, row) in store.pendingMeter(BATCH)) {
            val r = send("meter.row", meterPayload(row), opId("m", id)) { if (it == "fact_conflict") conflicts += "meter ${row.kind} ${row.atMs}"; skipped++ } ?: return stopped("The server did not take the meter records. They stay on this phone and will be sent again.")
            store.markPushed("meter", id); pushed++
        }
        for ((id, b) in store.pendingBills(BATCH)) {
            send("bill.record", billPayload(b), opId("b", id)) { if (it == "fact_conflict") conflicts += "bill ${b.readingDate}"; skipped++ } ?: return stopped("The server did not take the bills.")
            store.markPushed("bill", id); pushed++
        }
        for ((id, m) in store.pendingMaint(BATCH)) {
            send("maint.row", maintPayload(m), opId("t", id)) { skipped++ } ?: return stopped("The server did not take the maintenance records.")
            store.markPushed("maint", id); pushed++
        }
        if (isMaster()) for (d in store.pendingDays(60)) {
            val ok = listOf(d.pv, d.pvBatt, d.gridBatt, d.battLoad, d.gridLoad, d.outLoad, d.peakPv, d.peakLoad).all { it.isFinite() && it >= 0 && it < 1_000_000 }
            if (!ok) { store.markDayPushed(d); skipped++; continue }
            val p = JSONObject().put("date", d.date).put("pv", d.pv).put("pvBatt", d.pvBatt).put("gridBatt", d.gridBatt).put("battLoad", d.battLoad).put("gridLoad", d.gridLoad).put("outLoad", d.outLoad).put("peakPv", d.peakPv).put("peakLoad", d.peakLoad)
            send("day.row", p, "d-${store.installNonce.take(8)}-${d.date}-${(d.hashCode().toLong() and 0xffffffffL).toString(16)}") { skipped++ } ?: return stopped("The server did not take the daily totals.")
            store.markDayPushed(d); pushed++
        }
        // Preferences: a value changed on this phone since it last saw the server's value is sent; the server keeps the latest write.
        val seen = store.lastSeenPrefs(); val sent = LinkedHashMap<String, String>()
        for ((k, v) in store.prefs()) if (k in SHARED_PREFS && seen[k] != v && v.length <= 200) {
            sent[k] = v
            send("pref.set", JSONObject().put("key", k).put("value", v), "p-${java.util.UUID.randomUUID().toString().replace("-", "").take(40)}") { skipped++ } ?: return stopped("The server did not take the shared settings.")
        }
        if (sent.isNotEmpty()) store.setPrefs(sent)
        var applied = 0; var deferredCount = 0
        val newPrefs = LinkedHashMap<String, String>()
        var since = store.cursor
        while (true) {
            val page = link.sharedState(since).value ?: return SyncReport(pushed, applied, deferredCount, skipped, conflicts, "The server could not be read just now.")
            var firstDeferred: Long? = null
            for (e in page.events) {
                val a = try {
                    when (e.type) {
                        "meter.row" -> store.applyMeter(parseMeter(e.payload))
                        "bill.record" -> store.applyBill(parseBill(e.payload))
                        "maint.row" -> store.applyMaint(parseMaint(e.payload))
                        "day.row" -> { val q = e.payload; store.applyDay(PortableDay(q.getString("date"), q.getDouble("pv"), q.getDouble("pvBatt"), q.getDouble("gridBatt"), q.getDouble("battLoad"), q.getDouble("gridLoad"), q.getDouble("outLoad"), q.getDouble("peakPv"), q.getDouble("peakLoad"))) }
                        "pref.set" -> { if (e.payload.getString("key") in SHARED_PREFS) newPrefs[e.payload.getString("key")] = e.payload.getString("value"); Applied.EXISTS }
                        else -> Applied.EXISTS
                    }
                } catch (x: Exception) { Applied.CONFLICT }
                when (a) {
                    Applied.INSERTED -> applied++
                    Applied.DEFERRED -> { deferredCount++; if (firstDeferred == null) firstDeferred = e.rev }
                    Applied.CONFLICT -> conflicts += "${e.type} #${e.rev}"
                    Applied.EXISTS -> {}
                }
            }
            // Never move past something that could not be applied yet; it is re-read (safely, by natural key) next round.
            since = if (firstDeferred != null) minOf(page.upTo, firstDeferred - 1) else page.upTo
            store.cursor = maxOf(store.cursor, since)
            if (firstDeferred != null || !page.more) break
        }
        if (newPrefs.isNotEmpty()) store.setPrefs(newPrefs)
        return SyncReport(pushed, applied, deferredCount, skipped, conflicts, null)
    }
}
