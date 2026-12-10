package pk.nisar.solarmaster.data

import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.core.*

/**
 * FINAL-01 / item 6: decision-outcome evidence, written only by the phone that may decide (the controller, or a phone alone), so a
 * secondary phone never produces a competing record. One prediction per night, bound to installation, inverter, authority and
 * decision status (always SIMULATED while switching is not commissioned); after dawn it is checked against trusted measurements.
 * Kept under the installation scope so a replacement phone keeps the history.
 */
object PlanOutcomeRepository {
    private fun key() = PortableKnowledge.key("plan_outcomes_")
    private fun pendingKey() = "plan_pending_" + DeviceLinkRepository.evidenceScope()

    fun scores(): List<JSONObject> = runCatching { JSONArray(Store.s(key(), "[]")).let { a -> (0 until a.length()).map { a.getJSONObject(it) } } }.getOrDefault(emptyList())

    /** The binding a record made now would carry; null when this phone may not produce authoritative learning. */
    fun binding(): PlanBinding? {
        val repo = DeviceLinkRepository
        if (repo.member && !repo.mayDecide()) return null
        val installation = repo.installationScope().takeIf { it != "member-unlinked" } ?: return null
        val authority = if (repo.member) "controller@" + (repo.state.value.status?.generation ?: return null) else "standalone"
        return PlanBinding(installation, EquipmentIdentity.current(EquipmentIdentity.INVERTER), authority)
    }

    @Synchronized fun tick(now: Long, plan: IntelligencePlan?, reserveLowPct: Double?) {
        val night = BatteryRepository.state.value.nightPlan?.demand ?: return
        val current = binding() ?: return
        val pending = Store.s(pendingKey(), "").takeIf { it.isNotEmpty() }?.let { runCatching { PlanOutcomes.decode(JSONObject(it)) }.getOrNull() }
        val nowMin = now / 60_000L
        if (pending == null) {
            if (plan?.chosen == null || nowMin !in (night.fromMinute - 60)..night.fromMinute) return
            val chosen = plan.outcomes.firstOrNull { it.strategy == plan.chosen }
            val record = PlanRecord(night.fromMinute, night.toMinute, plan.chosen, chosen?.dawnLowPct, night.highKwh, current, DecisionStatus.SIMULATED, now)
            Store.quiet(pendingKey(), PlanOutcomes.encode(record).toString())
            return
        }
        if (nowMin < pending.nightTo) return
        Store.quiet(pendingKey(), "")
        if (nowMin > pending.nightTo + 180) return           // too late to read the dawn reserve
        val db = pk.nisar.solarmaster.data.db.History.meterDatabase() ?: return
        worker.execute { runCatching { score(db, pending, current, reserveLowPct) } }
    }

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun score(db: pk.nisar.solarmaster.data.db.HistoryDatabase, p: PlanRecord, current: PlanBinding, reserveLowPct: Double?) {
        val rows = pk.nisar.solarmaster.data.db.History.trusted(db, p.nightFrom, p.nightTo)
        val actualKwh = if (rows.count { it.loadW != null } >= (p.nightTo - p.nightFrom) * 0.9) rows.sumOf { it.loadW ?: 0.0 } / 60_000.0 else null
        val breaker = db.breaker().since(p.nightFrom * 60).filter { it.epochSec < p.nightTo * 60 }.map { it.epochSec / 60 to it.closed }
        val outcome = PlanOutcomes.evaluate(p, current, PlanOutcomes.gridDuring(breaker, p.nightFrom, p.nightTo), actualKwh, reserveLowPct) ?: return
        synchronized(this) { Store.quiet(key(), JSONArray((scores() + PlanOutcomes.encode(outcome)).takeLast(365)).toString()) }
    }
}
