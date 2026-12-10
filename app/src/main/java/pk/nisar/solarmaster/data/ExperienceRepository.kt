package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.*

/**
 * LAI-01: writes and completes permanent experience episodes in Room. Only a phone that may decide writes (see
 * [PlanOutcomeRepository.binding]); a secondary phone never produces competing records. All database work runs on one worker thread.
 */
object ExperienceRepository {
    @Volatile internal var database: () -> HistoryDatabase? = { History.meterDatabase() }
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    fun run(f: () -> Unit) { worker.execute { runCatching(f) } }

    fun key(installation: String, kind: String, startMinute: Long) = "$installation|$kind|$startMinute"

    fun equipmentJson(): String = JSONObject().put("inverter", EquipmentIdentity.current(EquipmentIdentity.INVERTER) ?: JSONObject.NULL)
        .put("battery", EquipmentProfiles.batteryEpoch() ?: JSONObject.NULL).put("breaker", EquipmentIdentity.current(EquipmentIdentity.BREAKER) ?: JSONObject.NULL).toString()

    /** The night-plan episode, written once per night (repeat writes of the same key are ignored). Synchronous; call on the worker. */
    fun recordNightPlan(db: HistoryDatabase, ctx: PlanningContext, plan: IntelligencePlan, nightFrom: Long, nightTo: Long, b: PlanBinding, now: Long): ExperienceEpisode {
        val month = java.time.Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).monthValue
        val e = ExperienceEpisode(episodeKey = key(b.installation, "NIGHT_PLAN", nightFrom), installation = b.installation, kind = "NIGHT_PLAN",
            startedAt = nightFrom * 60_000L, endedAt = nightTo * 60_000L, equipment = equipmentJson(), engineVersion = ExperienceModel.ENGINE_VERSION,
            policyVersion = ExperienceModel.POLICY_VERSION, situation = ExperienceModel.situation(ctx).toString(), features = ExperienceModel.features(ctx, month).toString(),
            strategies = ExperienceModel.strategies(plan).toString(), chosen = plan.chosen?.name, confidence = ExperienceModel.confidence(plan).name,
            consultationKey = null, knowledgeUsed = JSONObject().put("familiarity", ExperienceRecall.assessment?.familiarity?.name ?: "UNASSESSED")
                .put("cases", org.json.JSONArray(ExperienceRecall.assessment?.knowledgeUsed.orEmpty())).put("reasons", org.json.JSONArray(ExperienceRecall.assessment?.reasons.orEmpty()))
                .put("hypothesisRevision", ExperienceRecall.hypothesis?.first ?: JSONObject.NULL).toString(), decisionStatus = DecisionStatus.SIMULATED.name, authority = b.authority,
            outcome = null, outcomeStatus = "PENDING", objectiveMet = null, permanent = true, createdAt = now, updatedAt = now)
        db.experience().insertEpisode(e)
        return db.experience().episode(e.episodeKey)!!
    }

    /** Completes an episode with what was observed. A simulated episode never gets objectiveMet: nothing was carried out. */
    fun complete(db: HistoryDatabase, e: ExperienceEpisode, o: PlanOutcomeRecord?, now: Long) {
        val updated = if (o == null) e.copy(outcomeStatus = "EXPIRED", updatedAt = now)
            else e.copy(outcome = ExperienceModel.outcome(o).toString(), outcomeStatus = ExperienceModel.outcomeStatus(o),
                objectiveMet = if (o.strategyExecuted) o.reserveConservative else null, updatedAt = now)
        db.experience().updateEpisode(updated)
        // LAI-12: a night that used a planning hypothesis supports or contradicts it by whether demand stayed inside the planned band.
        val rev = runCatching { JSONObject(e.knowledgeUsed).let { if (it.isNull("hypothesisRevision")) null else it.getInt("hypothesisRevision") } }.getOrNull()
        if (rev != null && o?.demandWithinBand != null) KnowledgeRepository.recordOutcome(db, rev, o.demandWithinBand, now)
    }
}

/** LAI-01 / LAI-05: the equipment identity model. Profiles exist for each kind in force; retired ones keep their history. */
object EquipmentProfiles {
    /** The battery bank's epoch: a stable id for the current bank configuration (changes when the owner records a different bank). */
    fun batteryEpoch(): String? {
        if (!Store.ready) return null
        val sig = Store.s("sp_battery_sig", "").ifEmpty { return null }
        return java.security.MessageDigest.getInstance("SHA-256").digest(("battery|" + sig + "|" + Store.s("sp_battery_epoch", "")).toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }
    }

    /** Makes sure the current inverter and battery have profiles; a changed identity retires the old profile, never deletes it. */
    fun ensure(db: HistoryDatabase, installation: String, now: Long) {
        val p = SystemProfile.current()
        fun upsert(kind: String, epoch: String?, specs: JSONObject) {
            epoch ?: return
            val dao = db.experience()
            val active = dao.activeProfile(kind)
            if (active?.epochId == epoch) return
            db.runInTransaction(Runnable {
                active?.let { dao.updateProfile(it.copy(retiredAt = now, updatedAt = now)) }
                if (dao.profiles(kind).none { it.epochId == epoch })
                    dao.insertProfile(EquipmentProfile(epoch, kind, installation, now, null, active?.epochId, specs.toString(), "OWNER_ENTERED", "{}", now))
            })
        }
        upsert("inverter", EquipmentIdentity.current(EquipmentIdentity.INVERTER), JSONObject().put("ratedW", p.ratedW).put("pvMaxW", p.pvMaxW).put("maxChargeA", p.maxChgA))
        upsert("battery", batteryEpoch(), JSONObject().put("chemistry", p.battType).put("cellVolts", p.battV).put("series", p.series).put("capacityAh", p.capAh)
            .put("nominalWh", p.bankWh).put("installed", p.installed).put("makerMaxChargeA", p.makerMaxChgA))
    }
}
