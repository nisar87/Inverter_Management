package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.HistoryDatabase

/**
 * LAI-FINAL-01 / LAI-FINAL-03: the intelligence's work through the day, on the controller, on the experience worker.
 *
 *  - morning: while the battery is recovering after an outage and no recovery principle is validated, ask how to plan for it;
 *  - midday: when measured harvest has been clearly below the issued low forecast on most recent days (equipment performance),
 *    ask for an interpretation and, possibly, a solar-reliance principle to test;
 *  - afternoon: when replay of recent nights shows the plan needlessly cautious on many nights with none unsafe (an improvement
 *    opportunity), ask whether a validated way to be less cautious exists — the local replay must still confirm it;
 *  - once a day: drift — knowledge whose recent nights clearly contradict it is taken out of use, re-tested, and asked about.
 *
 * Each check runs at most once per period per day, needs enough finished days to mean something, and records every consultation
 * before it is sent. AI is optional: without it the checks still reassess knowledge locally.
 */
object DaytimeIntelligence {
    fun period(now: Long): String = when (java.time.Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).hour) {
        in 5..10 -> "morning"; in 11..14 -> "midday"; in 15..18 -> "evening"; else -> "night" }

    private fun once(tag: String, now: Long): Boolean {
        val key = "daytime_${tag}_day"; val day = MeterAccounting.date(now).toString()
        if (Store.s(key, "") == day) return false
        Store.quiet(key, day); return true
    }

    fun run(db: HistoryDatabase, ctx: PlanningContext, installation: String, now: Long, ev: () -> ValidationEvidence, valid: () -> Boolean): List<String> {
        val done = ArrayList<String>()
        val hour = java.time.Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).hour.toDouble()
        val season = ExperienceModel.season(java.time.Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).monthValue)
        val epochs = EquipmentProfiles.epochs()
        fun ask(trigger: String, e: JSONObject) {
            if (!valid()) return
            if (DeviceLinkRepository.member) done += trigger + ":" + AiConsultant.consult(db, trigger, e.put("period", period(now)).put("hourOfDay", hour).put("season", season),
                installation, now, ev(), valid)
        }
        // LAI-FINAL-03: each battery bank's ledger (throughput, full-charge days, exposure, measured nights, maintenance), once a day.
        if (once("ledger", now)) runCatching { BatteryLifetimeRepository.refreshLedgers(db, now) }
        // Drift, once a day, at any hour: reassessed locally whether or not AI is available.
        if (once("drift", now)) {
            val drifted = KnowledgeRepository.reassessDrift(db, epochs, installation, ev(), now)
            if (drifted.isNotEmpty()) {
                ExperienceRecall.invalidate()
                done += "drift:" + drifted.joinToString(",") { it.name }
                ask("KNOWLEDGE_DRIFT", JSONObject().put("recentContradictions", drifted.size.toDouble()).put("recentUses", KnowledgeDrift.RECENT.toDouble())
                    .put("reserveLowPct", ctx.reserveLowPct ?: 0.0).put("nightHighKwh", ctx.nightHighKwh ?: 0.0))
            }
        }
        when (period(now)) {
            "morning" -> if (ctx.recovery?.active == true && ExperienceRecall.principles[PrincipleKind.CHARGE_RECOVERY] == null && once("recovery", now))
                ask("RECOVERY", JSONObject().put("recoveryActive", true).put("reserveLowPct", ctx.reserveLowPct ?: 0.0)
                    .put("uncertaintyPct", ctx.reserveUncertaintyPct ?: 0.0).put("nominalKwh", (ctx.bankWh ?: 0.0) / 1000.0))
            "midday" -> {
                val short = DaytimeSignals.solarShortfall(ev().forecasts)
                if (short != null && once("solar", now))
                    ask("EQUIPMENT_PERFORMANCE", JSONObject().put("forecastLowKwh", short.meanLow).put("actualHarvestKwh", short.meanActual)
                        .put("harvestOverForecast", short.ratio).put("shortfallDays", short.shortfall.toDouble()).put("judgedDays", short.judged.toDouble()))
            }
            "evening" -> {
                val e = ev()
                val days = e.days
                val chance = if (days == null) null else DaytimeSignals.opportunity(PlanReplay.run(days.takeLast(28 + PlanReplay.MIN_HISTORY_NIGHTS), e.bankWh, e.policy,
                    ExperienceRecall.plannerCorrection(), ExperienceRecall.plannerAdjustments()))
                if (chance != null && once("opportunity", now))
                    ask("IMPROVEMENT_OPPORTUNITY", JSONObject().put("tooCautiousShare", chance.share).put("unsafeNights", chance.unsafe.toDouble())
                        .put("judgedDays", chance.evaluated.toDouble()).put("nightHighKwh", ctx.nightHighKwh ?: 0.0).put("reserveLowPct", ctx.reserveLowPct ?: 0.0))
            }
        }
        return done
    }
}
