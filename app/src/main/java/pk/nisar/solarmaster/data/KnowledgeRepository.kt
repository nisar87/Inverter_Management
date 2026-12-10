package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.*

/**
 * LAI-03 / LAI-05 / LAI-12: versioned knowledge in Room. The planning hypothesis (how much more demand to plan for, how much extra
 * reserve to keep) is installation knowledge applicable to one battery bank; a revision is never edited except for its evidence
 * counters and status, and contradicted revisions fall back to the previous usable one. Synchronous; call on the experience worker.
 */
object KnowledgeRepository {
    const val NIGHT_HYPOTHESIS = "night-plan-hypothesis"

    /** The newest usable revision for this battery bank, or null. */
    fun activeHypothesis(db: HistoryDatabase, batteryEpoch: String?): Pair<KnowledgeItem, PlanningHypothesis>? =
        db.experience().knowledgeHistory(NIGHT_HYPOTHESIS).filter { it.equipmentEpoch == batteryEpoch && runCatching { KnowledgeStatus.valueOf(it.status).usable }.getOrDefault(false) }
            .maxByOrNull { it.revision }?.let { k -> PlanningHypothesis.of(JSONObject(k.parameters))?.let { k to it } }

    /** Was this proposal already tried and found wanting? Known mistakes are not proposed again. */
    fun knownMistake(db: HistoryDatabase, h: PlanningHypothesis, batteryEpoch: String?): Boolean =
        db.experience().knowledgeHistory(NIGHT_HYPOTHESIS).any { k -> k.equipmentEpoch == batteryEpoch && k.status in setOf("CONTRADICTED", "REJECTED") &&
            PlanningHypothesis.of(JSONObject(k.parameters))?.let { kotlin.math.abs(it.demandMarginFactor - h.demandMarginFactor) < 0.03 && kotlin.math.abs(it.extraReservePct - h.extraReservePct) < 1.0 } == true }

    /** Records a new revision with [status] and [provenance]; the previous revision stays as history. */
    fun addRevision(db: HistoryDatabase, h: PlanningHypothesis, status: KnowledgeStatus, origin: String, provenance: JSONObject, installation: String,
                    batteryEpoch: String?, statement: String, now: Long): KnowledgeItem {
        val dao = db.experience()
        var item: KnowledgeItem? = null
        db.runInTransaction(Runnable {
            val next = (dao.knowledgeHistory(NIGHT_HYPOTHESIS).maxOfOrNull { it.revision } ?: 0) + 1
            dao.retireCurrent(NIGHT_HYPOTHESIS, now)
            val k = KnowledgeItem(knowledgeKey = NIGHT_HYPOTHESIS, revision = next, scope = "INSTALLATION", installation = installation, equipmentEpoch = batteryEpoch,
                topic = "night-planning", statement = statement.take(600), parameters = h.json().toString(),
                applicability = JSONObject().put("batteryEpoch", batteryEpoch ?: JSONObject.NULL).toString(), status = status.name, origin = origin,
                provenance = provenance.toString(), support = 0, contradict = 0, current = true, createdAt = now, updatedAt = now)
            item = k.copy(id = dao.insertKnowledge(k))
        })
        return item!!
    }

    fun setStatus(db: HistoryDatabase, k: KnowledgeItem, status: KnowledgeStatus, note: String, now: Long) {
        val prov = runCatching { JSONObject(k.provenance) }.getOrDefault(JSONObject()).put("statusNote", note.take(400))
        db.openHelper.writableDatabase.execSQL("UPDATE knowledge_item SET status = ?, provenance = ?, updatedAt = ? WHERE id = ?", arrayOf<Any>(status.name, prov.toString(), now, k.id))
    }

    /** Measured outcomes of nights that used revision [rev]: counters move and the status follows the evidence. */
    fun recordOutcome(db: HistoryDatabase, rev: Int, supported: Boolean, now: Long) {
        val k = db.experience().knowledgeHistory(NIGHT_HYPOTHESIS).firstOrNull { it.revision == rev } ?: return
        val s = k.support + if (supported) 1 else 0; val c = k.contradict + if (supported) 0 else 1
        val next = KnowledgeValidation.afterOutcomes(KnowledgeStatus.valueOf(k.status), s, c)
        db.openHelper.writableDatabase.execSQL("UPDATE knowledge_item SET support = ?, contradict = ?, status = ?, updatedAt = ? WHERE id = ?", arrayOf<Any>(s, c, next.name, now, k.id))
    }

    /** Deterministic simulation on saved nights; promotes or rejects an AI suggestion. */
    fun simulateAndPromote(db: HistoryDatabase, k: KnowledgeItem, h: PlanningHypothesis, days: List<ReplayDay>?, bankWh: Double, policy: Policy, now: Long): KnowledgeStatus {
        if (days == null) { setStatus(db, k, KnowledgeStatus.HYPOTHESIS, "No saved nights to test it on yet.", now); return KnowledgeStatus.HYPOTHESIS }
        val base = PlanReplay.run(days, bankWh, policy)
        val tested = PlanReplay.run(days, bankWh, policy.copy(reservePct = policy.reservePct + h.extraReservePct), h.demandMarginFactor)
        val (ok, why) = KnowledgeValidation.simulate(base, tested)
        val status = if (ok) KnowledgeStatus.SIMULATION_TESTED else if (tested.evaluated < 14) KnowledgeStatus.HYPOTHESIS else KnowledgeStatus.REJECTED
        setStatus(db, k, status, why, now); return status
    }
}
