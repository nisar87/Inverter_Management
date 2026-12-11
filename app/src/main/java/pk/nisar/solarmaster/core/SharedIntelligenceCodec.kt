package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * FINAL-02: the controller's learned intelligence as one bounded, advisory snapshot that every enrolled phone reads, so secondary
 * phones neither learn, poll vendors nor spend on AI. Mirrors server/intelligence.js exactly; unknown fields are refused both ways.
 * No coordinates, device identifiers, tariffs or command parameters cross this contract.
 */
data class SharedForecastDay(val date: String, val lowKwh: Double?, val kwh: Double?, val referenceKwh: Double?)
data class SharedForecastQuality(val days: Int, val errorPct: Double?)
data class SharedNight(val fromMinute: Long, val toMinute: Long, val lowKwh: Double, val typicalKwh: Double, val highKwh: Double, val nights: Int)
data class SharedReserve(val requiredPct: Double, val reasons: List<String>, val lowPct: Double?, val uncertaintyPct: Double?, val calibration: String?)
data class SharedRecovery(val active: Boolean, val tierA: Int?, val reason: String)
data class SharedOutcome(val strategy: String, val feasible: Boolean, val dawnLowPct: Double?, val gridKwhHigh: Double?, val blockedBy: List<String>)
data class SharedPlan(val chosen: String?, val why: String, val outcomes: List<SharedOutcome>)
data class SharedDecision(val action: String, val reason: String, val change: String, val codes: List<String>, val atMs: Long)
data class SharedMaintenance(val id: String, val title: String, val status: String, val dueMs: Long?)
data class SharedPump(val evidence: String, val abnormal: List<String>)
data class SharedReport(val kind: String, val period: String, val text: String, val source: String, val atMs: Long)
data class SharedIntelligence(val issuedAt: Long, val equipment: String?, val forecastDays: List<SharedForecastDay>?, val quality: SharedForecastQuality?,
                              val night: SharedNight?, val reserve: SharedReserve, val recovery: SharedRecovery?, val plan: SharedPlan?,
                              val decision: SharedDecision?, val maintenance: List<SharedMaintenance>, val pump: SharedPump, val reports: List<SharedReport>)
data class SharedIntelligenceRead(val snapshot: SharedIntelligenceEnvelope?)
data class SharedIntelligenceEnvelope(val by: String, val generation: Long, val receivedAt: Long, val ageMs: Long, val data: SharedIntelligence)

object SharedIntelligenceCodec {
    const val HOLD_MS = 15 * 60_000L
    const val MAX_BYTES = 32 * 1024
    val STRATEGIES = Strategy.values().map { it.name }.toSet()
    val REPORT_KINDS = setOf("daily", "weekly", "monthly", "anomaly", "health")
    private val CODE = Regex("[A-Z0-9_]{1,48}")
    private val DATE = Regex("\\d{4}-\\d{2}-\\d{2}")

    private fun exact(j: JSONObject, vararg keys: String) = require(j.keys().asSequence().toSet() == keys.toSet())
    private fun num(j: JSONObject, k: String, lo: Double, hi: Double): Double =
        (j.get(k) as? Number ?: error("number")).toDouble().also { require(it.isFinite() && it in lo..hi) }
    private fun nnum(j: JSONObject, k: String, lo: Double, hi: Double): Double? = if (j.isNull(k)) null else num(j, k, lo, hi)
    private fun long(j: JSONObject, k: String, lo: Long, hi: Long): Long {
        val v = j.get(k); require(v is Number && v.toDouble() == v.toLong().toDouble()); return v.toLong().also { require(it in lo..hi) }
    }
    private fun str(j: JSONObject, k: String, max: Int): String = (j.get(k) as? String ?: error("string")).also { require(it.length <= max) }
    private fun code(v: Any?): String = (v as? String ?: error("code")).also { require(CODE.matches(it)) }
    private fun codes(a: JSONArray, max: Int) = (0 until a.length()).map { code(a.get(it)) }.also { require(it.size <= max) }
    private fun bool(j: JSONObject, k: String) = j.get(k) as? Boolean ?: error("bool")
    private fun ts(j: JSONObject, k: String) = long(j, k, 1, 4_000_000_000_000L)
    private fun <T> list(a: JSONArray, max: Int, f: (JSONObject) -> T): List<T> { require(a.length() <= max); return (0 until a.length()).map { f(a.getJSONObject(it)) } }

    fun decode(j: JSONObject): SharedIntelligence {
        exact(j, "schema", "issuedAt", "equipment", "forecast", "night", "reserve", "recovery", "plan", "decision", "maintenance", "pump", "reports")
        require(long(j, "schema", 1, 1) == 1L)
        val issued = ts(j, "issuedAt")
        val equipment = if (j.isNull("equipment")) null else str(j, "equipment", 32).also { require(it.matches(Regex("[a-f0-9]{32}"))) }
        var days: List<SharedForecastDay>? = null; var quality: SharedForecastQuality? = null
        if (!j.isNull("forecast")) {
            val f = j.getJSONObject("forecast"); exact(f, "days", "quality")
            days = list(f.getJSONArray("days"), 7) { d -> exact(d, "date", "lowKwh", "kwh", "referenceKwh")
                SharedForecastDay(str(d, "date", 10).also { require(DATE.matches(it)) }, nnum(d, "lowKwh", 0.0, 1500.0), nnum(d, "kwh", 0.0, 1500.0), nnum(d, "referenceKwh", 0.0, 1500.0))
                    .also { require(it.lowKwh == null || it.kwh == null || it.lowKwh <= it.kwh) } }
            if (!f.isNull("quality")) { val q = f.getJSONObject("quality"); exact(q, "days", "errorPct")
                quality = SharedForecastQuality(long(q, "days", 0, 3650).toInt(), nnum(q, "errorPct", 0.0, 1000.0)) }
        }
        val night = if (j.isNull("night")) null else j.getJSONObject("night").let { n -> exact(n, "fromMinute", "toMinute", "lowKwh", "typicalKwh", "highKwh", "nights")
            val from = long(n, "fromMinute", 1, 70_000_000); val low = num(n, "lowKwh", 0.0, 100.0); val typ = num(n, "typicalKwh", low, 100.0)
            SharedNight(from, long(n, "toMinute", from + 1, from + 24 * 60), low, typ, num(n, "highKwh", typ, 100.0), long(n, "nights", 0, 3650).toInt()) }
        val r = j.getJSONObject("reserve"); exact(r, "requiredPct", "reasons", "lowPct", "uncertaintyPct", "calibration")
        val reserve = SharedReserve(num(r, "requiredPct", 0.0, 100.0), codes(r.getJSONArray("reasons"), 12), nnum(r, "lowPct", 0.0, 100.0),
            nnum(r, "uncertaintyPct", 0.0, 100.0), if (r.isNull("calibration")) null else code(r.get("calibration")))
        val recovery = if (j.isNull("recovery")) null else j.getJSONObject("recovery").let { c -> exact(c, "active", "tierA", "reason")
            SharedRecovery(bool(c, "active"), if (c.isNull("tierA")) null else long(c, "tierA", 0, 200).toInt(), code(c.get("reason"))) }
        val plan = if (j.isNull("plan")) null else j.getJSONObject("plan").let { p -> exact(p, "chosen", "why", "outcomes")
            SharedPlan(if (p.isNull("chosen")) null else str(p, "chosen", 48).also { require(it in STRATEGIES) }, str(p, "why", 600),
                list(p.getJSONArray("outcomes"), 3) { o -> exact(o, "strategy", "feasible", "dawnLowPct", "gridKwhHigh", "blockedBy")
                    SharedOutcome(str(o, "strategy", 48).also { require(it in STRATEGIES) }, bool(o, "feasible"), nnum(o, "dawnLowPct", -1000.0, 1000.0),
                        nnum(o, "gridKwhHigh", 0.0, 100.0), codes(o.getJSONArray("blockedBy"), 12)) }) }
        val decision = if (j.isNull("decision")) null else j.getJSONObject("decision").let { d -> exact(d, "action", "reason", "change", "codes", "atMs")
            SharedDecision(code(d.get("action")), str(d, "reason", 600), str(d, "change", 600), codes(d.getJSONArray("codes"), 16), long(d, "atMs", 1, issued)) }
        val maintenance = list(j.getJSONArray("maintenance"), 40) { m -> exact(m, "id", "title", "status", "dueMs")
            SharedMaintenance(str(m, "id", 64).also { require(it.matches(Regex("[A-Za-z0-9_.:-]{1,64}"))) }, str(m, "title", 120), code(m.get("status")),
                if (m.isNull("dueMs")) null else ts(m, "dueMs")) }
        val pj = j.getJSONObject("pump"); exact(pj, "evidence", "abnormal")
        val pa = pj.getJSONArray("abnormal"); require(pa.length() <= 10)
        val pump = SharedPump(code(pj.get("evidence")), (0 until pa.length()).map { (pa.get(it) as? String ?: error("text")).also { s -> require(s.length <= 160) } })
        val reports = list(j.getJSONArray("reports"), 10) { x -> exact(x, "kind", "period", "text", "source", "atMs")
            SharedReport(str(x, "kind", 16).also { require(it in REPORT_KINDS) }, str(x, "period", 32), str(x, "text", 4000),
                str(x, "source", 8).also { require(it == "local" || it == "ai") }, long(x, "atMs", 1, issued)) }
        return SharedIntelligence(issued, equipment, days, quality, night, reserve, recovery, plan, decision, maintenance, pump, reports)
    }

    private fun n(v: Any?) = v ?: JSONObject.NULL

    /** Encodes and re-validates; a snapshot that would be refused is never sent. */
    fun encode(s: SharedIntelligence): JSONObject {
        val j = JSONObject().put("schema", 1).put("issuedAt", s.issuedAt).put("equipment", n(s.equipment))
            .put("forecast", s.forecastDays?.let { days -> JSONObject().put("days", JSONArray(days.map { d ->
                JSONObject().put("date", d.date).put("lowKwh", n(d.lowKwh)).put("kwh", n(d.kwh)).put("referenceKwh", n(d.referenceKwh)) }))
                .put("quality", s.quality?.let { JSONObject().put("days", it.days).put("errorPct", n(it.errorPct)) } ?: JSONObject.NULL) } ?: JSONObject.NULL)
            .put("night", s.night?.let { JSONObject().put("fromMinute", it.fromMinute).put("toMinute", it.toMinute).put("lowKwh", it.lowKwh)
                .put("typicalKwh", it.typicalKwh).put("highKwh", it.highKwh).put("nights", it.nights) } ?: JSONObject.NULL)
            .put("reserve", s.reserve.let { JSONObject().put("requiredPct", it.requiredPct).put("reasons", JSONArray(it.reasons))
                .put("lowPct", n(it.lowPct)).put("uncertaintyPct", n(it.uncertaintyPct)).put("calibration", n(it.calibration)) })
            .put("recovery", s.recovery?.let { JSONObject().put("active", it.active).put("tierA", n(it.tierA)).put("reason", it.reason) } ?: JSONObject.NULL)
            .put("plan", s.plan?.let { p -> JSONObject().put("chosen", n(p.chosen)).put("why", p.why).put("outcomes", JSONArray(p.outcomes.map { o ->
                JSONObject().put("strategy", o.strategy).put("feasible", o.feasible).put("dawnLowPct", n(o.dawnLowPct)).put("gridKwhHigh", n(o.gridKwhHigh))
                    .put("blockedBy", JSONArray(o.blockedBy)) })) } ?: JSONObject.NULL)
            .put("decision", s.decision?.let { d -> JSONObject().put("action", d.action).put("reason", d.reason).put("change", d.change)
                .put("codes", JSONArray(d.codes)).put("atMs", d.atMs) } ?: JSONObject.NULL)
            .put("maintenance", JSONArray(s.maintenance.map { JSONObject().put("id", it.id).put("title", it.title).put("status", it.status).put("dueMs", n(it.dueMs)) }))
            .put("pump", JSONObject().put("evidence", s.pump.evidence).put("abnormal", JSONArray(s.pump.abnormal)))
            .put("reports", JSONArray(s.reports.map { JSONObject().put("kind", it.kind).put("period", it.period).put("text", it.text)
                .put("source", it.source).put("atMs", it.atMs) }))
        decode(JSONObject(j.toString()))
        require(j.toString().toByteArray().size <= MAX_BYTES)
        return j
    }

    fun read(j: JSONObject): SharedIntelligenceEnvelope? {
        exact(j, "ok", "snapshot"); require(j.get("ok") == true)
        if (j.isNull("snapshot")) return null
        val s = j.getJSONObject("snapshot"); exact(s, "by", "generation", "receivedAt", "ageMs", "data")
        val by = (s.get("by") as? String ?: error("by")).also { require(it.matches(Regex("[A-Za-z0-9_-]{8,64}"))) }
        val data = decode(s.getJSONObject("data"))
        return SharedIntelligenceEnvelope(by, long(s, "generation", 1, 9_007_199_254_740_991L), long(s, "receivedAt", data.issuedAt, 4_000_000_000_000L),
            long(s, "ageMs", 0, HOLD_MS - 1), data)
    }

    /** Still the controller's current view: same healthy controller and generation, and within the hold since it was received. */
    fun current(s: SharedIntelligenceEnvelope, a: AuthorityState?, elapsed: Long): SharedIntelligence? =
        s.data.takeIf { a != null && a.state == "active" && a.controllerHealthy && a.controllerId == s.by && a.generation == s.generation &&
            elapsed in 0 until HOLD_MS && s.ageMs + elapsed < HOLD_MS }
}
