package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.data.Status

/**
 * The master phone's full inverter reading as a flat set of numbers, so another phone can show live values without holding
 * any inverter key. Missing readings stay missing (never zero), and the age is carried forward so a phone cannot make an old
 * reading look fresh.
 */
object StatusJson {
    fun toJson(s: Status): JSONObject = JSONObject().apply {
        put("acVolt", s.acVolt); put("acFreq", s.acFreq); put("acWatt", s.acWatt); put("acAmp", s.acAmp)
        put("outVolt", s.outVolt); put("outFreq", s.outFreq)
        put("pvVolt", s.pvVolt); put("pvWatt", s.pvWatt); put("pvAmp", s.pvAmp); put("pvEff", s.pvEff)
        put("temp1", s.temp1); put("temp2", s.temp2); put("fan", s.fan)
        put("loadW", s.loadW); put("loadVA", s.loadVA); put("loadPct", s.loadPct); put("loadA", s.loadA)
        put("battVolt", s.battVolt); put("battPct", s.battPct)
        put("chgA", s.chgA); put("chgW", s.chgW); put("disA", s.disA); put("disW", s.disW)
        put("mode", s.mode.take(100)); put("error", s.error.take(100)); put("chargeMode", s.chargeMode.take(100)); put("lastUpdate", s.lastUpdate.take(100))
        put("updateAgeMin", s.updateAgeMin); put("fetchedAt", s.fetchedAt); put("acKnown", s.acKnown)
        put("missing", JSONArray(s.missing.take(16).map { it.take(100) }))
        s.alertMissing?.let { put("alertMissing", JSONArray(it.take(32).map { f -> f.take(100) })) }
        s.observedChargeA?.let { put("oChgA", it) }; s.observedDischargeA?.let { put("oDisA", it) }; s.observedBattV?.let { put("oBattV", it) }
        s.observedSoc?.let { put("oSoc", it) }; s.observedPvW?.let { put("oPvW", it) }; s.observedLoadW?.let { put("oLoadW", it) }; s.observedAcW?.let { put("oAcW", it) }
        put("oTemps", JSONArray(s.observedTempsC.take(8)))
    }

    private fun JSONObject.d(k: String): Double = optDouble(k, 0.0).let { if (it.isNaN()) 0.0 else it }
    private fun JSONObject.od(k: String): Double? = if (has(k) && !isNull(k)) (opt(k) as? Number)?.toDouble()?.takeIf { it.isFinite() } else null

    /**
     * [masterAtMs] is when the master fetched it; [nowMs] this phone's clock. The reading ages by the time since, so a master that
     * went quiet turns this phone's display stale instead of showing the last values as current.
     */
    fun fromJson(j: JSONObject, masterAtMs: Long, nowMs: Long): Status {
        val extra = ((nowMs - masterAtMs).coerceAtLeast(0L)) / 60_000L
        val base = j.optLong("updateAgeMin", -1)
        val missing = j.optJSONArray("missing")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
        val temps = j.optJSONArray("oTemps")?.let { a -> (0 until a.length()).map { a.optDouble(it) }.filter { !it.isNaN() } } ?: emptyList()
        return Status(
            j.d("acVolt"), j.d("acFreq"), j.d("acWatt"), j.d("acAmp"), j.d("outVolt"), j.d("outFreq"),
            j.d("pvVolt"), j.d("pvWatt"), j.d("pvAmp"), j.d("pvEff"), j.d("temp1"), j.d("temp2"), j.d("fan"),
            j.d("loadW"), j.d("loadVA"), j.d("loadPct"), j.d("loadA"), j.d("battVolt"), j.d("battPct"),
            j.d("chgA"), j.d("chgW"), j.d("disA"), j.d("disW"),
            j.optString("mode"), j.optString("error"), j.optString("chargeMode"), j.optString("lastUpdate"),
            if (base < 0) -1 else base + extra, masterAtMs, (j.opt("acKnown") == true && j.od("acVolt")?.let { it in 0.0..5000.0 } == true), missing,
            j.od("oChgA"), j.od("oDisA"), j.od("oBattV"), j.od("oSoc"), j.od("oPvW"), j.od("oLoadW"), temps, j.od("oAcW"),
            j.optJSONArray("alertMissing")?.let { v -> (0 until v.length()).map { v.optString(it) } })
    }

    /** The whole snapshot the host accepts: headline numbers plus the status. Never contains a key, credential or identifier of this phone. */
    fun snapshot(s: Status, atMs: Long, breaker: JSONObject? = null): JSONObject = JSONObject().put("atMs", atMs).put("pvW", s.pvWatt).put("loadW", s.loadW)
        .put("battV", s.battVolt).put("battA", s.chgA - s.disA).put("status", toJson(s)).apply { breaker?.let { put("breaker", it) } }

    /** What the master's own breaker reading says, for phones that cannot reach the breaker. [closed] null = unknown. */
    fun breakerJson(closed: Boolean?, fresh: Boolean, readAtMs: Long, watts: Double? = null): JSONObject = JSONObject().put("fresh", fresh).put("readAtMs", readAtMs)
        .apply { closed?.let { put("closed", it) }; watts?.let { put("watts", it) } }
}
