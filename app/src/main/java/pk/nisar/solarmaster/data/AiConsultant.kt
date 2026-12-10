package pk.nisar.solarmaster.data

import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.*

/**
 * LAI-03: proactive consultation. On the controller only, when AI is turned on, the app asks for outside help by itself when its own
 * intelligence finds the situation unfamiliar, finds similar past nights disagreeing, has just seen a poor outcome or repeatedly
 * ineffective plans, sees backup declining, demand clearly above plan, a change of season, new battery equipment, or low confidence. At most one consultation per trigger per day; the same evidence is answered once for all phones
 * by the server. Every consultation is recorded before it is sent and kept with its evidence, provider, model and what became of
 * it; a reply is only ever a suggestion until simulation and measured outcomes support it. When AI is unavailable nothing changes:
 * the local planner keeps its conservative plan.
 */
object AiConsultant {
    @Volatile var transport: (JSONObject) -> Pair<String, JSONObject?>? = { body ->
        DeviceLinkRepository.liveSession()?.link?.aiConsult(body)?.let { r -> (r.value?.first ?: if (r.unreachable) "unreachable" else (r.reason ?: "error")) to r.value?.second }
    }

    /** Further situations worth outside help, all from measured evidence (LAI-03). */
    data class Signals(val batteryDeclining: Boolean = false, val abnormalDemand: Boolean = false, val repeatedlyIneffective: Boolean = false,
                       val seasonChanged: Boolean = false)

    fun signals(recent: List<PastCase>, trend: BatteryTrendReport?, season: String): Signals {
        val ratios = recent.take(3).mapNotNull { it.actualOverPredicted }
        return Signals(
            batteryDeclining = trend?.trend == BackupTrend.DECLINING,
            // Two or more of the last three nights used clearly more than planned.
            abnormalDemand = ratios.count { it > 1.25 } >= 2,
            // The plan left too little reserve on three of the last five judged nights.
            repeatedlyIneffective = recent.take(5).count { it.reserveConservative == false } >= 3,
            // The newest judged night belongs to another season than tonight, and enough history exists to say so.
            seasonChanged = recent.size >= 7 && recent.first().features.season.isNotEmpty() && recent.first().features.season != season)
    }

    fun trigger(a: SituationAssessment?, lastBadOutcome: Boolean, newBattery: Boolean, confidence: ExperienceModel.Confidence,
                s: Signals = Signals()): String? = when {
        newBattery -> "NEW_EQUIPMENT"
        s.repeatedlyIneffective -> "REPEATEDLY_INEFFECTIVE"
        lastBadOutcome -> "POOR_OUTCOME"
        s.batteryDeclining -> "BATTERY_BEHAVIOUR"
        s.abnormalDemand -> "ABNORMAL_DEMAND"
        a?.conflicting == true -> "CONFLICTING"
        a?.familiarity == Familiarity.UNFAMILIAR -> "UNFAMILIAR"
        s.seasonChanged -> "SEASON_CHANGE"
        confidence == ExperienceModel.Confidence.LOW -> "LOW_CONFIDENCE"
        else -> null
    }

    fun evidence(ctx: PlanningContext, plan: IntelligencePlan, a: SituationAssessment?, month: Int, recent: List<PastCase>): JSONObject {
        val f = ExperienceModel.features(ctx, month); val abs = f.getJSONObject("abs")
        val ratios = recent.mapNotNull { it.actualOverPredicted }
        val out = JSONObject()
        fun add(k: String, v: Any?) { if (v != null && v != JSONObject.NULL) out.put(k, v) }
        add("nightOverUsable", f.opt("nightOverUsable")); add("harvestOverNight", f.opt("harvestOverNight")); add("headroomOverNight", f.opt("headroomOverNight"))
        add("uncertaintyPct", f.opt("uncertaintyPct")); add("nightHighKwh", abs.opt("nightHighKwh")); add("usableKwh", abs.opt("usableKwh")); add("bankWh", abs.opt("bankWh"))
        add("reserveLowPct", abs.opt("reserveLowPct")); add("requiredReservePct", plan.requiredReservePct); add("season", f.getString("season"))
        add("familiarity", a?.familiarity?.name); add("similarCases", a?.matches?.size ?: 0); add("demandCorrection", ctx.demandCorrection.coerceIn(1.0, 1.5))
        if (ratios.isNotEmpty()) add("meanRatioActualOverPlanned", ratios.average())
        add("badOutcomes", recent.count { it.reserveConservative == false })
        add("alternatives", JSONArray(plan.outcomes.map { JSONObject().put("strategy", it.strategy.name).put("feasible", it.feasible)
            .put("dawnLowPct", it.dawnLowPct ?: JSONObject.NULL).put("gridKwhHigh", it.gridKwhHigh ?: JSONObject.NULL) }))
        return out
    }

    /** Runs synchronously on the experience worker. Returns what happened, for logs and tests. */
    fun consider(db: HistoryDatabase, ctx: PlanningContext, plan: IntelligencePlan, installation: String, batteryEpoch: String?, now: Long,
                 days: () -> List<ReplayDay>?, bankWh: Double, policy: Policy): String {
        if (!AiRepository.optedIn) return "off"
        val a = ExperienceRecall.assessment
        val recent = ExperienceRecall.pastCases(installation, 14)
        val newBattery = db.experience().activeProfile("battery")?.let { now - it.startedAt < 7 * 86_400_000L && it.predecessor != null } ?: false
        val month0 = java.time.Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).monthValue
        val sig = signals(recent, runCatching { BatteryLifetimeRepository.trend(db, installation) }.getOrNull(), ExperienceModel.season(month0))
        val t = trigger(a, recent.firstOrNull()?.reserveConservative == false, newBattery, ExperienceModel.confidence(plan), sig) ?: return "no-trigger"
        val day = MeterAccounting.date(now).toString()
        val requestKey = "$installation|$t|$day"
        if (db.experience().consultation(requestKey) != null) return "already-today"
        val month = java.time.Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).monthValue
        val body = JSONObject().put("trigger", t).put("evidence", evidence(ctx, plan, a, month, recent))
        // Recorded before it is sent: an interruption leaves a PENDING row, never a silent repeat.
        db.experience().insertConsultation(AiConsultation(requestKey = requestKey, installation = installation, trigger = t, schemaVersion = 1, evidence = body.toString(),
            provider = null, model = null, response = null, validation = "PENDING", validationReason = "", costMicroUsd = null, createdAt = now, answeredAt = null))
        val row = db.experience().consultation(requestKey)!!
        val (status, payload) = transport(body) ?: ("unreachable" to null)
        val c = payload?.optJSONObject("consultation")
        val reply = c?.optJSONObject("response")?.let { ConsultCodec.parse(it) }
        if (reply == null) {
            db.experience().updateConsultation(row.copy(validation = if (status == "ok" || status == "cached") "REJECTED" else "UNAVAILABLE",
                validationReason = if (status == "ok" || status == "cached") "Reply did not pass validation on the phone." else AiCodec.reason(status), answeredAt = now))
            return status
        }
        val cc = c!!
        val h = reply.hypothesis
        val verdict: String; val reason: String
        when {
            h == null -> { verdict = "ACCEPTED_AS_HYPOTHESIS"; reason = "Interpretation kept; no planning change proposed." }
            KnowledgeRepository.knownMistake(db, h, batteryEpoch) -> { verdict = "REJECTED"; reason = "The same proposal was tried before and contradicted." }
            else -> {
                val k = KnowledgeRepository.addRevision(db, h, KnowledgeStatus.AI_SUGGESTION, "AI",
                    JSONObject().put("consultation", requestKey).put("provider", cc.optString("provider")).put("model", cc.optString("model")).put("trigger", t),
                    installation, batteryEpoch, reply.principles.firstOrNull()?.first ?: reply.interpretation, now)
                val st = KnowledgeRepository.simulateAndPromote(db, k, h, days(), bankWh, policy, now)
                verdict = if (st == KnowledgeStatus.REJECTED) "REJECTED" else "ACCEPTED_AS_HYPOTHESIS"
                reason = "Simulation: " + st.name
            }
        }
        db.experience().updateConsultation(row.copy(provider = cc.optString("provider").ifEmpty { null }, model = cc.optString("model").ifEmpty { null },
            response = cc.optJSONObject("response")?.toString(), validation = verdict, validationReason = reason,
            costMicroUsd = cc.optLong("costMicroUsd", -1).takeIf { it >= 0 }, answeredAt = now))
        return verdict
    }
}
