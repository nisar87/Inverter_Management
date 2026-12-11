package pk.nisar.solarmaster

import pk.nisar.solarmaster.core.*

/** A phone's local storage, in memory: append-only rows with local ids, the way the Room tables behave. */
class MemStore(override val installNonce: String = java.util.UUID.randomUUID().toString().replace("-", "")) : SyncStore {
    val knowledgeRows = LinkedHashMap<String, org.json.JSONObject>()
    override fun applyKnowledge(payload: org.json.JSONObject) { knowledgeRows[payload.getString("table") + "|" + payload.getString("key")] = payload }
    override var cursor = 0L
    val meter = ArrayList<PortableMeterRow>(); val bills = ArrayList<PortableBill>(); val maint = ArrayList<PortableMaint>()
    private val pushed = HashMap<String, MutableSet<Int>>()
    private val applied = HashMap<String, MutableSet<Int>>()
    val prefMap = HashMap<String, String>(); val seen = HashMap<String, String>()
    private val conflictLog = ArrayList<SyncConflict>()
    val failures = HashMap<Long, Int>()
    /** Test hooks: make applying a bill throw, make the page commit "crash" before it writes anything. */
    var failBill: (PortableBill) -> Boolean = { false }
    var crashOnCommit = false
    var applyCalls = 0
    private fun pend(t: String, n: Int) = (0 until n).filter { it !in (pushed[t] ?: emptySet<Int>()) && it !in (applied[t] ?: emptySet<Int>()) }
    override fun pendingMeter(limit: Int) = pend("meter", meter.size).take(limit).map { it.toLong() to meter[it] }
    override fun pendingBills(limit: Int) = pend("bill", bills.size).take(limit).map { it.toLong() to bills[it] }
    override fun pendingMaint(limit: Int) = pend("maint", maint.size).take(limit).map { it.toLong() to maint[it] }
    override fun markPushed(table: String, localId: Long) { pushed.getOrPut(table) { HashSet() }.add(localId.toInt()) }
    override fun markRefused(table: String, localId: Long, reason: String) { conflictLog += SyncConflict(table, "local#$localId", reason, 0); markPushed(table, localId) }
    override fun conflicts(): List<SyncConflict> = conflictLog.toList()
    override fun recordConflict(c: SyncConflict) { conflictLog += c }
    override fun noteFailure(rev: Long): Int { val n = (failures[rev] ?: 0) + 1; failures[rev] = n; return n }
    override fun applyMeter(row: PortableMeterRow): Applied {
        applyCalls++
        val same = meter.firstOrNull { it.kind == row.kind && it.meter == row.meter && it.atMs == row.atMs && it.generation == row.generation }
        if (same != null) return if (same.value == row.value) Applied.EXISTS else Applied.CONFLICT.also { conflictLog += SyncConflict("meter", "${row.kind}|${row.atMs}", "different value", 0) }
        if (row.kind == "observation" && row.generation != 0L && meter.none { it.kind == "selection" && it.atMs == row.generation }) return Applied.DEFERRED
        meter += row; applied.getOrPut("meter") { HashSet() }.add(meter.size - 1); return Applied.INSERTED
    }
    override fun applyBill(bill: PortableBill): Applied {
        applyCalls++
        if (failBill(bill)) throw IllegalStateException("cannot apply")
        val same = bills.firstOrNull { it.meter == bill.meter && it.readingDate == bill.readingDate && it.revision == bill.revision }
        if (same != null) return if (same.details == bill.details) Applied.EXISTS else Applied.CONFLICT.also { conflictLog += SyncConflict("bill", bill.readingDate, "different values", 0) }
        bills += bill; applied.getOrPut("bill") { HashSet() }.add(bills.size - 1); return Applied.INSERTED
    }
    override fun applyMaint(row: PortableMaint): Applied {
        applyCalls++
        if (maint.any { it.task == row.task && it.atMs == row.atMs && it.kind == row.kind }) return Applied.EXISTS
        maint += row; applied.getOrPut("maint") { HashSet() }.add(maint.size - 1); return Applied.INSERTED
    }
    val days = ArrayList<PortableDay>(); private val sentDays = HashSet<PortableDay>(); var keyed = false
    override fun pendingDays(limit: Int) = days.filter { it !in sentDays }.take(limit)
    override fun markDayPushed(d: PortableDay) { sentDays += d }
    override fun applyDay(d: PortableDay): Applied { if (keyed) return Applied.EXISTS; if (days.any { it.date == d.date }) return Applied.EXISTS; days += d; sentDays += d; return Applied.INSERTED }
    override fun prefs(): Map<String, String> = prefMap.toMap()
    override fun lastSeenPrefs(): Map<String, String> = seen.toMap()
    override fun markPrefsSent(sent: Map<String, String>) { seen.putAll(sent) }
    override fun commitPage(prefs: Map<String, String>, cursor: Long) {
        if (crashOnCommit) throw IllegalStateException("process died before the commit")
        prefMap.putAll(prefs); seen.putAll(prefs); this.cursor = maxOf(this.cursor, cursor)       // one step: both or neither
    }
}

