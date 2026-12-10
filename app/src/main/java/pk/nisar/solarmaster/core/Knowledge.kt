package pk.nisar.solarmaster.core

import org.json.JSONObject

/**
 * LAI-03 / LAI-12: reusable knowledge and its evidence levels. An AI reply becomes at most an AI_SUGGESTION; only deterministic
 * simulation promotes it to SIMULATION_TESTED (the first level the planner may use), measured outcomes to OBSERVED and, with
 * repeated support, ESTABLISHED. Contradicting outcomes retire it and the previous validated revision is used again. Learning
 * changes predictions (how much demand to plan for, how much extra reserve to keep) — always in the cautious direction and within
 * fixed bounds — and never the safety policy itself.
 */
enum class KnowledgeStatus(val usable: Boolean) {
    AI_SUGGESTION(false), HYPOTHESIS(false), SIMULATION_TESTED(true), OBSERVED(true), ESTABLISHED(true), CONTRADICTED(false), RETIRED(false), REJECTED(false)
}

/** A bounded planning hypothesis. Both numbers can only make the plan more cautious. */
data class PlanningHypothesis(val demandMarginFactor: Double, val extraReservePct: Double) {
    init { require(demandMarginFactor in 1.0..1.5 && extraReservePct in 0.0..15.0) }
    fun json(): JSONObject = JSONObject().put("demandMarginFactor", demandMarginFactor).put("extraReservePct", extraReservePct)
    companion object {
        fun of(j: JSONObject): PlanningHypothesis? = runCatching { PlanningHypothesis(j.getDouble("demandMarginFactor"), j.getDouble("extraReservePct")) }.getOrNull()
    }
}

data class ConsultationReply(val interpretation: String, val strategy: String?, val hypothesis: PlanningHypothesis?, val principles: List<Pair<String, String>>,
                             val missing: List<String>, val measurements: List<String>, val confidence: String,
                             /** LAI-FINAL-01: bounded principle proposals (consult-2); for consult-1 the night-demand proposal. */
                             val proposals: List<Principle> = hypothesis?.let { listOf(Principle(PrincipleKind.NIGHT_DEMAND,
                                 mapOf("demandMarginFactor" to it.demandMarginFactor, "extraReservePct" to it.extraReservePct))) }.orEmpty())

object ConsultCodec {
    const val SCHEMA = "consult-1"
    const val SCHEMA2 = "consult-2"

    /** Either schema; the reply must be of the one that was asked for. */
    fun parse(r: JSONObject, asked: String): ConsultationReply? = if (asked == SCHEMA2) parse2(r) else parse(r)

    /** LAI-FINAL-01: consult-2, validated again on the phone with the phone's own bounds; refused, never repaired. */
    fun parse2(r: JSONObject): ConsultationReply? = runCatching {
        require(r.keys().asSequence().toSet() == setOf("schema", "interpretation", "missingInformation", "proposals", "conditions", "benefits", "drawbacks",
            "assumptions", "principles", "measurements", "confidence") && r.getString("schema") == SCHEMA2)
        require(!CODEISH.containsMatchIn(r.toString()))
        fun strs(k: String, max: Int, n: Int) = r.getJSONArray(k).let { a -> require(a.length() <= max); (0 until a.length()).map { (a.get(it) as String).also { s -> require(s.length <= n) } } }
        val props = r.getJSONArray("proposals").let { a -> require(a.length() <= 3); (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
            require(o.keys().asSequence().toSet() == setOf("principle", "values", "appliesWhen")); require(o.getString("appliesWhen").length <= 240)
            val kind = PrincipleKind.valueOf(o.getString("principle"))
            val v = o.getJSONObject("values"); require(v.keys().asSequence().toSet() == kind.params.map { it.name }.toSet())
            Principle.of(kind, v) ?: error("out of bounds") } }
        require(props.map { it.kind }.toSet().size == props.size)
        val pr = r.getJSONArray("principles").let { a -> require(a.length() <= 3); (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
            require(o.keys().asSequence().toSet() == setOf("statement", "appliesWhen")); o.getString("statement").take(240) to o.getString("appliesWhen").take(240) } }
        strs("conditions", 5, 200); strs("benefits", 3, 200); strs("drawbacks", 3, 200); strs("assumptions", 5, 200)
        val night = props.firstOrNull { it.kind == PrincipleKind.NIGHT_DEMAND }?.let { PlanningHypothesis(it["demandMarginFactor"], it["extraReservePct"]) }
        ConsultationReply(r.getString("interpretation").also { require(it.length <= 600) }, null, night, pr, strs("missingInformation", 5, 160),
            strs("measurements", 5, 160), r.getString("confidence").also { require(it in setOf("low", "medium", "high")) }, props)
    }.getOrNull()
    private val CODEISH = Regex("```|<script|\\b(adb|setprop|curl|wget|sudo|chmod|eval|exec)\\b|https?://", RegexOption.IGNORE_CASE)
    private val STRATEGIES = Strategy.values().map { it.name }.toSet()

    /** Validates again on the phone; anything outside the schema or the bounds is refused, never repaired. */
    fun parse(r: JSONObject): ConsultationReply? = runCatching {
        require(r.keys().asSequence().toSet() == setOf("schema", "interpretation", "missingInformation", "proposal", "conditions", "benefits", "drawbacks",
            "assumptions", "principles", "measurements", "confidence") && r.getString("schema") == SCHEMA)
        require(!CODEISH.containsMatchIn(r.toString()))
        fun strs(k: String, max: Int, n: Int) = r.getJSONArray(k).let { a -> require(a.length() <= max); (0 until a.length()).map { (a.get(it) as String).also { s -> require(s.length <= n) } } }
        val p = r.getJSONObject("proposal"); require(p.keys().asSequence().toSet() == setOf("strategy", "demandMarginFactor", "extraReservePct"))
        val strategy = if (p.isNull("strategy")) null else p.getString("strategy").also { require(it in STRATEGIES) }
        val f = if (p.isNull("demandMarginFactor")) null else p.getDouble("demandMarginFactor").also { require(it in 1.0..1.5) }
        val x = if (p.isNull("extraReservePct")) null else p.getDouble("extraReservePct").also { require(it in 0.0..15.0) }
        val pr = r.getJSONArray("principles").let { a -> require(a.length() <= 3); (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
            require(o.keys().asSequence().toSet() == setOf("statement", "appliesWhen")); o.getString("statement").take(240) to o.getString("appliesWhen").take(240) } }
        strs("conditions", 5, 200); strs("benefits", 3, 200); strs("drawbacks", 3, 200); strs("assumptions", 5, 200)
        ConsultationReply(r.getString("interpretation").also { require(it.length <= 600) }, strategy,
            if (f == null && x == null) null else PlanningHypothesis(f ?: 1.0, x ?: 0.0), pr, strs("missingInformation", 5, 160), strs("measurements", 5, 160),
            r.getString("confidence").also { require(it in setOf("low", "medium", "high")) })
    }.getOrNull()
}

object KnowledgeValidation {
    /** Simulation: the hypothesis must not add unsafe nights and must not make the planner needlessly cautious on many more nights. */
    fun simulate(baseline: PlanReplayReport, tested: PlanReplayReport): Pair<Boolean, String> = when {
        tested.evaluated < 14 -> false to "Too few replayable nights (${tested.evaluated}) to test it."
        tested.unsafeNights > baseline.unsafeNights -> false to "More nights would have gone below the protected level (${tested.unsafeNights} vs ${baseline.unsafeNights})."
        tested.cautiousNights > baseline.cautiousNights + maxOf(2, tested.evaluated / 5) -> false to "Much more cautious than needed on saved nights (${tested.cautiousNights} vs ${baseline.cautiousNights})."
        else -> true to "Replayed on ${tested.evaluated} saved nights: ${tested.unsafeNights} unsafe (was ${baseline.unsafeNights}), ${tested.cautiousNights} over-cautious (was ${baseline.cautiousNights})."
    }

    /** Next status from measured outcomes for nights that used the knowledge. */
    fun afterOutcomes(status: KnowledgeStatus, support: Int, contradict: Int): KnowledgeStatus = when {
        !status.usable -> status
        contradict >= 3 && contradict * 3 > support -> KnowledgeStatus.CONTRADICTED
        support >= 10 && contradict <= 1 -> KnowledgeStatus.ESTABLISHED
        support >= 3 && status == KnowledgeStatus.SIMULATION_TESTED -> KnowledgeStatus.OBSERVED
        else -> status
    }
}
