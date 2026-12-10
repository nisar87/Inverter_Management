package pk.nisar.solarmaster.data

import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.core.*

/**
 * FINAL-01: decision-outcome evidence. At dusk the plan's prediction is kept; after dawn it is scored against the measured dawn
 * reserve and the measured night demand (trusted readings only). Scores are kept per installation scope for review and tuning.
 */
object PlanOutcomeRepository {
    private fun key() = "plan_outcomes_" + DeviceLinkRepository.evidenceScope()
    private fun pendingKey() = "plan_pending_" + DeviceLinkRepository.evidenceScope()

    fun scores(): List<JSONObject> = runCatching { JSONArray(Store.s(key(), "[]")).let { a -> (0 until a.length()).map { a.getJSONObject(it) } } }.getOrDefault(emptyList())

    @Synchronized fun tick(now: Long, plan: IntelligencePlan?, reserveLowPct: Double?) {
        val night = BatteryRepository.state.value.nightPlan?.demand ?: return
        val pending = Store.s(pendingKey(), "").takeIf { it.isNotEmpty() }?.let { runCatching { JSONObject(it) }.getOrNull() }
        val nowMin = now / 60_000L
        if (pending == null) {
            // Keep one prediction per night, made within the hour before the night begins.
            if (plan == null || nowMin !in (night.fromMinute - 60)..night.fromMinute) return
            val chosen = plan.outcomes.firstOrNull { it.strategy == plan.chosen }
            Store.quiet(pendingKey(), JSONObject().put("from", night.fromMinute).put("to", night.toMinute).put("strategy", plan.chosen?.name ?: "")
                .put("dawnLowPct", chosen?.dawnLowPct ?: JSONObject.NULL).put("nightHighKwh", night.highKwh).toString())
            return
        }
        val to = pending.getLong("to")
        if (nowMin < to || nowMin > to + 180) { if (nowMin > to + 180) Store.quiet(pendingKey(), ""); return }
        val db = pk.nisar.solarmaster.data.db.History.meterDatabase() ?: return
        Store.quiet(pendingKey(), "")      // scored once; the database read runs off the caller's thread
        worker.execute { runCatching { score(db, pending, reserveLowPct) } }
    }

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun score(db: pk.nisar.solarmaster.data.db.HistoryDatabase, pending: JSONObject, reserveLowPct: Double?) {
        val to = pending.getLong("to")
        val rows = pk.nisar.solarmaster.data.db.History.trusted(db, pending.getLong("from"), to)
        val covered = rows.count { it.loadW != null }
        val actualKwh = if (covered >= (to - pending.getLong("from")) * 0.9) rows.sumOf { it.loadW ?: 0.0 } / 60_000.0 else null
        val prediction = PlanPrediction(pending.getLong("from") * 60_000L, Strategy.values().firstOrNull { it.name == pending.optString("strategy") } ?: Strategy.GRID_ON,
            if (pending.isNull("dawnLowPct")) null else pending.getDouble("dawnLowPct"), pending.getDouble("nightHighKwh"))
        val sc = PlanScoring.score(prediction, reserveLowPct, actualKwh)
        val list = listOf(JSONObject().put("night", pending.getLong("from")).put("strategy", prediction.strategy.name)
            .put("predictedDawnLowPct", prediction.dawnLowPct ?: JSONObject.NULL).put("actualDawnPct", reserveLowPct ?: JSONObject.NULL)
            .put("predictedNightHighKwh", prediction.nightHighKwh).put("actualNightKwh", actualKwh ?: JSONObject.NULL)
            .put("conservative", sc.conservative ?: JSONObject.NULL).put("demandWithinBand", sc.demandWithinBand ?: JSONObject.NULL))
        synchronized(this) { Store.quiet(key(), JSONArray((scores() + list.last()).takeLast(120)).toString()) }
    }
}
