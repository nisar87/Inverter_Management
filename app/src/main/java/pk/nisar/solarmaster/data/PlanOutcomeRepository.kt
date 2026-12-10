package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.*

/**
 * FINAL-01 / item 6 / LAI-01: decision-outcome evidence, kept as permanent experience episodes in Room. Written only by the phone
 * that may decide (the controller, or a phone alone), so a secondary phone never produces a competing record. One episode per
 * night, bound to installation, inverter, authority and decision status (always SIMULATED while switching is not commissioned);
 * after dawn it is completed with what trusted measurements show. Episodes carry the installation scope, so a replacement phone
 * of the same installation keeps them.
 */
object PlanOutcomeRepository {
    /** The binding a record made now would carry; null when this phone may not produce authoritative learning. */
    fun binding(): PlanBinding? {
        val repo = DeviceLinkRepository
        if (repo.member && !repo.mayDecide()) return null
        val installation = repo.installationScope().takeIf { it != "member-unlinked" } ?: return null
        val authority = if (repo.member) "controller@" + (repo.state.value.status?.generation ?: return null) else "standalone"
        return PlanBinding(installation, EquipmentIdentity.current(EquipmentIdentity.INVERTER), authority)
    }

    /** Recent completed night-plan outcomes (newest last), for sharing and reports. Must run off the main thread. */
    fun scores(limit: Int = 30): List<JSONObject> = runCatching {
        val db = ExperienceRepository.database() ?: return emptyList()
        db.experience().recent("NIGHT_PLAN", DeviceLinkRepository.installationScope(), limit).filter { it.outcome != null }
            .map { JSONObject(it.outcome!!) }.reversed()
    }.getOrDefault(emptyList())

    @Volatile private var lastContext: PlanningContext? = null
    fun context(c: PlanningContext) { lastContext = c }

    fun tick(now: Long, plan: IntelligencePlan?, reserveLowPct: Double?) {
        val night = BatteryRepository.state.value.nightPlan?.demand ?: return
        val current = binding() ?: return
        val ctx = lastContext
        ExperienceRepository.run {
            val db = ExperienceRepository.database() ?: return@run
            EquipmentProfiles.ensure(db, current.installation, now)
            val nowMin = now / 60_000L
            // Complete every pending episode whose night has ended (within three hours of dawn; later ones expire unscored).
            for (e in db.experience().pending(now, 20).filter { it.kind == "NIGHT_PLAN" && it.installation == current.installation }) {
                val endMin = (e.endedAt ?: continue) / 60_000L
                if (nowMin < endMin) continue
                if (nowMin > endMin + 180) { ExperienceRepository.complete(db, e, null, now); continue }
                val rec = PlanRecord(e.startedAt / 60_000L, endMin, Strategy.valueOf(e.chosen ?: continue),
                    org.json.JSONArray(e.strategies).let { a -> (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.getBoolean("chosen") } }
                        ?.let { if (it.isNull("dawnLowPct")) null else it.getDouble("dawnLowPct") },
                    JSONObject(e.situation).optDouble("nightHighKwh", Double.NaN).takeIf { it.isFinite() } ?: continue,
                    PlanBinding(e.installation, JSONObject(e.equipment).let { if (it.isNull("inverter")) null else it.getString("inverter") }, e.authority),
                    DecisionStatus.valueOf(e.decisionStatus), e.createdAt)
                val rows = pk.nisar.solarmaster.data.db.History.household(db, rec.nightFrom, rec.nightTo)
                val actualKwh = if (rows.count { it.loadW != null } >= (rec.nightTo - rec.nightFrom) * 0.9) rows.sumOf { it.loadW ?: 0.0 } / 60_000.0 else null
                val breaker = db.breaker().since(rec.nightFrom * 60).filter { it.epochSec < rec.nightTo * 60 }.map { it.epochSec / 60 to it.closed }
                // LAI-06: the bank's own measured behaviour through the same night, kept permanently.
                runCatching { BatteryLifetimeRepository.record(db, current.installation, rec.nightFrom, rec.nightTo, now) }
                // A binding that no longer matches (other installation, inverter or authority) is not scored: the episode expires.
                ExperienceRepository.complete(db, e, PlanOutcomes.evaluate(rec, current, PlanOutcomes.gridDuring(breaker, rec.nightFrom, rec.nightTo), actualKwh, reserveLowPct), now)
            }
            // One prediction per night, made within the hour before the night begins.
            if (plan?.chosen != null && ctx != null && nowMin in (night.fromMinute - 60)..night.fromMinute) {
                ExperienceRepository.recordNightPlan(db, ctx, plan, night.fromMinute, night.toMinute, current, now)
                // LAI-03: when the situation calls for it, ask for outside help (controller with AI turned on only; once per trigger per day).
                if (DeviceLinkRepository.member) runCatching {
                    val profile = SystemProfile.current()
                    AiConsultant.consider(db, ctx, plan, current.installation, EquipmentProfiles.batteryEpoch(), now,
                        { runCatching { PlanReplayRepository.days(now, 60) }.getOrNull() }, profile.bankWh, Policy(reservePct = profile.reservePct))
                }
            }
        }
    }
}
