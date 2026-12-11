package pk.nisar.solarmaster.data

import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.core.BudgetException
import pk.nisar.solarmaster.core.BudgetExceptions

/** GAP-07: the owner's budget exceptions, the same on every phone (shared facts) or on this phone alone (standalone). */
object BudgetExceptionRepository {
    // FINAL-06: per installation scope; another installation's exceptions are never read.
    private fun key() = "budget_exceptions_" + DeviceLinkRepository.evidenceScope()
    private fun retiredKey() = "budget_exceptions_retired_" + DeviceLinkRepository.evidenceScope()

    fun all(): List<BudgetException> = runCatching {
        val a = JSONArray(Store.s(key(), "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            BudgetException(it.getString("id"), it.getInt("meter"), it.getLong("upTo"), it.getString("reason"), it.getLong("opened"), it.getLong("expires"), it.optBoolean("closed"),
                it.optString("account", "").ifEmpty { null }, it.optString("period", "").ifEmpty { null })
        }
    }.getOrDefault(emptyList())

    @Synchronized private fun save(list: List<BudgetException>) = Store.quiet(key(), JSONArray().apply {
        list.sortedBy { it.openedAtMs }.takeLast(40).forEach { put(JSONObject().put("id", it.id).put("meter", it.meter).put("upTo", it.upToHundredths)
            .put("reason", it.reason).put("opened", it.openedAtMs).put("expires", it.expiresAtMs).put("closed", it.closed)
            .put("account", it.accountEpoch ?: "").put("period", it.periodStart ?: "")) }
    }.toString())

    @Synchronized fun record(e: BudgetException) { if (BudgetExceptions.valid(e) && all().none { it.id == e.id }) { save(all() + e); Store.bump() } }
    @Synchronized fun recordClose(id: String) { val l = all(); if (l.any { it.id == id && !it.closed }) { save(l.map { if (it.id == id) it.copy(closed = true) else it }); Store.bump() } }

    private fun retired(): Set<String> = Store.s(retiredKey(), "").split(",").filter { it.isNotEmpty() }.toSet()
    fun periodStart(meter: Int): String? = pk.nisar.solarmaster.data.db.MeterRepository.state.value.allowance(meter).billStart?.toString()

    /** FINAL-06: bound to this installation, the meter's current account and billing period, a trusted clock, and never revived. */
    @Synchronized fun inForce(meter: Int, now: Long = System.currentTimeMillis()): BudgetException? {
        val list = all()
        val gone = retired() + BudgetExceptions.newlyRetired(list, now)
        if (gone != retired()) Store.quiet(retiredKey(), gone.toList().takeLast(200).joinToString(","))
        return BudgetExceptions.inForce(list, meter, now, BillAuthority.boundAccount(meter), periodStart(meter),
            pk.nisar.solarmaster.service.SimController.clockTrusted(), gone)
    }

    fun payload(e: BudgetException): JSONObject = JSONObject().put("exceptionId", e.id).put("meter", e.meter).put("upToHundredths", e.upToHundredths)
        .put("reason", e.reason).put("openedAtMs", e.openedAtMs).put("expiresAtMs", e.expiresAtMs)
        .also { j -> e.accountEpoch?.let { j.put("accountEpoch", it) }; e.periodStart?.let { j.put("periodStart", it) } }

    /** The owner opens an exception. Linked: recorded on the server first, so every phone has the same audit trail. Null = done. */
    fun open(meter: Int, upToKwh: Int, reason: String, hours: Int, now: Long = System.currentTimeMillis()): String? {
        val e = BudgetException("bx-" + java.util.UUID.randomUUID().toString().replace("-", "").take(24), meter, upToKwh * 100L,
            reason.trim().take(200), now, now + hours.coerceIn(1, 48) * 3_600_000L, false, BillAuthority.boundAccount(meter), periodStart(meter))
        if (!pk.nisar.solarmaster.service.SimController.clockTrusted()) return "The phone's clock is not trusted right now. Try again later."
        if (!BudgetExceptions.valid(e)) return "Choose a ceiling above 170 and at most 200 kWh, a reason, and at most 48 hours."
        if (DeviceLinkRepository.member) DeviceLinkRepository.publishOwnerFact("budget.exception", payload(e), "bx-open-" + e.id)?.let { return it }
        record(e); return null
    }

    fun close(id: String): String? {
        if (DeviceLinkRepository.member) DeviceLinkRepository.publishOwnerFact("budget.exception.close", JSONObject().put("exceptionId", id), "bx-close-" + id)?.let { return it }
        recordClose(id); return null
    }
}
