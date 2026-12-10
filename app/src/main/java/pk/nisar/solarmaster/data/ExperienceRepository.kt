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
    /** LAI-05: share of the current bank's nominal energy the planner may use (1.0 for the original bank; provisional after a replacement). */
    @Volatile var usableShare: Double = 1.0; private set
    @Volatile var recalibration: Recalibration? = null; private set

    private fun spec(p: org.json.JSONObject) = BatterySpec(p.optString("chemistry"), p.optDouble("cellVolts") * p.optInt("series", 1), p.optDouble("capacityAh"),
        p.optDouble("makerMaxChargeA").takeIf { it.isFinite() && it > 0 }, p.optBoolean("ownerVerified", false))

    /**
     * LAI-05: recalibration after a battery replacement. The first bank keeps today's behaviour; a replacement gets provisional,
     * conservative parameters that its own comparable nights validate progressively. Synchronous; call on the experience worker.
     */
    fun recalibrate(db: HistoryDatabase, now: Long) {
        val dao = db.experience()
        val active = dao.activeProfile("battery") ?: run { usableShare = 1.0; recalibration = null; return }
        // LAI-06: a measurably declining backup on this bank makes planning more cautious, whatever its age.
        val trend = BatteryLifetimeRepository.trend(db, active.installation)?.planningFactor ?: 1.0
        val previous = active.predecessor?.let { pid -> dao.profiles("battery").firstOrNull { it.epochId == pid } }
        if (previous == null) { usableShare = trend; recalibration = null; return }
        val newSpec = spec(JSONObject(active.specs)); val r = EquipmentRecalibration.assess(spec(JSONObject(previous.specs)), newSpec)
        val nights = dao.recent("NIGHT_PLAN", active.installation, 200).filter { e -> e.startedAt >= active.startedAt &&
            runCatching { JSONObject(e.equipment).optString("battery") == active.epochId }.getOrDefault(false) }
            .mapNotNull { e -> e.outcome?.let { JSONObject(it) }?.takeIf { it.optBoolean("reserveComparable") && !it.isNull("reserveConservative") }?.getBoolean("reserveConservative") }
        val learned = runCatching { JSONObject(active.learned) }.getOrDefault(JSONObject())
        val (share, status) = EquipmentRecalibration.usableFraction(learned, newSpec, nights.count { it }, nights.count { !it }, r.chemistryChanged)
        learned.put("usableFraction", JSONObject().put("value", share).put("status", status).put("conservativeNights", nights.count { it })
            .put("contradictingNights", nights.count { !it }).put("updatedAt", now))
        if (learned.toString() != active.learned) dao.updateProfile(active.copy(learned = learned.toString(), updatedAt = now))
        usableShare = minOf(share, trend); recalibration = r
    }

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
            if (active?.epochId == epoch) {
                // Same equipment: a later owner verification or corrected specification updates it in place (history is the profiles list).
                if (active.specs != specs.toString()) dao.updateProfile(active.copy(specs = specs.toString(), specSource = if (specs.optBoolean("ownerVerified")) "OWNER_VERIFIED" else active.specSource, updatedAt = now))
                return
            }
            db.runInTransaction(Runnable {
                active?.let { dao.updateProfile(it.copy(retiredAt = now, updatedAt = now)) }
                if (dao.profiles(kind).none { it.epochId == epoch })
                    dao.insertProfile(EquipmentProfile(epoch, kind, installation, now, null, active?.epochId, specs.toString(), "OWNER_ENTERED", "{}", now))
            })
        }
        upsert("inverter", EquipmentIdentity.current(EquipmentIdentity.INVERTER), JSONObject().put("ratedW", p.ratedW).put("pvMaxW", p.pvMaxW).put("maxChargeA", p.maxChgA))
        upsert("battery", batteryEpoch(), JSONObject().put("chemistry", p.battType).put("cellVolts", p.battV).put("series", p.series).put("capacityAh", p.capAh)
            .put("nominalWh", p.bankWh).put("installed", p.installed).put("makerMaxChargeA", p.makerMaxChgA)
            .put("ownerVerified", !Store.b("sp_confirm_needed", false) && p.makerMaxChgA > 0))
        recalibrate(db, now)
    }
}

/** LAI-06: permanent per-bank night observations (experience episodes of kind BATTERY_NIGHT) and the backup trend they show. */
object BatteryLifetimeRepository {
    const val KIND = "BATTERY_NIGHT"

    /** Records the night [from]..[to] (epoch minutes) for the current bank from its own trusted readings. Idempotent. */
    fun record(db: HistoryDatabase, installation: String, from: Long, to: Long, now: Long): BatteryNight? {
        val epoch = EquipmentProfiles.batteryEpoch() ?: return null
        val p = SystemProfile.current()
        val month = java.time.Instant.ofEpochSecond(from * 60).atZone(MeterAccounting.zone).monthValue
        val rows = History.trusted(db, from, to)
        val night = BatteryLifetime.observe(rows.map { NightMinute(it.minute, it.battV, it.dischargeA, it.chargeA, it.loadW) }, from, to, epoch, p.battType, p.bankV,
            ExperienceModel.season(month)) ?: return null
        db.experience().insertEpisode(ExperienceEpisode(episodeKey = ExperienceRepository.key(installation, KIND, from), installation = installation, kind = KIND,
            startedAt = from * 60_000L, endedAt = to * 60_000L, equipment = ExperienceRepository.equipmentJson(), engineVersion = ExperienceModel.ENGINE_VERSION,
            policyVersion = ExperienceModel.POLICY_VERSION, situation = "{}", features = night.json().toString(), strategies = "[]", chosen = null, confidence = "MEASURED",
            consultationKey = null, knowledgeUsed = "{}", decisionStatus = "OBSERVATION", authority = "measurement", outcome = night.json().toString(),
            outcomeStatus = "OBSERVED", objectiveMet = null, permanent = true, createdAt = now, updatedAt = now))
        return night
    }

    fun nights(db: HistoryDatabase, installation: String, limit: Int = 400): List<BatteryNight> =
        db.experience().recent(KIND, installation, limit).mapNotNull { e -> runCatching { BatteryNight.of(JSONObject(e.features)) }.getOrNull() }

    /** The trend at the band with the most measured nights on the current bank. */
    fun trend(db: HistoryDatabase, installation: String): BatteryTrendReport? {
        val epoch = EquipmentProfiles.batteryEpoch() ?: return null
        val all = nights(db, installation).filter { it.epoch == epoch && it.ahToKnee != null }
        val band = all.groupingBy { it.loadBand }.eachCount().maxByOrNull { it.value }?.key ?: return null
        return BatteryLifetime.trend(all, epoch, band)
    }
}
