package pk.nisar.solarmaster.core

import org.json.JSONObject

/**
 * The only thing that can move the grid breaker. Nothing in the app implements one yet: breaker switching stays disabled until the
 * owner has commissioned it with the electrician, so [NoActuator] is what every build uses today. The request flow around it
 * (submit from any phone, authorize/execute/read back/confirm on the master) is complete and tested with a fake.
 */
interface GridActuator {
    val enabled: Boolean
    /** The breaker's own report: true = closed (grid connected), null = unknown. */
    fun readState(): Boolean?
    /** Sends the command. True only if it was sent; it says nothing about whether the breaker obeyed. */
    fun switchTo(on: Boolean): Boolean
}

object NoActuator : GridActuator {
    override val enabled = false
    override fun readState(): Boolean? = null
    override fun switchTo(on: Boolean) = false
}

/** A manual request from any authorized phone. It is a record; only the master can act on it. */
object GridRequests {
    fun submit(link: DeviceLink, on: Boolean, requestId: String = "rq-" + java.util.UUID.randomUUID().toString().replace("-", "").take(24)): LinkResult<String> {
        val r = link.sharedEvent("request.submit", JSONObject().put("requestId", requestId).put("kind", "grid").put("target", "grid").put("value", if (on) "ON" else "OFF"), opId = "sub-$requestId")
        return if (r.ok) LinkResult(requestId, r.code, null) else LinkResult(null, r.code, r.reason)
    }

    fun explain(reason: String?): String = when (reason) {
        "request_in_progress" -> "Another request for the breaker is already being handled."
        "unconfirmed_request_needs_review" -> "An earlier breaker request was never confirmed. Check the breaker before asking again."
        "unreachable" -> "The server could not be reached, so nothing was requested."
        "not_commissioned" -> "Breaker switching is not enabled yet. It stays off until it has been commissioned."
        else -> "The request was not accepted."
    }
}

/**
 * Master only. Each step is its own server record bound to the controller generation, and the server refuses every step after the
 * generation has changed. If anything is uncertain the result is UNCONFIRMED, never "done".
 */
class RequestExecutor(private val link: DeviceLink, private val actuator: GridActuator, private val generation: () -> Long?, private val solarW: () -> Double?, private val nowMs: () -> Long = System::currentTimeMillis) {
    private companion object { const val FROM_NOW = 9_000_000_000_000_000L }

    data class Outcome(val requestId: String, val result: String)

    fun process(): List<Outcome> {
        val gen = generation() ?: return emptyList()
        val page = link.sharedState(FROM_NOW).value ?: return emptyList()
        val out = ArrayList<Outcome>()
        for (r in page.requests.filter { it.kind == "grid" && it.state in setOf("OPEN", "AUTHORIZED", "EXECUTING", "READBACK") }) {
            val on = r.value == "ON"
            fun send(type: String, p: JSONObject, op: String) = link.sharedEvent(type, p.put("requestId", r.requestId), op, gen)
            when (r.state) {
                "OPEN" -> {
                    if (!actuator.enabled) {
                        send("request.confirm", JSONObject().put("outcome", "REJECTED").put("reason", "not_commissioned"), "rej-${r.requestId}")
                        out += Outcome(r.requestId, "REJECTED"); continue
                    }
                    if (!send("request.authorize", JSONObject(), "auth-${r.requestId}").ok) continue
                    out += run(r, on, gen)
                }
                "AUTHORIZED" -> if (actuator.enabled) out += run(r, on, gen)
                // Crashed after "execute": never send the command again; only read the breaker and say what it shows.
                "EXECUTING", "READBACK" -> out += finish(r, on, gen, resend = false)
            }
        }
        return out
    }

    private fun run(r: SharedRequest, on: Boolean, gen: Long): Outcome {
        fun send(type: String, p: JSONObject, op: String) = link.sharedEvent(type, p.put("requestId", r.requestId), op, gen)
        if (!send("request.execute", JSONObject(), "exec-${r.requestId}").ok) return Outcome(r.requestId, "ABANDONED")   // authority changed: nothing was sent
        return finish(r, on, gen, resend = true)
    }

    private fun finish(r: SharedRequest, on: Boolean, gen: Long, resend: Boolean): Outcome {
        fun send(type: String, p: JSONObject, op: String) = link.sharedEvent(type, p.put("requestId", r.requestId), op, gen)
        val sent = if (resend) actuator.switchTo(on) else true
        val seen = actuator.readState()
        val observed = when (seen) { true -> "ON"; false -> "OFF"; null -> "UNKNOWN" }
        val recorded = send("request.readback", JSONObject().put("observed", observed), "rb-${r.requestId}").ok
        // "Confirmed" needs the breaker's own read-back AND the server accepting that record under the current authority. Anything else is uncertain.
        val wanted = if (sent && seen == on) "CONFIRMED" else "UNCONFIRMED"
        val accepted = recorded && send("request.confirm", JSONObject().put("outcome", wanted), "cf-${r.requestId}").ok
        val result = if (accepted) wanted else "UNCONFIRMED"
        // The shared timeline records what the breaker actually did, after its own read-back, and who asked.
        link.sharedEvent("grid.switch", JSONObject().put("atMs", nowMs()).put("source", "MANUAL").put("action", if (on) "ON" else "OFF")
            .put("solarW", solarW()?.let { Math.round(it).toDouble() } ?: JSONObject.NULL).put("reason", "Requested from a phone").put("result", result).put("requestId", r.requestId), "sw-${r.requestId}", gen)
        return Outcome(r.requestId, result)
    }
}
