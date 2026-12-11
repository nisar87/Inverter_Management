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
                .put("hypothesisRevision", ExperienceRecall.hypothesis?.first ?: JSONObject.NULL)
                .put("principles", JSONObject().apply { ExperienceRecall.principles.forEach { (k, v) -> put(k.key, v.first) } }).toString(), decisionStatus = DecisionStatus.SIMULATED.name, authority = b.authority,
            outcome = null, outcomeStatus = "PENDING", objectiveMet = null, permanent = true, createdAt = now, updatedAt = now)
        db.experience().insertEpisode(e)
        return db.experience().episode(e.episodeKey)!!
    }

    /** Completes an episode with what was observed. A simulated episode never gets objectiveMet: nothing was carried out. */
    fun complete(db: HistoryDatabase, e: ExperienceEpisode, o: PlanOutcomeRecord?, now: Long, evidence: JSONObject? = null, battery: JSONObject? = null) {
        val updated = if (o == null) e.copy(outcomeStatus = "EXPIRED", updatedAt = now)
            else e.copy(outcome = ExperienceModel.outcome(o, evidence, battery).toString(), outcomeStatus = ExperienceModel.outcomeStatus(o),
                objectiveMet = if (o.strategyExecuted) o.reserveConservative else null, updatedAt = now)
        db.experience().updateEpisode(updated)
        // LAI-12 / LAI-FINAL-01: each principle the night's plan used is supported or contradicted by the measured outcome that
        // tests ITS prediction (demand band, solar counted on, reserve kept); ranking-only principles are not scored per night.
        for (kind in PrincipleKind.values()) {
            val rev = PrincipleOutcomes.usedRevision(kind, updated) ?: continue
            PrincipleOutcomes.supported(kind, rev, updated)?.let { KnowledgeRepository.recordOutcome(db, kind, rev, it, now,updated.installation) }
        }
    }
}

/** LAI-01 / LAI-05: the equipment identity model. Profiles exist for each kind in force; retired ones keep their history. */
object EquipmentProfiles {
    /** LAI-05: share of the current bank's nominal energy the planner may use (1.0 for the original bank; provisional after a replacement). */
    private data class BankLearning(val installation:String,val epoch:String?,val share:Double,val recalibration:Recalibration?)
    @Volatile private var bankLearning:BankLearning?=null
    private fun applicable()=bankLearning?.takeIf{it.installation==DeviceLinkRepository.installationScope()&&it.epoch==batteryEpoch()}
    val usableShare:Double get()=applicable()?.share?:1.0
    val recalibration:Recalibration? get()=applicable()?.recalibration
    /** An ambiguous old record is never moved to the new installation by inference. */
    internal fun profileConflict(db:HistoryDatabase,installation:String,kind:String,epoch:String):Boolean{
        val dao=db.experience()
        val found=dao.profileByEpoch(epoch)
        return (found!=null&&(found.installation!=installation||found.kind!=kind||found.retiredAt!=null))||
            dao.activeProfilesForInstallation(kind,installation).size>1
    }
    internal fun conflicts(db:HistoryDatabase,installation:String,epochs:Map<String,String?> = epochs()):List<String> =
        epochs.mapNotNull{(kind,epoch)->kind.takeIf{epoch!=null&&profileConflict(db,installation,kind,epoch)}}
    internal fun active(db:HistoryDatabase,kind:String,installation:String,epoch:String?):EquipmentProfile?{
        if(epoch==null)return null
        return db.experience().activeProfilesForInstallation(kind,installation).singleOrNull()?.takeIf{it.epochId==epoch}
    }

    private fun spec(p: org.json.JSONObject) = BatterySpec(p.optString("chemistry"), p.optDouble("cellVolts") * p.optInt("series", 1), p.optDouble("capacityAh"),
        p.optDouble("makerMaxChargeA").takeIf { it.isFinite() && it > 0 }, p.optBoolean("ownerVerified", false))

    /**
     * LAI-05: recalibration after a battery replacement. The first bank keeps today's behaviour; a replacement gets provisional,
     * conservative parameters that its own comparable nights validate progressively. Synchronous; call on the experience worker.
     */
    fun recalibrate(db: HistoryDatabase, now: Long, installation:String=DeviceLinkRepository.installationScope()) {
        val dao = db.experience()
        val epoch=batteryEpoch()
        val active = active(db,"battery",installation,epoch) ?: run { bankLearning=null; return }
        fun publish(share:Double,r:Recalibration?){
            if(DeviceLinkRepository.installationScope()==installation&&batteryEpoch()==epoch)
                bankLearning=BankLearning(installation,epoch,share,r)
        }
        // LAI-06: a measurably declining backup on this bank makes planning more cautious, whatever its age.
        val trend = BatteryLifetimeRepository.trend(db, active.installation)?.planningFactor ?: 1.0
        val previous = active.predecessor?.let { pid -> dao.profilesForInstallation("battery",installation).firstOrNull { it.epochId == pid } }
        if (previous == null) { publish(trend,null); return }
        val newSpec = spec(JSONObject(active.specs)); val r = EquipmentRecalibration.assess(spec(JSONObject(previous.specs)), newSpec)
        val nights = dao.recent("NIGHT_PLAN", active.installation, 200).filter { e -> e.startedAt >= active.startedAt &&
            runCatching { JSONObject(e.equipment).optString("battery") == active.epochId }.getOrDefault(false) }
            .mapNotNull { e -> e.outcome?.let { JSONObject(it) }?.takeIf { it.optBoolean("reserveComparable") && !it.isNull("reserveConservative") }?.getBoolean("reserveConservative") }
        // Physical measurement only: nights this bank began from a full-charge reference and ran down to its low-voltage point,
        // judged against the maker's confirmed voltages (or chemistry defaults, which can never raise the share).
        val th = BatteryThresholds.of(JSONObject(active.specs))
        val measured = BatteryLifetimeRepository.nights(db, active.installation).filter { it.epoch == active.epochId && it.ahToKnee != null && it.startVolts >= th.fullReference }
            .map { it.ahToKnee!! / newSpec.capacityAh }
        val learned = runCatching { JSONObject(active.learned) }.getOrDefault(JSONObject())
        val (share, status) = EquipmentRecalibration.usableFraction(learned, newSpec, measured, nights.count { !it }, r.chemistryChanged, th.verified)
        learned.put("usableFraction", JSONObject().put("value", share).put("status", status).put("conservativeNights", nights.count { it })
            .put("contradictingNights", nights.count { !it }).put("measuredNights", measured.size).put("thresholds", th.label).put("updatedAt", now))
        if (learned.toString() != active.learned) dao.updateProfile(active.copy(learned = learned.toString(), updatedAt = now))
        publish(minOf(share, trend),r)
    }

    /** The battery bank's epoch: a stable id for the current bank configuration (changes when the owner records a different bank). */
    fun batteryEpoch(): String? {
        if (!Store.ready) return null
        val sig = Store.s("sp_battery_sig", "").ifEmpty { return null }
        return java.security.MessageDigest.getInstance("SHA-256").digest(("battery|" + sig + "|" + Store.s("sp_battery_epoch", "")).toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }
    }

    /** LAI-FINAL-02: the equipment epochs in force, by kind (null when unknown). */
    fun epochs(): Map<String, String?> = mapOf("battery" to batteryEpoch(), "array" to EquipmentIdentity.current(EquipmentIdentity.ARRAY),
        "inverter" to EquipmentIdentity.current(EquipmentIdentity.INVERTER), "breaker" to EquipmentIdentity.current(EquipmentIdentity.BREAKER))

    /** One replacement seen by [ensure]: kind, the retired epoch and its specification, the new epoch and its specification. */
    data class Change(val kind: String, val oldEpoch: String, val oldSpecs: JSONObject, val newEpoch: String, val newSpecs: JSONObject) {
        fun asTransfer(): EquipmentChange = EquipmentChange(kind, oldSpecs.optString("chemistry").takeIf { it.isNotEmpty() }?.let { EquipmentRecalibration.family(it) },
            newSpecs.optString("chemistry").takeIf { it.isNotEmpty() }?.let { EquipmentRecalibration.family(it) },
            oldSpecs.optDouble("nominalWh").takeIf { it.isFinite() && it > 0 }, newSpecs.optDouble("nominalWh").takeIf { it.isFinite() && it > 0 })
    }

    /**
     * Makes sure the current inverter, battery, solar array and breaker have profiles; a changed identity retires the old profile,
     * never deletes it. Returns the replacements it recorded, so their knowledge can be carried over by the transfer rules.
     */
    fun ensure(db: HistoryDatabase, installation: String, now: Long): List<Change> {
        val p = SystemProfile.current()
        val changes = ArrayList<Change>()
        fun upsert(kind: String, epoch: String?, specs: JSONObject) {
            epoch ?: return
            val dao=db.experience()
            db.runInTransaction(Runnable {
                if(profileConflict(db,installation,kind,epoch))return@Runnable
                val active=dao.activeProfilesForInstallation(kind,installation).singleOrNull()
                if(active?.epochId==epoch){
                    if(active.specs!=specs.toString())dao.updateProfile(active.copy(specs=specs.toString(),
                        specSource=if(specs.optBoolean("ownerVerified"))"OWNER_VERIFIED" else active.specSource,updatedAt=now))
                    return@Runnable
                }
                // A previously existing profile must not be resurrected or borrowed. Only a
                // genuinely new epoch can retire the previous local bank and inherit its knowledge.
                if(dao.profileByEpoch(epoch)!=null)return@Runnable
                active?.let{dao.updateProfile(it.copy(retiredAt=now,updatedAt=now))}
                dao.insertProfile(EquipmentProfile(epoch,kind,installation,now,null,active?.epochId,specs.toString(),"OWNER_ENTERED","{}",now))
                if(active!=null)changes+=Change(kind,active.epochId,runCatching{JSONObject(active.specs)}.getOrDefault(JSONObject()),epoch,specs)
            })
        }
        upsert("inverter", EquipmentIdentity.current(EquipmentIdentity.INVERTER), JSONObject().put("ratedW", p.ratedW).put("pvMaxW", p.pvMaxW).put("maxChargeA", p.maxChgA))
        upsert("battery", batteryEpoch(), JSONObject().put("chemistry", p.battType).put("cellVolts", p.battV).put("series", p.series).put("capacityAh", p.capAh)
            .put("nominalWh", p.bankWh).put("installed", p.installed).put("makerMaxChargeA", p.makerMaxChgA)
            .put("ownerVerified", !Store.b("sp_confirm_needed", false) && p.makerMaxChgA > 0)
            // Final acceptance item 4: the maker's voltages for this bank and whether the owner confirmed them.
            .put("makerBulkV", p.makerBulk).put("makerFloatV", p.makerFloat).put("makerEqualV", p.makerEqual).put("makerLowV", p.makerLowV)
            .put("makerVoltagesConfirmed", !Store.b("sp_confirm_needed", false)))
        upsert("array", EquipmentIdentity.current(EquipmentIdentity.ARRAY), JSONObject().put("pvMaxW", p.pvMaxW).put("pvMinV", p.pvMinV).put("pvMaxV", p.pvMaxV).put("pvOcV", p.pvOcV))
        upsert("breaker", EquipmentIdentity.current(EquipmentIdentity.BREAKER), JSONObject())
        recalibrate(db, now,installation)
        return changes
    }
}

/** LAI-06: permanent per-bank night observations (experience episodes of kind BATTERY_NIGHT) and the backup trend they show. */
object BatteryLifetimeRepository {
    const val KIND = "BATTERY_NIGHT"

    /**
     * LAI-FINAL-03: the ledger of one bank, from its own epoch window only. Raw minutes still held are aggregated one reading per
     * minute across verified sources (the highest value where two sources overlap, so nothing is counted twice); days whose raw
     * data is already pruned contribute their VERIFIED permanent summaries tied to this bank. Runs on the worker; one aggregate query.
     */
    fun ledger(db: HistoryDatabase, p: EquipmentProfile, now: Long): BankLedger {
        val spec = runCatching { JSONObject(p.specs) }.getOrDefault(JSONObject())
        val th = BatteryThresholds.of(spec)
        val absorb = th.absorption; val high = th.exposure; val knee = th.knee
        val from = p.startedAt / 60_000L; val to = (p.retiredAt ?: now) / 60_000L
        val keys = HistorySources.household(db, HistoryIdentity.INVERTER)
        val offset = MeterAccounting.zone.rules.getOffset(java.time.Instant.ofEpochMilli(now)).totalSeconds / 60
        var chargeAh = 0.0; var dischargeAh = 0.0; var days = 0; var fullDays = 0; var highMin = 0L; var lowMin = 0L
        if (keys.isNotEmpty()) {
            val q = "SELECT SUM(c) / 60.0, SUM(d) / 60.0, COUNT(DISTINCT dd), COUNT(DISTINCT CASE WHEN v >= ? THEN dd END), SUM(CASE WHEN v >= ? THEN 1 ELSE 0 END), " +
                "SUM(CASE WHEN v <= ? THEN 1 ELSE 0 END) FROM (SELECT minute, (minute + ?) / 1440 AS dd, MAX(chargeA) AS c, MAX(dischargeA) AS d, MAX(battV) AS v " +
                "FROM telemetry WHERE sourceKey IN (${keys.joinToString { "?" }}) AND minute >= ? AND minute < ? GROUP BY minute)"
            db.openHelper.readableDatabase.query(q, (listOf<Any?>(absorb, high, knee, offset) + keys + listOf<Any?>(from, to)).toTypedArray()).use { c ->
                if (c.moveToFirst()) { chargeAh = c.getDouble(0); dischargeAh = c.getDouble(1); days = c.getInt(2); fullDays = c.getInt(3); highMin = c.getLong(4); lowMin = c.getLong(5) }
            }
        }
        // Days already summarised and pruned (their raw minutes are gone): only VERIFIED summaries tied to this bank.
        db.openHelper.readableDatabase.query("SELECT IFNULL(SUM(chargeAh), 0), IFNULL(SUM(dischargeAh), 0), COUNT(*), SUM(CASE WHEN battMaxV >= ? THEN 1 ELSE 0 END) " +
            "FROM daily_summary WHERE batteryEpoch = ? AND installation = ? AND quality = 'VERIFIED' AND rawPruned = 1", arrayOf<Any?>(absorb, p.epochId,p.installation)).use { c ->
            if (c.moveToFirst()) { chargeAh += c.getDouble(0); dischargeAh += c.getDouble(1); days += c.getInt(2); fullDays += c.getInt(3) }
        }
        val nights = nights(db, p.installation).filter { it.epoch == p.epochId }
        val fullRef = th.fullReference
        val start = java.time.Instant.ofEpochMilli(p.startedAt).atZone(MeterAccounting.zone).toLocalDate().toString()
        val end = p.retiredAt?.let { java.time.Instant.ofEpochMilli(it).atZone(MeterAccounting.zone).toLocalDate().toString() }
        val batteryAssets = db.equipmentBook().assets().filter { it.kind == "BATTERY" }.map { it.assetId }.toSet()
        val maintenance = db.equipmentBook().records().filter { it.assetId in batteryAssets && it.date >= start && (end == null || it.date <= end) }
            .sortedBy { it.date }.map { "${it.date} ${it.type.lowercase().replace('_', ' ')}" + (it.note.takeIf { n -> n.isNotBlank() }?.let { n -> ": " + n.take(80) } ?: "") }
        return BankLedger(p.epochId, p.startedAt, p.retiredAt, chargeAh, dischargeAh, days, fullDays, highMin, lowMin, nights.size,
            nights.count { it.startVolts >= fullRef }, maintenance.takeLast(30), th.label)
    }

    /** Recomputes and keeps every bank's ledger in its profile (permanent, with the profile). */
    fun refreshLedgers(db: HistoryDatabase, now: Long, installation:String=DeviceLinkRepository.installationScope()) {
        for (p in db.experience().profilesForInstallation("battery",installation)) {
            val l = runCatching { ledger(db, p, now) }.getOrNull() ?: continue
            val learned = runCatching { JSONObject(p.learned) }.getOrDefault(JSONObject())
            if (learned.optJSONObject("ledger")?.toString() == l.json().toString()) continue
            db.experience().updateProfile(p.copy(learned = learned.put("ledger", l.json()).toString(), updatedAt = now))
        }
    }

    /** Records the night [from]..[to] (epoch minutes) for the current bank from its own trusted readings. Idempotent. */
    fun record(db: HistoryDatabase, installation: String, from: Long, to: Long, now: Long): BatteryNight? {
        val epoch = EquipmentProfiles.batteryEpoch() ?: return null
        if(EquipmentProfiles.active(db,"battery",installation,epoch)==null)return null
        val p = SystemProfile.current()
        val month = java.time.Instant.ofEpochSecond(from * 60).atZone(MeterAccounting.zone).monthValue
        val rows = History.trusted(db, from, to)
        val th = BatteryThresholds.of(p.battType, p.bankV, p.makerBulk, p.makerFloat, p.makerEqual, p.makerLowV, !Store.b("sp_confirm_needed", false))
        val night = BatteryLifetime.observe(rows.map { NightMinute(it.minute, it.battV, it.dischargeA, it.chargeA, it.loadW) }, from, to, epoch, p.battType, p.bankV,
            ExperienceModel.season(month), th.knee) ?: return null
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
