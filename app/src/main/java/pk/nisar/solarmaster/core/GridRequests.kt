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
    /**
     * Sends the command. True only if it was sent; it says nothing about whether the breaker obeyed. An implementation MUST call
     * [fence].valid() immediately before the physical write and send nothing when it is false: only the actuator can fence hardware.
     */
    fun switchTo(on: Boolean, fence: DispatchFence): Boolean
}

/** Answers, at the instant of asking, whether the single-use grant for this operation is still good. */
fun interface DispatchFence { fun valid(): Boolean }

object NoActuator : GridActuator {
    override val enabled = false
    override fun readState(): Boolean? = null
    override fun switchTo(on: Boolean, fence: DispatchFence) = false
}

/** Durable record that a grant has been used. A grant that appears here is never used again, across crashes and restarts. */
interface ExecutionLedger { fun begin(grantId: String): Boolean }

class MemoryLedger : ExecutionLedger {
    private val used = HashSet<String>()
    @Synchronized override fun begin(grantId: String) = used.add(grantId)
}

/** The server's one-time permission to move the breaker for one request. It names the authority and the instruction it was issued under. */
data class ExecutionGrant(val id: String, val requestId: String, val controllerGeneration: Long, val intentGen: Long, val validMs: Long)

/** A manual request from any authorized phone. It is a record; only the master can act on it. */
object GridRequests {
    fun submit(link: DeviceLink, on: Boolean, requestId: String = "rq-" + java.util.UUID.randomUUID().toString().replace("-", "").take(24)): LinkResult<String> {
        val r = link.sharedEvent("request.submit", JSONObject().put("requestId", requestId).put("kind", "grid").put("target", "grid").put("value", if (on) "ON" else "OFF"), opId = "sub-$requestId")
        return if (r.ok) LinkResult(requestId, r.code, null) else LinkResult(null, r.code, r.reason)
    }

    /** The server's final answer for one request: "CONFIRMED", "UNCONFIRMED" or "REJECTED" plus its reason, or null if none arrived in time. */
    data class Answer(val outcome: String, val reason: String?)

    /** Waits (polling every 2 s, up to [timeoutMs]) for the server to close the request, so the owner sees what really happened. */
    fun awaitAnswer(link: DeviceLink, requestId: String, timeoutMs: Long = 25_000, sleepMs: (Long) -> Unit = { Thread.sleep(it) }, clock: () -> Long = System::currentTimeMillis): Answer? {
        val end = clock() + timeoutMs
        while (true) {
            var since = 0L
            for (page in 0 until 20) {
                val r = link.sharedState(since, listOf("request.confirm"))
                val p = r.value ?: break
                p.events.firstOrNull { it.payload.optString("requestId") == requestId }?.let {
                    return Answer(it.payload.optString("outcome", "UNCONFIRMED"), it.payload.optString("reason", "").ifEmpty { null })
                }
                if (!p.more || p.upTo <= since) break
                since = p.upTo
            }
            if (clock() >= end) return null
            sleepMs(2_000)
        }
    }

    fun describe(a: Answer?, on: Boolean): String = when {
        a == null -> "No answer from the server yet. The request is still recorded; check the breaker before asking again."
        a.outcome == "CONFIRMED" -> "Done: the grid is " + (if (on) "ON" else "OFF") + " (the inverter confirmed it)."
        a.outcome == "REJECTED" -> "Refused: " + explain(a.reason)
        else -> "Not confirmed" + (a.reason?.let { " ($it)" } ?: "") + ". Check the breaker yourself before asking again."
    }

    fun explain(reason: String?): String = when (reason) {
        "request_in_progress" -> "Another request for the breaker is already being handled."
        "unconfirmed_request_needs_review" -> "An earlier breaker request was never confirmed. Check the breaker before asking again."
        "unreachable" -> "The server could not be reached, so nothing was requested."
        "not_commissioned" -> "Breaker switching is not enabled yet. It stays off until it has been commissioned."
        else -> if (reason != null && reason.startsWith("interlock:"))
            "A safety check refused it: " + reason.removePrefix("interlock:").split(',').joinToString("; ") { Reasons.interlock[it] ?: it }
            else "The request was not accepted."
    }
}

/**
 * Master only. Each step is its own server record bound to the controller generation, and the server refuses every step after the
 * generation has changed. If anything is uncertain the result is UNCONFIRMED, never "done".
 *
 * Moving the breaker needs the server's single-use execution grant. It is used only when ALL of these hold at the instant of the write:
 * the grant is seconds old (local monotonic clock), the server still names this phone master under the same generation, the owner's
 * instruction has not changed, the grant has not been used before (durable ledger), and the dispatch lock is held so a role change
 * cannot run in between. A repeated acknowledgement carries no grant and so can never dispatch.
 */
class RequestExecutor(private val link: DeviceLink, private val actuator: GridActuator, private val generation: () -> Long?, private val solarW: () -> Double?,
                      private val nowMs: () -> Long = System::currentTimeMillis, private val mono: () -> Long = { System.nanoTime() / 1_000_000 },
                      private val ledger: ExecutionLedger = MemoryLedger(), private val dispatchLock: Any = Any(),
                      /**
                       * The command interlocks for one breaker command (see [CommandInterlocks]); an empty list allows it. Called before
                       * authorization and again under the dispatch lock immediately before the actuator. The second argument says whether
                       * another grid request is still unresolved. The default refuses: no evidence, no command.
                       */
                      private val interlocks: (on: Boolean, otherUnresolved: Boolean?) -> List<String> = { _, _ -> listOf("EVIDENCE_UNAVAILABLE") },
                      private val onPage: (unresolved: Boolean) -> Unit = {}) {
    private companion object {
        val UNRESOLVED = setOf("AUTHORIZED", "EXECUTING", "READBACK", "UNCONFIRMED")
        fun reasonOf(blocked: List<String>) = ("interlock:" + blocked.joinToString(",")).take(80)
        const val FROM_NOW = 9_000_000_000_000_000L
        const val MAX_GRANT_MS = 10_000L
        // One phone installation: recovery and new dispatch cannot race locally.
        val processLock=Any()
    }

    data class Outcome(val requestId: String, val result: String)

    fun process(): List<Outcome> = synchronized(processLock){processLocked()}

    private fun processLocked(): List<Outcome> {
        val gen = generation() ?: return emptyList()
        val page = link.sharedState(FROM_NOW).value ?: return emptyList()
        val out = ArrayList<Outcome>()
        val grid = page.requests.filter { it.kind == "grid" }
        // Anything already past authorization, or left unconfirmed, is unresolved for every OTHER request.
        fun unresolvedOtherThan(id: String) = grid.any { it.requestId != id && it.state in UNRESOLVED }
        // CP1-03: at the moment of use the page is read again; a failed read is "unknown", which holds.
        onPage(grid.any { it.state in UNRESOLVED })
        for (r in grid.filter { it.state in setOf("OPEN", "AUTHORIZED", "EXECUTING", "READBACK") }) {
            val on = r.value == "ON"
            fun send(type: String, p: JSONObject, op: String) = link.sharedEvent(type, p.put("requestId", r.requestId), op, gen)
            when (r.state) {
                "OPEN" -> {
                    if (!actuator.enabled) {
                        send("request.confirm", JSONObject().put("outcome", "REJECTED").put("reason", "not_commissioned"), "rej-${r.requestId}")
                        out += Outcome(r.requestId, "REJECTED"); continue
                    }
                    // Manual requests pass the same interlocks as automatic ones; refusing here sends nothing.
                    val blocked = interlocks(on, unresolvedOtherThan(r.requestId))
                    if (blocked.isNotEmpty()) {
                        send("request.confirm", JSONObject().put("outcome", "REJECTED").put("reason", reasonOf(blocked)), "il-${r.requestId}")
                        out += Outcome(r.requestId, "REJECTED"); continue
                    }
                    if (!send("request.authorize", JSONObject(), "auth-${r.requestId}").ok) continue
                    out += run(r, on, gen, unresolvedOtherThan(r.requestId))
                }
                // An authorization that survived a restart is not executed blindly: the instruction and authority are checked again inside [run].
                "AUTHORIZED" -> if (actuator.enabled) out += run(r, on, gen, unresolvedOtherThan(r.requestId))
                // Crashed after "execute": never send the command again; only read the breaker and say what it shows.
                "EXECUTING", "READBACK" -> out += finish(r, on, gen, grantId = r.grantId, sent = null)
            }
        }
        return out
    }

    /** A fresh read of the shared requests, at the moment of use; null (unknown) when it cannot be read. */
    private fun currentUnresolvedOtherThan(id: String): Boolean? =
        link.sharedState(FROM_NOW).value?.requests?.filter { it.kind == "grid" }?.any { it.requestId != id && it.state in UNRESOLVED }

    private fun run(r: SharedRequest, on: Boolean, gen: Long, otherUnresolved: Boolean): Outcome {
        fun send(type: String, p: JSONObject, op: String) = link.sharedEvent(type, p.put("requestId", r.requestId), op, gen)
        val requestedAt=mono()
        val raw = link.sharedEventRaw("request.execute", JSONObject().put("requestId", r.requestId), "exec-${r.requestId}", gen)
        val j = raw.value ?: return Outcome(r.requestId, "ABANDONED")
        val g = j.optJSONObject("grant")
        if (g == null || j.optBoolean("duplicate", false)) return Outcome(r.requestId, "ABANDONED")
        val grant = runCatching{
            ExecutionGrant(g.getString("id"),g.getString("requestId"),g.getLong("controllerGeneration"),g.getLong("intentGen"),g.getLong("validMs"))
        }.getOrNull() ?:return Outcome(r.requestId,"UNCONFIRMED")
        fun fresh():Boolean{
            val t=mono()
            return requestedAt>=0 && t>=requestedAt && t-requestedAt<grant.validMs &&
                grant.validMs in 1..MAX_GRANT_MS && grant.requestId==r.requestId &&
                grant.controllerGeneration==gen && generation()==gen &&
                Regex("[A-Za-z0-9_-]{1,64}").matches(grant.id) &&
                r.value==(if(on)"ON" else "OFF")
        }
        var blocked:List<String> = emptyList()
        fun refused():Outcome{
            val reason=if(blocked.isEmpty())"not_sent" else reasonOf(blocked)
            send("request.confirm",JSONObject().put("outcome","REJECTED").put("reason",reason),"ns-${r.requestId}")
            return Outcome(r.requestId,"ABANDONED")
        }
        val live=link.status().value
        if(live==null || !live.youAreController || !live.controllerHealthy || live.state!="active" ||
            live.generation!=grant.controllerGeneration || live.intentGen!=grant.intentGen || !fresh())return refused()
        var needed=true
        var permitAttempted=false
        var permitGranted=false
        var ledgerAccepted=false
        var enteredActuator=false
        var dispatchException=false
        val sent=try{
            synchronized(dispatchLock){
                if(!fresh())false
                // Time of check equals time of use: the interlocks are evaluated again here, before the grant is spent.
                else if(interlocks(on,currentUnresolvedOtherThan(r.requestId)).also{blocked=it}.isNotEmpty())false
                else if(!ledger.begin(grant.id))false
                else{
                    ledgerAccepted=true
                    // Exactly one last server check, after readback and immediately
                    // before the simulated actuator send. Never retry a lost reply.
                    val fence=DispatchFence{
                        if(permitAttempted || !fresh())false
                        else{
                            permitAttempted=true
                            val accepted=link.consumeDispatch(grant,if(on)"ON" else "OFF").ok
                            permitGranted=accepted && fresh()
                            permitGranted
                        }
                    }
                    if(actuator.readState()==on){
                        needed=false
                        fence.valid()
                    }else{
                        enteredActuator=true
                        actuator.switchTo(on,fence) && permitGranted
                    }
                }
            }
        }catch(_:Exception){dispatchException=true;false}
        // Refused by an interlock before the grant was spent or the actuator entered: definitively not sent.
        if(!sent && blocked.isNotEmpty() && !ledgerAccepted && !permitAttempted && !enteredActuator && !dispatchException)return refused()
        if(!sent){
            // A previously used grant or a lost reply after dispatch eligibility
            // is not proof of no physical write. Preserve uncertainty; do not
            // mark a possibly executed request as a clean rejection.
            if(!ledgerAccepted || permitAttempted || enteredActuator){
                if(ledgerAccepted && !permitAttempted && enteredActuator && !dispatchException)return refused()
                return finish(r,on,gen,grantId=grant.id,sent=null)
            }
            return refused()
        }
        return finish(r,on,gen,grantId=grant.id,sent=true,changed=needed)
    }

    private fun finish(r: SharedRequest, on: Boolean, gen: Long, grantId: String?, sent: Boolean?, changed: Boolean? = null): Outcome {
        fun send(type: String, p: JSONObject, op: String) = link.sharedEvent(type, p.put("requestId", r.requestId), op, gen)
        val seen = actuator.readState()
        val observed = when (seen) { true -> "ON"; false -> "OFF"; null -> "UNKNOWN" }
        val recorded = grantId != null && send("request.readback", JSONObject().put("observed", observed).put("grantId", grantId), "rb-${r.requestId}").ok
        // "Confirmed" needs: the command was sent by THIS run, the breaker's own read-back equals what was asked, and the server accepting that
        // record under the current authority. After a crash (sent == null) the result can only be uncertain, even if the breaker now matches.
        val wanted = if (sent == true && seen == on) "CONFIRMED" else "UNCONFIRMED"
        val accepted = recorded && send("request.confirm", JSONObject().put("outcome", wanted), "cf-${r.requestId}").ok
        val result = if (accepted) wanted else "UNCONFIRMED"
        // The shared timeline records what the breaker actually did, after its own read-back, and who asked.
        val sw = JSONObject().put("atMs", nowMs()).put("source", "MANUAL").put("action", if (on) "ON" else "OFF")
            .put("solarW", solarW()?.let { Math.round(it).toDouble() } ?: JSONObject.NULL).put("reason", if (changed == false) "Already in that state" else "Requested from a phone").put("result", result).put("requestId", r.requestId)
        grantId?.let { sw.put("grantId", it) }; changed?.let { sw.put("changed", it) }
        link.sharedEvent("grid.switch", sw, "sw-${r.requestId}", gen)
        return Outcome(r.requestId, result)
    }
}
