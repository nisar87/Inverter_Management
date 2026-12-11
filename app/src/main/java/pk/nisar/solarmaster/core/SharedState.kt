package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject

/** One record of the shared installation log, exactly as the server stored it. */
data class SharedEvent(val rev: Long, val type: String, val opId: String, val by: String, val at: Long, val gen: Long?, val payload: JSONObject)

/** The master phone's latest reading, in memory on the host. Absent after a host restart: phones then show "no data", never an old number as current. */
data class SharedTelemetry(val atMs: Long, val receivedAt: Long, val by: String, val generation: Long, val status: JSONObject?, val breaker: JSONObject?,
                           /** Age measured by the SERVER's clock when it answered. The master's own timestamps are never used to judge freshness. */
                           val ageMs: Long? = null)

/** A manual operation asked for by any phone. Only the master authorizes and executes it. */
data class SharedRequest(val requestId: String, val kind: String, val target: String, val value: String, val by: String, val at: Long, val state: String, val observed: String?,
                         val grantId: String? = null, val controllerGeneration: Long? = null, val intentGen: Long? = null)

data class SharedPage(val rev: Long, val upTo: Long, val more: Boolean, val events: List<SharedEvent>, val requests: List<SharedRequest>,
                      val openCommands: Int, val floors: Map<String, Long>, val telemetry: SharedTelemetry?,
                      /** Installation-wide equipment identity per kind (inverter, breaker): the server's current epoch id. */
                      val equipment: Map<String, String> = emptyMap(),
                      /** When each current identity began (the controller's record time), for binding daily totals (CP1-04). */
                      val equipmentAt: Map<String, Long> = emptyMap())

object SharedParse {
    private fun JSONObject.optText(k: String): String? = if (isNull(k)) null else optString(k, "").ifEmpty { null }
    private fun objects(a: JSONArray?): List<JSONObject> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }

    fun page(j: JSONObject): SharedPage {
        val events = objects(j.optJSONArray("events")).map {
            SharedEvent(it.getLong("rev"), it.getString("type"), it.getString("opId"), it.getString("by"), it.getLong("at"),
                if (it.has("gen") && !it.isNull("gen")) it.getLong("gen") else null, it.getJSONObject("payload"))
        }
        val requests = objects(j.optJSONArray("openRequests")).map {
            SharedRequest(it.getString("requestId"), it.getString("kind"), it.getString("target"), it.getString("value"), it.getString("by"), it.getLong("at"), it.getString("state"), it.optText("observed"),
                it.optText("grantId"), if (it.has("gen") && !it.isNull("gen")) it.getLong("gen") else null, if (it.has("ig") && !it.isNull("ig")) it.getLong("ig") else null)
        }
        // Malformed live data must not prevent applying otherwise valid journal
        // events; reject the live projection rather than coercing numeric strings.
        val t=j.optJSONObject("telemetry")?.let{obj->
            runCatching{
                fun long(k:String):Long{
                    val v=obj.get(k)
                    require(v is Number && v.toDouble().isFinite() && v.toDouble()==v.toLong().toDouble())
                    return v.toLong()
                }
                val by=obj.get("by") as? String ?:error("Invalid telemetry origin")
                val at=long("atMs");val received=long("receivedAt");val gen=long("generation")
                require(at>0 && received>0 && gen>0 && by.isNotBlank())
                SharedTelemetry(at,received,by,gen,obj.optJSONObject("status"),obj.optJSONObject("breaker"),
                    if(obj.isNull("ageMs"))null else long("ageMs"))
            }.getOrNull()
        }
        val floors = HashMap<String, Long>()
        j.optJSONObject("floors")?.let { f -> f.keys().forEach { k -> floors[k] = f.optLong(k) } }
        val equipment = HashMap<String, String>(); val equipmentAt = HashMap<String, Long>()
        j.optJSONObject("equipment")?.let { eq -> eq.keys().forEach { k ->
            val id = eq.optJSONObject(k)?.optString("epochId", "").orEmpty()
            if (k in setOf("inverter", "breaker") && Regex("^[a-f0-9]{32}$").matches(id)) {
                equipment[k] = id
                eq.optJSONObject(k)?.optLong("atMs", 0L)?.takeIf { it > 0 }?.let { equipmentAt[k] = it }
            }
        } }
        return SharedPage(j.getLong("rev"), j.getLong("upTo"), j.optBoolean("more", false), events, requests, objects(j.optJSONArray("openCommands")).size, floors, t, equipment, equipmentAt)
    }
}

/** One confirmed (or uncertain) change of the grid breaker, as recorded by the master after its own read-back. */
data class SwitchEntry(val atMs: Long, val source: String, val action: String, val solarW: Double?, val reason: String, val result: String, val requestId: String?, val intent: String?,
                       /** How long the breaker then stayed in this state, from the next recorded change. Null for the latest one. */
                       val heldMs: Long? = null,
                       /** False when the breaker was already in the requested state: no transition happened, so nothing starts or ends a period. */
                       val changed: Boolean = true)

/** An inverter-setting change as the master recorded it (the lease, then the result). Same on every phone. */
data class SharedChange(val commandId: String, val key: String, val from: String, val to: String, val atMs: Long, val by: String, val state: String,
                        /** The equipment identity the write was aimed at, when the phone recorded it. */
                        val equipment: String? = null)

object SharedProjection {
    /** Inverter-setting changes, newest first. A change with no recorded result stays "SENT": it is never shown as done. */
    fun changes(events: List<SharedEvent>): List<SharedChange> {
        val begin = LinkedHashMap<String, SharedEvent>(); val state = HashMap<String, String>()
        for (e in events.sortedBy { it.rev }) when (e.type) {
            "command.begin" -> begin.putIfAbsent(e.payload.getString("commandId"), e)
            "command.finish" -> state[e.payload.getString("commandId")] = e.payload.getString("outcome")
            "command.review" -> state[e.payload.getString("commandId")] = "REVIEWED"
            // The server lapses a command that lost its authority or never reported a result: it then needs a review.
            "sys.lapse" -> e.payload.optString("requestId").takeIf { it in begin && state[it] == null }?.let { state[it] = e.payload.optString("state") }
        }
        return begin.values.map { e -> val p = e.payload
            SharedChange(p.getString("commandId"), p.getString("key"), p.getString("from"), p.getString("to"), e.at, e.by, state[p.getString("commandId")] ?: "SENT",
                p.optString("equipment", "").ifEmpty { null }) }.sortedByDescending { it.atMs }
    }

    /** Actual switching only. Simulated decisions are never in the shared log, so they cannot appear here. Newest first, de-duplicated by time and action. */
    fun timeline(events: List<SharedEvent>): List<SwitchEntry> {
        val raw = events.filter { it.type == "grid.switch" }.map {
            val p = it.payload
            SwitchEntry(p.getLong("atMs"), p.getString("source"), p.getString("action"), if (p.isNull("solarW")) null else p.getDouble("solarW"),
                p.getString("reason"), p.getString("result"), p.optText("requestId"), p.optText("intent"), changed = !p.has("changed") || p.optBoolean("changed", true))
        }.distinctBy { it.atMs to it.action }.sortedBy { it.atMs }
        // A period is measured only between two CONFIRMED changes that follow each other with nothing uncertain in between, and the second
        // must be the opposite state. An uncertain change, or a "request" that found the breaker already there, never turns into a known
        // duration (the breaker may have been in either state while we were not watching).
        val out = ArrayList<SwitchEntry>()
        val moves = raw.filter { it.changed }
        for (e in raw) {
            val next = if (e.changed && e.result == "CONFIRMED") moves.firstOrNull { it.atMs > e.atMs } else null
            out += if (next != null && next.result == "CONFIRMED" && next.action != e.action) e.copy(heldMs = next.atMs - e.atMs) else e
        }
        return out.reversed()
    }
    private fun JSONObject.optText(k: String): String? = if (isNull(k)) null else optString(k, "").ifEmpty { null }

    /** Shared preferences: the latest write per key wins. */
    fun preferences(events: List<SharedEvent>): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        events.filter { it.type == "pref.set" }.sortedBy { it.rev }.forEach { m[it.payload.getString("key")] = it.payload.getString("value") }
        return m
    }

    /** The newest state of each request the phone has seen, from the events it holds plus the open list the server sends. */
    fun openFor(requests: List<SharedRequest>, mine: String): List<SharedRequest> = requests.filter { it.by == mine }.sortedByDescending { it.at }
}

/** The QR/deep link a new phone opens: `solarmaster://pair?s=<origin>&c=<code>`. The code is the only secret in it. */
data class PairingLink(val server: String?, val code: String,
                       /** Local HTTPS: the host's full SPKI pin and installation id, confirmed by the owner before pairing. */
                       val pin: String? = null, val installation: String? = null) {
    fun toUri(): String = if (server == null) code else "solarmaster://pair?s=" + java.net.URLEncoder.encode(server, "UTF-8") + "&c=" + code +
        (if (pin != null && installation != null) "&p=" + java.net.URLEncoder.encode(pin, "UTF-8") + "&i=" + installation else "")
}

object PairingLinks {
    private val CODE = Regex("^[A-Za-z0-9_-]{22,64}$")
    /** Accepts the full link or a bare code. Returns null for anything else. A server in the link must be https. */
    fun parse(text: String): PairingLink? {
        val t = text.trim()
        if (CODE.matches(t)) return PairingLink(null, t)
        if (!t.startsWith("solarmaster://pair?")) return null
        val q = t.substringAfter('?').split('&').mapNotNull { kv -> kv.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to java.net.URLDecoder.decode(it[1], "UTF-8") } }.toMap()
        val code = q["c"]?.takeIf { CODE.matches(it) } ?: return null
        val server = q["s"]?.let { ServerUrl.normalize(it) ?: return null }
        // A pin and an installation id come together, only with a server, and only well-formed; anything else is not a pairing link.
        val pin = q["p"]; val inst = q["i"]
        if ((pin == null) != (inst == null)) return null
        if (pin != null && (server == null || !TlsPins.valid(pin) || !TlsPins.validInstallation(inst))) return null
        return PairingLink(server, code, pin, inst)
    }
}
