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

    /** LAI-FINAL-03: what happened around a night, kept with its episode after the raw readings expire. Pure apart from reads. */
    internal fun evidence(db: pk.nisar.solarmaster.data.db.HistoryDatabase, nightFrom: Long, situation: JSONObject): JSONObject {
        val zone = MeterAccounting.zone
        val date = java.time.Instant.ofEpochSecond(nightFrom * 60).atZone(zone).toLocalDate()
        val harvest = Store.days[date.toString()]?.pv?.takeIf { it.isFinite() && it >= 0 }
        val forecast = runCatching { ForecastAuditRepository.issued().firstOrNull { it.date == date } }.getOrNull()
        // Grid outages in the 24 hours before the night: transitions to open and minutes open, from breaker readings.
        val rows = runCatching { db.breaker().since((nightFrom - 1440) * 60).filter { it.epochSec < nightFrom * 60 }.sortedBy { it.epochSec } }.getOrDefault(emptyList())
        var outages = 0; var openMin = 0L; var prev: pk.nisar.solarmaster.data.db.BreakerRow? = null
        for (r in rows) { if (prev?.closed == true && r.closed == false) outages++; if (prev?.closed == false) openMin += (r.epochSec - prev.epochSec) / 60; prev = r }
        val p = SystemProfile.current()
        val adjust = situation.optJSONObject("adjust")
        val low = if (situation.isNull("harvestLowKwh")) null else situation.optDouble("harvestLowKwh").takeIf { it.isFinite() }
        return JSONObject().put("harvestDayKwh", harvest ?: JSONObject.NULL)
            .put("forecastLowDayKwh", forecast?.lowKwh ?: JSONObject.NULL)
            .put("forecastErrorKwh", if (harvest != null && forecast?.lowKwh != null) harvest - forecast.lowKwh else JSONObject.NULL)
            .put("outages24h", if (rows.isEmpty()) JSONObject.NULL else outages).put("outageMinutes24h", if (rows.isEmpty()) JSONObject.NULL else openMin)
            .put("harvestCountedKwh", low?.let { it * (adjust?.optDouble("harvestFactor", 1.0) ?: 1.0) } ?: JSONObject.NULL)
            .put("settings", JSONObject().put("reservePct", p.reservePct).put("bankWh", p.bankWh).put("chemistry", p.battType)
                .put("maxChargeA", p.maxChgA).put("cutoffMinV", p.cutoffMinV).put("makerMaxChargeA", p.makerMaxChgA))
    }

    /**
     * LAI-FINAL-03: the following day's measured harvest is added to a completed night once that day has ended, and only then is
     * a solar principle the plan used judged: did the day bring at least the solar the plan counted on?
     */
    private fun enrichNextDay(db: pk.nisar.solarmaster.data.db.HistoryDatabase, installation: String, now: Long) {
        val today = MeterAccounting.date(now)
        for (e in db.experience().recent("NIGHT_PLAN", installation, 5)) {
            val o = e.outcome?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
            val ev = o.optJSONObject("evidence") ?: continue
            if (ev.has("harvestNextDayKwh")) continue
            val next = java.time.Instant.ofEpochMilli(e.endedAt ?: continue).atZone(MeterAccounting.zone).toLocalDate()
            if (!next.isBefore(today)) continue
            val got = Store.days[next.toString()]?.pv?.takeIf { it.isFinite() && it >= 0 }
            ev.put("harvestNextDayKwh", got ?: JSONObject.NULL)
            val updated = e.copy(outcome = o.put("evidence", ev).toString(), updatedAt = now)
            db.experience().updateEpisode(updated)
            PrincipleOutcomes.usedRevision(PrincipleKind.SOLAR_RELIANCE, updated)?.let { rev ->
                PrincipleOutcomes.supported(PrincipleKind.SOLAR_RELIANCE, rev, updated)?.let { KnowledgeRepository.recordOutcome(db, PrincipleKind.SOLAR_RELIANCE, rev, it, now,updated.installation) } }
        }
    }

    fun tick(now: Long, plan: IntelligencePlan?, reserveLowPct: Double?) {
        val night = BatteryRepository.state.value.nightPlan?.demand
        val campaign=DeviceLinkRepository.currentAiStatus()?.intensive
        val activeCampaign=campaign?.slot(now)!=null
        if(night==null && !activeCampaign)return
        val current = binding() ?: return
        // LAI-FINAL-06: authority, installation and equipment as they are now; every commit below checks they still are.
        val token = AsyncAuthority.capture() ?: return
        val ctx = lastContext
        ExperienceRepository.run {
            val db = ExperienceRepository.database() ?: return@run
            fun still() = AsyncAuthority.still(token)
            if (!still()) return@run
            val changes = EquipmentProfiles.ensure(db, current.installation, now)
            val validationEvidence by lazy { ValidationEvidence(runCatching { PlanReplayRepository.days(now, 60) }.getOrNull(), SystemProfile.current().bankWh,
                Policy(pvMinV = SystemProfile.current().pvMinV, reservePct = SystemProfile.current().reservePct), runCatching { ForecastAuditRepository.lowVersusMeasured(MeterAccounting.date(now)) }.getOrDefault(emptyList())) }
            val evidenceFor = { validationEvidence }
            // Independently qualified server events are considered before routine or daily paid requests.
            if(activeCampaign&&campaign!=null&&still())campaign.eventOpportunity?.takeIf{it.fresh(now)&&AiConsultant.eventOpportunity(campaign,current.installation,now)?.let{key->AiConsultant.nextIntensiveAttempt(db,key,now)!=null}==true}?.let{event->
                runCatching{AiConsultant.consult(db,"CAMPAIGN_EVENT",JSONObject(),current.installation,now,evidenceFor(),::still,
                    expectedCampaign=campaign.campaignId,eventKey=event.key)}
            }
            // LAI-FINAL-02: knowledge of replaced equipment carried over by the transfer rules; what is missing is asked about.
            for (c in changes.filter { it.kind == "battery" || it.kind == "array" }) {
                if (!still()) return@run
                val missing = KnowledgeRepository.transfer(db, c.asTransfer(), c.oldEpoch, c.newEpoch, current.installation, evidenceFor(), now)
                ExperienceRecall.invalidate()
                if (missing.isNotEmpty() && DeviceLinkRepository.member) runCatching {
                    AiConsultant.consult(db, "MISSING_KNOWLEDGE", JSONObject().put("equipmentChanged", c.kind).put("period", DaytimeIntelligence.period(now))
                        .put("nominalKwh", c.newSpecs.optDouble("nominalWh", 0.0) / 1000.0).put("judgedDays", missing.size.toDouble())
                        .put("hourOfDay", java.time.Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).hour.toDouble())
                        .put("reserveLowPct", reserveLowPct ?: 0.0), current.installation, now, evidenceFor(), ::still)
                }
            }
            val nowMin = now / 60_000L
            // Complete every pending episode whose night has ended (within three hours of dawn; later ones expire unscored).
            for (e in db.experience().pending(now, 20).filter { it.kind == "NIGHT_PLAN" && it.installation == current.installation }) {
                if (!still()) return@run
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
                // LAI-06: the bank's own measured behaviour through the same night, kept permanently and linked to the episode.
                val battery = runCatching { BatteryLifetimeRepository.record(db, current.installation, rec.nightFrom, rec.nightTo, now) }.getOrNull()
                // A binding that no longer matches (other installation, inverter or authority) is not scored: the episode expires.
                ExperienceRepository.complete(db, e, PlanOutcomes.evaluate(rec, current, PlanOutcomes.gridDuring(breaker, rec.nightFrom, rec.nightTo), actualKwh, reserveLowPct), now,
                    runCatching { evidence(db, rec.nightFrom, JSONObject(e.situation)) }.getOrNull(), battery?.json())
            }
            if (!still()) return@run
            runCatching { enrichNextDay(db, current.installation, now) }
            // One prediction per night, made within the hour before the night begins.
            if (night!=null && plan?.chosen != null && ctx != null && nowMin in (night.fromMinute - 60)..night.fromMinute) {
                if (!still()) return@run
                ExperienceRepository.recordNightPlan(db, ctx, plan, night.fromMinute, night.toMinute, current, now)
                // LAI-03: when the situation calls for it, ask for outside help (controller with AI turned on only; once per trigger per day).
                if (DeviceLinkRepository.member && !activeCampaign) runCatching {
                    val profile = SystemProfile.current()
                    AiConsultant.consider(db, ctx, plan, current.installation, EquipmentProfiles.batteryEpoch(), now,
                        { runCatching { PlanReplayRepository.days(now, 60) }.getOrNull() }, profile.bankWh, Policy(pvMinV = profile.pvMinV, reservePct = profile.reservePct), ::still)
                }
            }
            // After independently qualified events, prioritize the completed-day review
            // ahead of ordinary paid opportunities. A local preflight avoids expensive
            // replay work after an attempt is terminal or still in its retry cooldown.
            if(activeCampaign&&campaign!=null&&still()&&AiConsultant.reviewOpportunity(campaign,current.installation,now)
                ?.let{AiConsultant.nextIntensiveAttempt(db,it,now)!=null}==true)runCatching{
                AiConsultant.consult(db,"CAMPAIGN_DAILY_REVIEW",JSONObject(),current.installation,now,evidenceFor(),::still,
                    expectedCampaign=campaign.campaignId)
            }
            // Existing local drift checks and ordinary daytime opportunities are preserved.
            if (ctx != null && still()) runCatching { DaytimeIntelligence.run(db, ctx, current.installation, now, evidenceFor, ::still) }
            // Intensive discovery uses the same worker and validation pipeline, including before night forecasts exist.
            // The server owns actual cadence and measured observation qualification.
            if(activeCampaign && ctx!=null && plan!=null && still() && System.currentTimeMillis()-ctx.atMs in 0..120_000L) runCatching {
                val profile=SystemProfile.current()
                AiConsultant.consider(db,ctx,plan,current.installation,EquipmentProfiles.batteryEpoch(),now,
                    { runCatching { PlanReplayRepository.days(now,60) }.getOrNull() },profile.bankWh,Policy(pvMinV=profile.pvMinV,reservePct=profile.reservePct),::still,
                    expectedCampaign=campaign?.campaignId)
            }

        }
    }
}
