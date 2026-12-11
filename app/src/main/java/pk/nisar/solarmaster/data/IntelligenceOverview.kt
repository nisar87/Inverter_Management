package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.*

/**
 * LAI-14: what the intelligence has learned, gathered for the optional detail views. Read-only; off the main thread. Every figure is
 * a measurement or a count of evidence; no score, health percentage or learning-progress percentage is computed.
 */
object IntelligenceOverview {
    data class NightRow(val date: String, val strategy: String?, val demandWithinBand: Boolean?, val reserveChecked: Boolean, val note: String?)
    data class ConsultRow(val date: String, val trigger: String, val validation: String, val reason: String, val model: String?, val costMicroUsd: Long? = null)
    data class KnowledgeRow(val revision: Int, val status: String, val origin: String, val factor: Double?, val extraPct: Double?, val support: Int, val contradict: Int, val note: String?,
                            val kind: PrincipleKind = PrincipleKind.NIGHT_DEMAND, val values: String = "")
    data class BankRow(val epoch: String, val chemistry: String, val nominalKwh: Double?, val since: String, val retired: String?, val share: String?, val ledger: String? = null)
    data class Overview(val nightBand: Triple<Double, Double, Double>?, val nights: Int, val familiarity: String?, val correction: Double,
                        val decisions: List<NightRow>, val consultations: List<ConsultRow>, val knowledge: List<KnowledgeRow>, val banks: List<BankRow>,
                        val trend: BatteryTrendReport?, val forecast: String?, val backup: ArchiveRepository.Status,
                        val installation:String="",val profileConflicts:List<String> = emptyList(),
                        val knowledgeConflicts:List<SyncConflict> = emptyList())

    private fun date(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(MeterAccounting.zone).toLocalDate().toString()

    fun load(inst:String=DeviceLinkRepository.installationScope()): Overview {
        val db = ExperienceRepository.database()
        require(inst==DeviceLinkRepository.installationScope())
        val demand = BatteryRepository.state.value.nightPlan?.demand
        val episodes = db?.experience()?.recent("NIGHT_PLAN", inst, 14).orEmpty()
        val decisions = episodes.map { e -> val o = e.outcome?.let { runCatching { JSONObject(it) }.getOrNull() }
            NightRow(date(e.startedAt), e.chosen, o?.let { if (it.isNull("demandWithinBand")) null else it.getBoolean("demandWithinBand") },
                o?.optBoolean("reserveComparable") == true, o?.optString("note")?.ifEmpty { null } ?: if (e.outcomeStatus == "PENDING") "Night not finished yet." else null) }
        val consult = db?.experience()?.consultationsForInstallation(inst,10).orEmpty().map { ConsultRow(date(it.createdAt), it.trigger, it.validation, it.validationReason, it.model, it.costMicroUsd) }
        val knowledge = PrincipleKind.values().flatMap { kind -> db?.experience()?.knowledgeHistory(kind.key).orEmpty().filter{it.installation==inst}.map { kind to it } }
            .sortedByDescending { it.second.updatedAt }.take(12).map { (kind, k) ->
            val p = runCatching{Principle.of(kind,JSONObject(k.parameters))}.getOrNull()
            KnowledgeRow(k.revision, k.status, k.origin, p?.values?.get("demandMarginFactor"), p?.values?.get("extraReservePct"), k.support, k.contradict,
                runCatching { JSONObject(k.provenance).optString("statusNote") }.getOrNull()?.ifEmpty { null }, kind, describe(p)) }
        val banks = db?.experience()?.profilesForInstallation("battery",inst).orEmpty().sortedByDescending { it.startedAt }.map { p ->
            val s = runCatching { JSONObject(p.specs) }.getOrDefault(JSONObject())
            val share = runCatching { JSONObject(p.learned).optJSONObject("usableFraction")?.let { "${(it.getDouble("value") * 100).toInt()} % (${it.getString("status").lowercase()})" } }.getOrNull()
            val ledger = runCatching { JSONObject(p.learned).optJSONObject("ledger") }.getOrNull()?.let { l ->
                "measured on ${l.optInt("measuredDays")} days: ${"%.0f".format(l.optDouble("chargeAh"))} Ah charged, ${"%.0f".format(l.optDouble("dischargeAh"))} Ah delivered; " +
                "full charge reached on ${l.optInt("fullChargeDays")} days; ${l.optLong("highVoltMinutes")} min at high voltage, ${l.optLong("lowVoltMinutes")} min at low voltage; " +
                "${l.optInt("nights")} measured nights (${l.optInt("nightsFromFull")} from full); " +
                (if (l.optString("thresholds") == "MAKER_VERIFIED") "judged against the maker's confirmed voltages" else
                    "provisional: judged against general values for this chemistry until the maker's voltages are entered and confirmed") +
                (l.optJSONArray("maintenance")?.takeIf { it.length() > 0 }?.let { a -> "; maintenance: " + (0 until a.length()).joinToString("; ") { a.getString(it) } } ?: "") }
            BankRow(p.epochId.take(8), s.optString("chemistry"), s.optDouble("nominalWh").takeIf { it.isFinite() }?.div(1000), date(p.startedAt), p.retiredAt?.let { date(it) }, share, ledger) }
        val trend = db?.let { runCatching { BatteryLifetimeRepository.trend(it, inst) }.getOrNull() }
        val acc = WeatherRepository.state.value.accuracy?.let { a -> a.scores.firstOrNull { it.leadDays == 1 }?.let { s ->
            "Tomorrow's solar forecast, ${s.count} days checked: typical error ${"%.1f".format(s.maeLowKwh)}–${"%.1f".format(s.maeHighKwh)} kWh; inside the range on ${s.inside} of ${s.inside + s.outside} days." } }
        val conflicts=db?.let{EquipmentProfiles.conflicts(it,inst)}.orEmpty()
        val knowledgeConflicts=DeviceLinkRepository.syncConflicts().filter{it.table in setOf("knowledge.row","knowledge_item","experience_episode","equipment_profile","ai_consultation")}.takeLast(20)
        require(inst==DeviceLinkRepository.installationScope())
        return Overview(demand?.let { Triple(it.lowKwh, it.typicalKwh, it.highKwh) }, demand?.nights ?: 0, ExperienceRecall.assessment?.familiarity?.name,
            ExperienceRecall.correction(), decisions, consult, knowledge, banks, trend, acc, ArchiveRepository.status.value,inst,conflicts,knowledgeConflicts)
    }

    /** A principle's numbers in plain words. */
    fun describe(p: Principle?): String = when (p?.kind) {
        null -> ""
        PrincipleKind.NIGHT_DEMAND -> "plan for ${"%.0f".format((p["demandMarginFactor"] - 1) * 100)} % more night demand" + (p["extraReservePct"].takeIf { it > 0 }?.let { ", keep ${"%.0f".format(it)} % more reserve" } ?: "")
        PrincipleKind.SOLAR_RELIANCE -> "count on ${"%.0f".format(p["harvestFactor"] * 100)} % of the expected solar"
        PrincipleKind.CHARGE_RECOVERY -> "keep ${"%.0f".format(p["recoveryReservePct"])} % more reserve while recovering"
        PrincipleKind.USABLE_CAPACITY -> "plan with ${"%.0f".format(p["capacityFactor"] * 100)} % of the bank's energy"
        PrincipleKind.GRID_BUDGET -> "keep ${"%.0f".format(p["budgetHeadroomPct"])} % of the meter allowance in hand"
        PrincipleKind.ECONOMIC -> "let verified cost decide when grid energy differs by ${"%.1f".format(p["costToleranceKwh"])} kWh or less"
    }

    /** LAI-14: one line for Home on what the current plan rests on. */
    private data class Origin(val installation:String,val revision:Int,val value:String?)
    @Volatile private var originCache:Origin?=null
    private fun origin(revision:Int):String?{
        val inst=DeviceLinkRepository.installationScope()
        return originCache?.takeIf{it.installation==inst&&it.revision==revision}?.value
            ?: runCatching{ExperienceRepository.database()?.experience()?.knowledgeHistory(KnowledgeRepository.NIGHT_HYPOTHESIS)
                ?.firstOrNull{it.installation==inst&&it.revision==revision}?.origin}.getOrNull()
                .also{originCache=Origin(inst,revision,it)}
    }

    fun basis(): String? {
        val a = ExperienceRecall.assessment ?: return null
        val h = ExperienceRecall.hypothesis
        return when {
            h != null && origin(h.first) == "AI" -> "Uses an idea from an AI consultation that passed simulation (revision ${h.first}), checked against ${a.matches.size} similar past nights."
            h != null -> "Uses tested local knowledge (revision ${h.first}) and ${a.matches.size} similar past nights."
            a.familiarity == Familiarity.FAMILIAR -> "Based on ${a.matches.size} similar past nights on this battery."
            a.familiarity == Familiarity.PARTIAL -> "Only a few similar nights so far; the plan keeps extra margin."
            else -> "A new kind of night for this installation: the plan is cautious and the evidence is incomplete."
        }
    }
}
