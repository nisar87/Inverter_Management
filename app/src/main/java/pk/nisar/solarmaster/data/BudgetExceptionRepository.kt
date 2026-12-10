package pk.nisar.solarmaster.data

import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.core.BudgetException
import pk.nisar.solarmaster.core.BudgetExceptions

/** GAP-07: the owner's budget exceptions, the same on every phone (shared facts) or on this phone alone (standalone). */
object BudgetExceptionRepository {
    private const val KEY = "budget_exceptions"

    fun all(): List<BudgetException> = runCatching {
        val a = JSONArray(Store.s(KEY, "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            BudgetException(it.getString("id"), it.getInt("meter"), it.getLong("upTo"), it.getString("reason"), it.getLong("opened"), it.getLong("expires"), it.optBoolean("closed"))
        }
    }.getOrDefault(emptyList())

    @Synchronized private fun save(list: List<BudgetException>) = Store.quiet(KEY, JSONArray().apply {
        list.sortedBy { it.openedAtMs }.takeLast(40).forEach { put(JSONObject().put("id", it.id).put("meter", it.meter).put("upTo", it.upToHundredths)
            .put("reason", it.reason).put("opened", it.openedAtMs).put("expires", it.expiresAtMs).put("closed", it.closed)) }
    }.toString())

    @Synchronized fun record(e: BudgetException) { if (BudgetExceptions.valid(e) && all().none { it.id == e.id }) { save(all() + e); Store.bump() } }
    @Synchronized fun recordClose(id: String) { val l = all(); if (l.any { it.id == id && !it.closed }) { save(l.map { if (it.id == id) it.copy(closed = true) else it }); Store.bump() } }

    fun inForce(meter: Int, now: Long = System.currentTimeMillis()) = BudgetExceptions.inForce(all(), meter, now)

    fun payload(e: BudgetException): JSONObject = JSONObject().put("exceptionId", e.id).put("meter", e.meter).put("upToHundredths", e.upToHundredths)
        .put("reason", e.reason).put("openedAtMs", e.openedAtMs).put("expiresAtMs", e.expiresAtMs)

    /** The owner opens an exception. Linked: recorded on the server first, so every phone has the same audit trail. Null = done. */
    fun open(meter: Int, upToKwh: Int, reason: String, hours: Int, now: Long = System.currentTimeMillis()): String? {
        val e = BudgetException("bx-" + java.util.UUID.randomUUID().toString().replace("-", "").take(24), meter, upToKwh * 100L,
            reason.trim().take(200), now, now + hours.coerceIn(1, 48) * 3_600_000L)
        if (!BudgetExceptions.valid(e)) return "Choose a ceiling above 170 and at most 200 kWh, a reason, and at most 48 hours."
        if (DeviceLinkRepository.member) DeviceLinkRepository.publishOwnerFact("budget.exception", payload(e), "bx-open-" + e.id)?.let { return it }
        record(e); return null
    }

    fun close(id: String): String? {
        if (DeviceLinkRepository.member) DeviceLinkRepository.publishOwnerFact("budget.exception.close", JSONObject().put("exceptionId", id), "bx-close-" + id)?.let { return it }
        recordClose(id); return null
    }
}
