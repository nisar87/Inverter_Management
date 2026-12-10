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
    // FINAL-02: per installation scope; an alert is published only under the authority it was raised under.
    private fun outboxKey() = "alert_outbox_" + DeviceLinkRepository.evidenceScope()
    private fun seenKey() = "alert_seen_" + DeviceLinkRepository.evidenceScope()
    const val OUTBOX_MAX = 500
    /** Older alerts arriving later (a phone that was offline or just joined) are logged, not notified. */
    const val NOTIFY_WITHIN_MS = 6 * 3_600_000L
    @Volatile var appContext: Context? = null

    data class Alert(val alertId: String, val rule: String, val state: String, val atMs: Long, val title: String, val text: String,
                     /** Local only: the authority (scope and generation) it was raised under; never sent. */
                     val authority: String = "") {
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

    fun notificationId(alertId: String) = 300 + (alertId.hashCode() and 0x3ff)
    private fun ackKey() = "alert_ack_" + DeviceLinkRepository.evidenceScope()
    fun acknowledged(alertId: String) = alertId in Store.s(ackKey(), "").split(",")

    /** FINAL-02: an acknowledgement from any phone (or this one): the alert stops showing everywhere. */
    @Synchronized fun applyAck(alertId: String) {
        if (!Regex("^[A-Za-z0-9_-]{1,64}$").matches(alertId) || acknowledged(alertId)) return
        Store.quiet(ackKey(), (Store.s(ackKey(), "").split(",").filter { it.isNotEmpty() } + alertId).takeLast(1000).joinToString(","))
        appContext?.let { pk.nisar.solarmaster.core.Notifier.cancel(it, notificationId(alertId)) }
    }

    /** The owner acknowledges on this phone: recorded for the installation first, then applied here. */
    fun acknowledge(alertId: String): String? {
        if (DeviceLinkRepository.member) DeviceLinkRepository.publishOwnerFact("alert.ack", JSONObject().put("alertId", alertId), "ack-$alertId")?.let { return it }
        applyAck(alertId); return null
    }

    /** Master side: queue an alert this phone raised or cleared, and try to send it now. */
    @Synchronized fun record(rule: String, state: String, title: String, text: String, atMs: Long = System.currentTimeMillis()) {
        if (!DeviceLinkRepository.member || !DeviceLinkRepository.mayDecide()) return
        val auth = BillAuthority.current() ?: return
        val a = Alert(idFor(rule, atMs) + if (state == "cleared") "-c" else "", rule.lowercase().take(32), state, atMs, title, text, auth)
        save(trim(outbox().filter { it.alertId != a.alertId } + a, atMs))
        Thread { runCatching { flush() } }.start()
    }

    /**
     * Never silently drops an important alert: above [OUTBOX_MAX], cleared notices go first, then raised alerts older than a day;
     * a raised alert from the last day is always kept.
     */
    fun trim(list: List<Alert>, now: Long): List<Alert> {
        if (list.size <= OUTBOX_MAX) return list
        val keep = ArrayList(list); val excess = list.size - OUTBOX_MAX
        val drop = (list.filter { it.state == "cleared" } + list.filter { it.state == "raised" && now - it.atMs > 86_400_000L }).take(excess).toSet()
        keep.removeAll(drop); return keep
    }
    private fun outbox(): List<Alert> = runCatching { JSONArray(Store.s(outboxKey(), "[]")).let { a -> (0 until a.length()).mapNotNull { o ->
        Alert.parse(a.getJSONObject(o))?.copy(authority = a.getJSONObject(o).optString("authority")) } } }.getOrDefault(emptyList())
    private fun save(list: List<Alert>) = Store.quiet(outboxKey(), JSONArray().apply { list.forEach { put(it.json().put("authority", it.authority)) } }.toString())

    /** Sends what is queued, oldest first; stops at the first failure and keeps the rest. Called from the shared-data loop too. */
    @Synchronized fun flush() {
        var left = outbox()
        val now = BillAuthority.current()
        // An alert raised under an earlier controller generation is not published under the current one; it stays in the local log.
        val stale = left.filter { it.authority != now }
        if (stale.isNotEmpty()) { left = left - stale.toSet(); save(left) }
        while (left.isNotEmpty()) {
            if (!DeviceLinkRepository.publishAlert(left.first())) break
            left = left.drop(1); save(left)
        }
    }

    /** Any phone: an alert from the installation. The master's own alerts were already shown on the master. */
    @Synchronized fun receive(a: Alert, now: Long = System.currentTimeMillis()): Boolean {
        val seen = Store.s(seenKey(), "").split(",").filter { it.isNotEmpty() }
        if (a.alertId in seen) return false
        Store.quiet(seenKey(), (seen + a.alertId).takeLast(1000).joinToString(","))
        if (DeviceLinkRepository.mayDecide()) return false
        val ctx = appContext
        val recent = now - a.atMs in 0..NOTIFY_WITHIN_MS
        if (ctx != null) {
            val ack = android.app.PendingIntent.getBroadcast(ctx, notificationId(a.alertId),
                android.content.Intent(ctx, pk.nisar.solarmaster.service.ActionReceiver::class.java).setAction(pk.nisar.solarmaster.service.ActionReceiver.ACK)
                    .putExtra("alertId", a.alertId), android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
            pk.nisar.solarmaster.core.Notifier.show(ctx, notificationId(a.alertId), pk.nisar.solarmaster.core.Notifier.CH_ALERT, a.rule,
                (if (a.state == "cleared") "Cleared: " else "") + a.title, a.text + " (from the master phone)",
                actionLabel = "Acknowledge on all phones", action = ack, log = true, notify = recent && !acknowledged(a.alertId))
        }
        else Store.addAlert(AlertEntry(a.atMs, a.rule, a.title, a.text))
        return true
    }
}
