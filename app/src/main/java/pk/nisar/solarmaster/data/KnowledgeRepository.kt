package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.*

/**
 * LAI-03 / LAI-05 / LAI-12, extended for LAI-FINAL-01/02/03: versioned principles in Room.
 *
 * Each [PrincipleKind] is one knowledge key; its revisions are never edited except for evidence counters and status. A revision is
 * bound to the equipment epoch its kind depends on (battery bank or solar array; none for household principles) and is used only
 * while that epoch is in force. Contradicted revisions fall back to the previous usable one; known mistakes are not re-adopted.
 * Equipment changes carry principles over by the transfer rules (re-expressed for the new specification, revalidated where
 * physics requires). Drift in recent outcomes takes a revision out of use for reassessment. Synchronous; call on the worker.
 */
object KnowledgeRepository {
    const val NIGHT_HYPOTHESIS = "night-plan-hypothesis"

    private fun epochOf(kind: PrincipleKind, epochs: Map<String, String?>) = kind.epochKind?.let { epochs[it] }

    /** The newest usable revision of [kind] for the equipment in force, or null. */
    fun active(db: HistoryDatabase, kind: PrincipleKind, epochs: Map<String, String?>, installation:String?=null): Pair<KnowledgeItem, Principle>? {
        val epoch = epochOf(kind, epochs)
        if (kind.epochKind != null && epoch == null) return null
        return db.experience().knowledgeHistory(kind.key).asSequence()
            .filter { it.equipmentEpoch == epoch && (installation==null||it.installation==installation) &&
                runCatching { KnowledgeStatus.valueOf(it.status).usable }.getOrDefault(false) }
            .mapNotNull{k->runCatching{Principle.of(kind,JSONObject(k.parameters))?.let{k to it}}.getOrNull()}
            .maxByOrNull { it.first.revision }
    }

    /** Every kind's usable revision for the equipment in force. */
    fun activeAll(db: HistoryDatabase, epochs: Map<String, String?>, installation:String?=null): Map<PrincipleKind, Pair<KnowledgeItem, Principle>> =
        PrincipleKind.values().mapNotNull { k -> active(db, k, epochs,installation)?.let { k to it } }.toMap()

    /** The newest usable revision for this battery bank, or null (night demand). */
    fun activeHypothesis(db: HistoryDatabase, batteryEpoch: String?): Pair<KnowledgeItem, PlanningHypothesis>? =
        active(db, PrincipleKind.NIGHT_DEMAND, mapOf("battery" to batteryEpoch))?.let { (k, p) -> k to PlanningHypothesis(p["demandMarginFactor"], p["extraReservePct"]) }

    /** Was this proposal already tried for this equipment and found wanting? Known mistakes are not proposed again. */
    fun knownMistake(db: HistoryDatabase, p: Principle, epoch: String?,installation:String?=null): Boolean =
        db.experience().knowledgeHistory(p.kind.key).any { k -> k.equipmentEpoch == epoch && (installation==null||k.installation==installation) &&
            k.status in setOf("CONTRADICTED", "REJECTED") && runCatching{Principle.of(p.kind, JSONObject(k.parameters))?.near(p)==true}.getOrDefault(false) }
    fun knownMistake(db: HistoryDatabase, h: PlanningHypothesis, batteryEpoch: String?): Boolean = knownMistake(db, night(h), batteryEpoch)
    private fun night(h: PlanningHypothesis) = Principle(PrincipleKind.NIGHT_DEMAND, mapOf("demandMarginFactor" to h.demandMarginFactor, "extraReservePct" to h.extraReservePct))

    /** Records a new revision of [p] with [status] and [provenance]; the previous revision stays as history. */
    fun addPrinciple(db: HistoryDatabase, p: Principle, status: KnowledgeStatus, origin: String, provenance: JSONObject, installation: String,
                     epoch: String?, statement: String, now: Long): KnowledgeItem {
        val dao = db.experience()
        var item: KnowledgeItem? = null
        db.runInTransaction(Runnable {
            val next = (dao.knowledgeHistory(p.kind.key).maxOfOrNull { it.revision } ?: 0) + 1
            // A new revision may supersede only this installation's current pointer.
            // Keep legacy/global revision numbers for backward-compatible archive keys.
            dao.retireCurrentForInstallation(p.kind.key, installation, now)
            val scope = when (p.kind.transfer) { Transfer.HOUSEHOLD -> "INSTALLATION"; else -> "EQUIPMENT" }
            val k = KnowledgeItem(knowledgeKey = p.kind.key, revision = next, scope = scope, installation = installation, equipmentEpoch = epoch,
                topic = p.kind.topic, statement = statement.take(600), parameters = p.json().toString(),
                applicability = JSONObject().put("epochKind", p.kind.epochKind ?: JSONObject.NULL).put("epoch", epoch ?: JSONObject.NULL)
                    .put("transfer", p.kind.transfer.name).toString(), status = status.name, origin = origin,
                provenance = provenance.toString(), support = 0, contradict = 0, current = true, createdAt = now, updatedAt = now)
            item = k.copy(id = dao.insertKnowledge(k))
        })
        return item!!
    }
    fun addRevision(db: HistoryDatabase, h: PlanningHypothesis, status: KnowledgeStatus, origin: String, provenance: JSONObject, installation: String,
                    batteryEpoch: String?, statement: String, now: Long): KnowledgeItem = addPrinciple(db, night(h), status, origin, provenance, installation, batteryEpoch, statement, now)

    fun setStatus(db: HistoryDatabase, k: KnowledgeItem, status: KnowledgeStatus, note: String, now: Long) {
        val prov = runCatching { JSONObject(k.provenance) }.getOrDefault(JSONObject()).put("statusNote", note.take(400))
        db.openHelper.writableDatabase.execSQL("UPDATE knowledge_item SET status = ?, provenance = ?, updatedAt = ? WHERE id = ?", arrayOf<Any>(status.name, prov.toString(), now, k.id))
    }

    /** Measured outcome of a night that used revision [rev] of [kind]: counters move and the status follows the evidence. */
    fun recordOutcome(db: HistoryDatabase, kind: PrincipleKind, rev: Int, supported: Boolean, now: Long, installation:String?=null) {
        val k = db.experience().knowledgeHistory(kind.key).firstOrNull { it.revision == rev && (installation==null||it.installation==installation) } ?: return
        val s = k.support + if (supported) 1 else 0; val c = k.contradict + if (supported) 0 else 1
        val next = KnowledgeValidation.afterOutcomes(KnowledgeStatus.valueOf(k.status), s, c)
        db.openHelper.writableDatabase.execSQL("UPDATE knowledge_item SET support = ?, contradict = ?, status = ?, updatedAt = ? WHERE id = ?", arrayOf<Any>(s, c, next.name, now, k.id))
    }
    fun recordOutcome(db: HistoryDatabase, rev: Int, supported: Boolean, now: Long) = recordOutcome(db, PrincipleKind.NIGHT_DEMAND, rev, supported, now)

    /** Deterministic evaluation by the principle's own test; promotes or rejects. */
    fun evaluate(db: HistoryDatabase, k: KnowledgeItem, p: Principle, ev: ValidationEvidence, now: Long): KnowledgeStatus {
        val (status, why) = PrincipleValidation.evaluate(p, ev)
        setStatus(db, k, status, why, now); return status
    }
    fun simulateAndPromote(db: HistoryDatabase, k: KnowledgeItem, h: PlanningHypothesis, days: List<ReplayDay>?, bankWh: Double, policy: Policy, now: Long): KnowledgeStatus =
        evaluate(db, k, night(h), ValidationEvidence(days, bankWh, policy), now)

    /**
     * LAI-FINAL-02: an equipment epoch of [change.epochKind] was replaced by [newEpoch]. Every usable principle bound to the old
     * epoch is carried over by its transfer rule as a NEW revision bound to the new epoch — re-expressed for the new specification,
     * and SIMULATION-TESTED again on current evidence when the rule requires revalidation — or, when its numbers do not apply, left
     * as the old epoch's history with a note. Nothing is deleted. Returns the kinds that now lack knowledge for the new equipment.
     */
    fun transfer(db: HistoryDatabase, change: EquipmentChange, oldEpoch: String, newEpoch: String, installation: String, ev: ValidationEvidence, now: Long): List<PrincipleKind> {
        val missing = ArrayList<PrincipleKind>()
        for (kind in PrincipleKind.values().filter { it.epochKind == change.epochKind }) {
            if (active(db, kind, mapOf(change.epochKind to newEpoch),installation) != null) continue          // already done (idempotent)
            val (old, p) = active(db, kind, mapOf(change.epochKind to oldEpoch),installation) ?: continue
            val r = PrincipleTransfer.transfer(p, change)
            val carried = r.principle
            if (carried == null) { missing += kind; continue }
            val prov = JSONObject().put("transferredFrom", "${old.knowledgeKey}@${old.revision}").put("fromEpoch", oldEpoch).put("note", r.note)
            if (r.revalidate) {
                val k = addPrinciple(db, carried, KnowledgeStatus.HYPOTHESIS, "TRANSFER", prov, installation, newEpoch, old.statement, now)
                if (evaluate(db, k, carried, ev, now) != KnowledgeStatus.SIMULATION_TESTED) missing += kind
            } else {
                // Household knowledge: still validated knowledge, re-expressed; it starts again from simulation-tested so the new
                // equipment's own nights confirm it before it is called observed or established.
                addPrinciple(db, carried, KnowledgeStatus.SIMULATION_TESTED, "TRANSFER", prov, installation, newEpoch, old.statement, now)
            }
        }
        return missing
    }

    /**
     * LAI-FINAL-03: drift. For each usable revision, the measured nights that used it, in time order; a drifted revision is taken
     * out of use (HYPOTHESIS, with the reason) and re-evaluated on current evidence. Returns the kinds that drifted.
     */
    fun reassessDrift(db: HistoryDatabase, epochs: Map<String, String?>, installation: String, ev: ValidationEvidence, now: Long): List<PrincipleKind> {
        val drifted = ArrayList<PrincipleKind>()
        val episodes = db.experience().recent("NIGHT_PLAN", installation, 400).sortedBy { it.startedAt }
        for ((kind, pair) in activeAll(db, epochs,installation)) {
            val (k, p) = pair
            val outcomes = episodes.mapNotNull { e -> PrincipleOutcomes.supported(kind, k.revision, e) }
            val v = KnowledgeDrift.assess(outcomes)
            if (!v.drifted) continue
            drifted += kind
            setStatus(db, k, KnowledgeStatus.HYPOTHESIS, "Reassessing: ${v.recentContradictions} of the last ${v.recent} nights contradicted it" +
                (v.earlierRate?.let { ", against ${"%.0f".format(it * 100)} % before." } ?: "."), now)
            val again = addPrinciple(db, p, KnowledgeStatus.HYPOTHESIS, "REASSESSMENT", JSONObject().put("reassessed", "${k.knowledgeKey}@${k.revision}"),
                installation, k.equipmentEpoch, k.statement, now)
            evaluate(db, again, p, ev, now)
        }
        return drifted
    }
}

/**
 * LAI-FINAL-03: whether one measured night supported a principle revision that the night's plan used. Prediction accuracy is what
 * is judged — never the effectiveness of an action, because while switching is simulated nothing was carried out.
 */
object PrincipleOutcomes {
    fun usedRevision(kind: PrincipleKind, e: ExperienceEpisode): Int? = runCatching {
        val j = JSONObject(e.knowledgeUsed)
        if (kind == PrincipleKind.NIGHT_DEMAND && !j.isNull("hypothesisRevision") && j.has("hypothesisRevision")) j.getInt("hypothesisRevision")
        else j.optJSONObject("principles")?.takeIf { it.has(kind.key) && !it.isNull(kind.key) }?.getInt(kind.key)
    }.getOrNull()

    fun supported(kind: PrincipleKind, rev: Int, e: ExperienceEpisode): Boolean? {
        if (usedRevision(kind, e) != rev) return null
        val o = e.outcome?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        fun b(k: String) = if (o.has(k) && !o.isNull(k)) o.getBoolean(k) else null
        return when (kind) {
            PrincipleKind.NIGHT_DEMAND -> b("demandWithinBand")
            // The plan counted on less solar: supported when the measured harvest reached what was counted on.
            PrincipleKind.SOLAR_RELIANCE -> o.optJSONObject("evidence")?.let { ev ->
                val counted = ev.optDouble("harvestCountedKwh", Double.NaN); val got = ev.optDouble("harvestNextDayKwh", Double.NaN)
                if (counted.isFinite() && got.isFinite()) got >= counted else null }
            PrincipleKind.CHARGE_RECOVERY, PrincipleKind.USABLE_CAPACITY -> if (b("reserveComparable") == true) b("reserveConservative") else null
            PrincipleKind.GRID_BUDGET, PrincipleKind.ECONOMIC -> null                 // ranking only: nothing measurable per night while simulated
        }
    }
}
