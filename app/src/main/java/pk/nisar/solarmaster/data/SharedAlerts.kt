package pk.nisar.solarmaster.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * GAP-04 / AUD-08: alerts are the installation's, not the master phone's. The master records each alert it raises or clears as one
 * shared fact; every other phone receives it with the shared data and shows it (logged always, notified once, only while recent).
 * Nothing here switches equipment or changes a setting.
 */
object SharedAlerts {
    private const val OUTBOX = "alert_outbox"
    private const val SEEN = "alert_seen"
    /** Older alerts arriving later (a phone that was offline or just joined) are logged, not notified. */
    const val NOTIFY_WITHIN_MS = 6 * 3_600_000L
    @Volatile var appContext: Context? = null

    data class Alert(val alertId: String, val rule: String, val state: String, val atMs: Long, val title: String, val text: String) {
        fun json(): JSONObject = JSONObject().put("alertId", alertId).put("rule", rule).put("state", state).put("atMs", atMs)
            .put("title", title.take(120)).put("text", text.take(400))
        companion object {
            fun parse(j: JSONObject): Alert? = runCatching {
                Alert(j.getString("alertId"), j.getString("rule"), j.getString("state"), j.getLong("atMs"), j.getString("title"), j.getString("text"))
            }.getOrNull()?.takeIf { Regex("^[A-Za-z0-9_-]{1,64}$").matches(it.alertId) && Regex("^[a-z0-9_]{1,32}$").matches(it.rule) && it.state in setOf("raised", "cleared") }
        }
    }

    /** The stable id of one firing: rule plus the minute it fired. A retry is the same fact. */
    fun idFor(rule: String, atMs: Long) = (rule.lowercase().filter { it.isLetterOrDigit() || it == '_' }.take(32) + "-" + (atMs / 60_000L)).take(64)

    /** Master side: queue an alert this phone raised or cleared, and try to send it now. */
    @Synchronized fun record(rule: String, state: String, title: String, text: String, atMs: Long = System.currentTimeMillis()) {
        if (!DeviceLinkRepository.member || !DeviceLinkRepository.mayDecide()) return
        val a = Alert(idFor(rule, atMs) + if (state == "cleared") "-c" else "", rule.lowercase().take(32), state, atMs, title, text)
        val out = outbox().filter { it.alertId != a.alertId } + a
        save(out.takeLast(50))
        Thread { runCatching { flush() } }.start()
    }

    private fun outbox(): List<Alert> = runCatching { JSONArray(Store.s(OUTBOX, "[]")).let { a -> (0 until a.length()).mapNotNull { Alert.parse(a.getJSONObject(it)) } } }.getOrDefault(emptyList())
    private fun save(list: List<Alert>) = Store.quiet(OUTBOX, JSONArray().apply { list.forEach { put(it.json()) } }.toString())

    /** Sends what is queued, oldest first; stops at the first failure and keeps the rest. Called from the shared-data loop too. */
    @Synchronized fun flush() {
        var left = outbox()
        while (left.isNotEmpty()) {
            if (!DeviceLinkRepository.publishAlert(left.first())) break
            left = left.drop(1); save(left)
        }
    }

    /** Any phone: an alert from the installation. The master's own alerts were already shown on the master. */
    @Synchronized fun receive(a: Alert, now: Long = System.currentTimeMillis()): Boolean {
        val seen = Store.s(SEEN, "").split(",").filter { it.isNotEmpty() }
        if (a.alertId in seen) return false
        Store.quiet(SEEN, (seen + a.alertId).takeLast(300).joinToString(","))
        if (DeviceLinkRepository.mayDecide()) return false
        val ctx = appContext
        val recent = now - a.atMs in 0..NOTIFY_WITHIN_MS
        if (ctx != null) pk.nisar.solarmaster.core.Notifier.show(ctx, 300 + (a.alertId.hashCode() and 0x3ff),
            pk.nisar.solarmaster.core.Notifier.CH_ALERT, a.rule, (if (a.state == "cleared") "Cleared: " else "") + a.title,
            a.text + " (from the master phone)", log = true, notify = recent)
        else Store.addAlert(AlertEntry(a.atMs, a.rule, a.title, a.text))
        return true
    }
}
