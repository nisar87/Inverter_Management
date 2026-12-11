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
        // Explicitly estimated planning context, separate from server-derived observed samples.
        add("planningNightTypicalKwh",ctx.nightTypicalKwh);add("planningNightHours",ctx.nightHours)
        add("planningForecastLowKwh",ctx.harvestLowKwh);add("planningForecastTypicalKwh",ctx.harvestKwh)
        add("planningRemainingHarvestKwh",ctx.harvestRemainingTodayKwh)
        add("planningMeterHeadroomKwh",ctx.activeMeter?.let{ctx.meterRemaining.getOrNull(it)}?.let{it/100.0})
        add("planningEffectiveBankKwh",ctx.effectiveBankWh?.let{it/1000.0});add("planningEssentialLoadW",ctx.essentialLoadW)
        add("recoveryActive",ctx.recovery?.active)
        add("alternatives", JSONArray(plan.outcomes.map { JSONObject().put("strategy", it.strategy.name).put("feasible", it.feasible)
            .put("dawnLowPct", it.dawnLowPct ?: JSONObject.NULL).put("gridKwhHigh", it.gridKwhHigh ?: JSONObject.NULL) }))
        return out
    }

    internal fun nextIntensiveAttempt(db:HistoryDatabase,base:String,now:Long):String? =
        IntensiveRetry.nextKey(base,now){key->db.experience().consultation(key)?.let{IntensiveRetry.Attempt(it.validation,it.answeredAt)}}

    internal fun reviewOpportunity(campaign:IntensiveStatus,installation:String,now:Long):String? =
        campaign.slot(now)?.let{it/48}?.takeIf{it>=1}?.let{installation+"|il-daily|"+campaign.campaignId+"|"+it}

    internal fun eventOpportunity(campaign:IntensiveStatus,installation:String,now:Long):String? =
        campaign.eventOpportunity?.takeIf{campaign.slot(now)!=null&&it.fresh(now)}?.let{
            installation+"|il-event|"+campaign.campaignId+"|"+it.key
        }

    /** Runs synchronously on the experience worker. Returns what happened, for logs and tests. */
    fun consider(db: HistoryDatabase, ctx: PlanningContext, plan: IntelligencePlan, installation: String, batteryEpoch: String?, now: Long,
                 days: () -> List<ReplayDay>?, bankWh: Double, policy: Policy, valid: () -> Boolean = { true }, expectedCampaign: String? = null): String {
        if (!AiRepository.optedIn) return "off"
        val a = ExperienceRecall.assessment
        val recent = ExperienceRecall.pastCases(installation, 14)
        val newBattery = EquipmentProfiles.active(db,"battery",installation,batteryEpoch)?.let { now - it.startedAt in 0 until 7 * 86_400_000L && it.predecessor != null } ?: false
        val month0 = java.time.Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).monthValue
        val sig = signals(recent, runCatching { BatteryLifetimeRepository.trend(db, installation) }.getOrNull(), ExperienceModel.season(month0))
        val campaign=DeviceLinkRepository.currentAiStatus()?.intensive
        val active=campaign?.slot(now)!=null
        if(expectedCampaign!=null && (!active || campaign?.campaignId!=expectedCampaign))return "campaign_changed"
        if(active && campaign?.attemptKey(installation,now)?.let { nextIntensiveAttempt(db,it,now)==null }==true)return "already-slot"
        val t = trigger(a, recent.firstOrNull()?.reserveConservative == false, newBattery, ExperienceModel.confidence(plan), sig)
            ?: if(active) "CAMPAIGN_DISCOVERY" else return "no-trigger"
        val month = java.time.Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).monthValue
        return consult(db, t, evidence(ctx, plan, a, month, recent).put("period", if(active) DaytimeIntelligence.period(now) else "evening"), installation, now,
            ValidationEvidence(runCatching { days() }.getOrNull(), bankWh, policy, runCatching { ForecastAuditRepository.lowVersusMeasured(MeterAccounting.date(now)) }.getOrDefault(emptyList())),
            valid, runCatching { EquipmentProfiles.epochs() }.getOrDefault(emptyMap()) + ("battery" to batteryEpoch), expectedCampaign)
    }

    /** Provider-independent handoff from durable validation, not a possibly stale recall cache.
     * Installation and equipment epochs must match. Only bounded parameters leave the phone;
     * rejected/held hypotheses, provenance, equipment IDs and historical replies stay private.
     */
    fun currentPrinciples(db:HistoryDatabase?=ExperienceRepository.database(),
        installation:String=DeviceLinkRepository.installationScope(),
        epochs:Map<String,String?> = EquipmentProfiles.epochs()):JSONArray =
        JSONArray(db?.let{KnowledgeRepository.activeAll(it,epochs,installation)}.orEmpty().values.map{(_,p)->
            JSONObject().put("principle",p.kind.name).put("values",p.json())
        })

    /**
     * One consultation (LAI-03, LAI-FINAL-01), at any time of day. Recorded before it is sent; at most one per trigger per day; the
     * same evidence is answered once for all phones by the server. Every proposed principle becomes an AI_SUGGESTION revision
     * bound to the equipment it depends on, and is then tested by the local optimiser with that kind's own deterministic test
     * ([KnowledgeRepository.evaluate]); nothing else in the reply is used. Authority, installation and equipment are checked again
     * ([valid]) before the request is sent and before any result is committed: work begun under a previous controller or for other
     * equipment neither spends the allowance nor writes knowledge.
     */
    fun consult(db: HistoryDatabase, t: String, evidence: JSONObject, installation: String, now: Long, ev: ValidationEvidence, valid: () -> Boolean = { true },
                epochs: Map<String, String?> = EquipmentProfiles.epochs(), expectedCampaign: String? = null, eventKey:String?=null): String {
        if (!AiRepository.optedIn) return "off"
        if (!valid()) return "not-controller"
        // Real linked work must have recently confirmed server permission. A local slot never grants spending.
        val linked=DeviceLinkRepository.member
        val statusAtStart=if(linked) DeviceLinkRepository.currentAiStatus() ?: return "status-unavailable" else null
        val campaign=statusAtStart?.intensive
        val slot=campaign?.slot(now)
        if(expectedCampaign!=null && (slot==null || campaign?.campaignId!=expectedCampaign))return "campaign_changed"
        if(linked && slot==null && (statusAtStart?.enabled!=true || campaign?.normalAllowed==false)) return "campaign-inactive"
        val day=MeterAccounting.date(now).toString()
        val reviewDay=if(t=="CAMPAIGN_DAILY_REVIEW") slot?.let{(it/48).toInt()} else null
        if(t=="CAMPAIGN_DAILY_REVIEW" && (reviewDay==null||reviewDay<1))return "invalid_review_day"
        val event=if(t=="CAMPAIGN_EVENT")campaign?.eventOpportunity?.takeIf{slot!=null&&it.key==eventKey&&it.fresh(now)} else null
        if(t=="CAMPAIGN_EVENT"&&event==null)return "event_not_qualified"
        val baseKey=if(event!=null) installation+"|il-event|"+campaign!!.campaignId+"|"+event.key
            else if(reviewDay!=null) installation+"|il-daily|"+campaign!!.campaignId+"|"+reviewDay
            else if(slot!=null) campaign!!.attemptKey(installation,now)!! else "$installation|$t|$day"
        val requestKey=if(slot!=null)nextIntensiveAttempt(db,baseKey,now) ?:return "already-slot" else baseKey
        if(db.experience().consultation(requestKey)!=null)return if(slot!=null) "already-slot" else "already-today"
        val body=JSONObject().put("schema", ConsultCodec.SCHEMA2).put("trigger",t).put("evidence",evidence.put("currentPrinciples",currentPrinciples(db,installation,epochs)))
        if(linked)body.put("providerMode",if(slot!=null) "intensive" else "normal")
        if(slot!=null)body.put("campaignId",campaign!!.campaignId)
        if(reviewDay!=null)body.put("reviewDay",reviewDay)
        if(event!=null)body.put("eventKey",event.key)
        // Recorded before it is sent: an interruption leaves a PENDING row, never a silent repeat.
        val inserted=db.experience().insertConsultation(AiConsultation(requestKey = requestKey, installation = installation, trigger = t, schemaVersion = 2, evidence = body.toString(),
            provider = null, model = null, response = null, validation = "PENDING", validationReason = "", costMicroUsd = null, createdAt = now, answeredAt = null))
        if(inserted==-1L)return if(slot!=null) "already-slot" else "already-today"
        val row = db.experience().consultation(requestKey)!!
        if (!valid()) { db.experience().updateConsultation(row.copy(validation = "UNAVAILABLE", validationReason = "Authority changed before it was sent; not sent.", answeredAt = now)); return "not-controller" }
        val (status, payload) = transport(body) ?: ("unreachable" to null)
        // A PENDING row may already have synchronized before the answer. Give its terminal revision
        // a strictly newer timestamp even when the fake/real response arrives in the same millisecond.
        val answeredAt=maxOf(now+1,System.currentTimeMillis())
        val c=payload?.optJSONObject("consultation")
        val receipt=if(slot!=null) payload?.optString("key")?.takeIf { it.matches(Regex("il:[a-f0-9]{56}")) } else null
        val matchingNormal=slot!=null || campaign?.normalAllowed!=true || c?.optString("provider")=="openai"
        val matchingCampaign=matchingNormal && (slot==null || (receipt!=null && c!=null && c.optString("provider")=="anthropic" &&
            c.optString("campaignId")==campaign?.campaignId && c.optString("model")==campaign?.model && !c.has("validationHold") &&
            (reviewDay==null||c.optInt("reviewDay",-1)==reviewDay) &&
            (event==null||(receipt==event.key&&c.optString("eventType")==event.type&&c.optLong("eventAt")==event.atMs))))
        val reply=if(status in setOf("ok","cached") && matchingCampaign) c?.optJSONObject("response")?.let { ConsultCodec.parse(it, ConsultCodec.SCHEMA2) } else null
        if (reply == null) {
            val deferred=slot!=null&&IntensiveRetry.safe(status,payload)
            if(deferred){
                db.experience().updateConsultation(row.copy(validation="DEFERRED",validationReason="Server refused before reservation or dispatch: "+status,answeredAt=answeredAt))
                return status
            }
            Diag.warn(DiagCat.AI, "consult.unanswered", ctx = mapOf("status" to status, "validated" to false))
            db.experience().updateConsultation(row.copy(validation = if (status == "ok" || status == "cached") "REJECTED" else "UNAVAILABLE",
                validationReason = if (status == "ok" || status == "cached") "Reply did not pass validation on the phone." else AiCodec.reason(status), answeredAt=answeredAt))
            return status
        }
        val cc = c!!
        // A reply that arrives after this phone lost authority or the equipment changed is kept as a record, never learned from.
        if (!valid()) {
            db.experience().updateConsultation(row.copy(provider = cc.optString("provider").ifEmpty { null }, model = cc.optString("model").ifEmpty { null },
                response = cc.optJSONObject("response")?.toString(), validation = "REJECTED", validationReason = "Authority or equipment changed while it was being answered: not used. It was already sent, so the provider may have charged for it; the cost is recorded.",
                costMicroUsd = cc.optLong("costMicroUsd", -1).takeIf { it >= 0 }, answeredAt=answeredAt))
            return "not-controller"
        }
        // Stable receipt key is shared across slots and phones. Keep the original attempt for audit;
        // only the canonical receipt records billed cost. A recovered cache entry is held for reconciliation.
        val receiptKey=receipt?.let { installation+"|il-receipt|"+campaign!!.campaignId+"|"+it }
        val receiptEvidence=if(receiptKey==null) row.evidence else JSONObject(row.evidence)
            .put("serverEvidence",cc.optJSONObject("evidence") ?: JSONObject.NULL).put("receipt",receipt)
            .put("phase",cc.optString("phase")).put("costEstimated",cc.optBoolean("costEstimated")).toString()
        var verdict="REJECTED"
        db.runInTransaction(Runnable {
        if(!valid()) {
            db.experience().updateConsultation(row.copy(validation="REJECTED",validationReason="Authority changed before knowledge commit.",answeredAt=answeredAt))
            verdict="not-controller";return@Runnable
        }
        if(receiptKey!=null && db.experience().consultation(receiptKey)!=null) {
            db.experience().updateConsultation(row.copy(validation="DUPLICATE_RECEIPT",validationReason="This paid response has already been recorded.",answeredAt=answeredAt))
            verdict="cached";return@Runnable
        }
        if(receiptKey!=null && status=="cached") {
            check(db.experience().insertConsultation(row.copy(id=0,requestKey=receiptKey,evidence=receiptEvidence,provider=cc.optString("provider"),model=cc.optString("model"),
                response=cc.optJSONObject("response")?.toString(),validation="RECOVERED_REVIEW",validationReason="Recovered paid response; requires reconciliation before learning.",
                costMicroUsd=cc.optLong("costMicroUsd",-1).takeIf{it>=0},answeredAt=answeredAt))!=-1L)
            db.experience().updateConsultation(row.copy(validation="RECEIPT_RECORDED",validationReason="See recovered receipt.",answeredAt=answeredAt))
            verdict="cached";return@Runnable
        }
        val results = reply.proposals.map { p ->
            val epoch = p.kind.epochKind?.let { epochs[it] }
            when {
                p.kind.epochKind != null && epoch == null -> "${p.kind.name}: equipment not identified, not tested"
                KnowledgeRepository.knownMistake(db, p, epoch,installation) -> "${p.kind.name}: tried before and contradicted"
                KnowledgeRepository.active(db,p.kind,epochs,installation)?.second==p -> "${p.kind.name}: ALREADY_VALIDATED"
                else -> {
                    val k = KnowledgeRepository.addPrinciple(db, p, KnowledgeStatus.AI_SUGGESTION, "AI",
                        JSONObject().put("consultation", receiptKey ?: requestKey).put("provider", cc.optString("provider")).put("model", cc.optString("model")).put("trigger", t)
                            .apply { if(receiptKey!=null) put("campaignId", campaign?.campaignId).put("phase",cc.optString("phase")).put("receipt",receipt) },
                        installation, epoch, reply.principles.firstOrNull()?.first ?: reply.interpretation, now)
                    "${p.kind.name}: " + KnowledgeRepository.evaluate(db, k, p, ev, now).name
                }
            }
        }
        val accepted = results.any { it.endsWith(KnowledgeStatus.SIMULATION_TESTED.name) || it.endsWith(KnowledgeStatus.HYPOTHESIS.name) || it.endsWith("ALREADY_VALIDATED") }
        verdict = if (reply.proposals.isEmpty() || accepted) "ACCEPTED_AS_HYPOTHESIS" else "REJECTED"
        val answered=row.copy(evidence=receiptEvidence,provider = cc.optString("provider").ifEmpty { null }, model = cc.optString("model").ifEmpty { null },
            response = cc.optJSONObject("response")?.toString(), validation = verdict,
            validationReason = if (results.isEmpty()) "Interpretation kept; no planning change proposed." else "Simulation: " + results.joinToString("; "),
            costMicroUsd = cc.optLong("costMicroUsd", -1).takeIf { it >= 0 }, answeredAt=answeredAt)
        if(receiptKey!=null){
            check(db.experience().insertConsultation(answered.copy(id=0,requestKey=receiptKey))!=-1L)
            db.experience().updateConsultation(row.copy(validation="RECEIPT_RECORDED",validationReason="See the recorded campaign receipt.",answeredAt=answeredAt))
        }else db.experience().updateConsultation(answered)
        })
        ExperienceRecall.invalidate()
        return verdict
    }
}
