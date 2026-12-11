package pk.nisar.solarmaster.core

import org.json.JSONObject

/**
 * Item 6: what a plan predicted and what was later observed — never "the strategy worked". While switching is not commissioned
 * every plan is SIMULATED: nothing was executed, so an observation can check a prediction but can never confirm a strategy.
 * The reserve prediction is only comparable when the grid really was in the state the strategy assumed for the whole night;
 * the demand prediction does not depend on the strategy. Each record is bound to the installation, the inverter identity, the
 * authority that made it and its decision status; a record whose binding no longer matches is discarded, not scored.
 */
enum class DecisionStatus { SIMULATED, EXECUTED }
enum class GridDuringNight { OPEN_ALL, CLOSED_ALL, MIXED, UNKNOWN }

data class PlanBinding(val installation: String, val equipment: String?, val authority: String)

data class PlanRecord(val nightFrom: Long, val nightTo: Long, val strategy: Strategy, val predictedDawnLowPct: Double?, val predictedNightHighKwh: Double,
                      val binding: PlanBinding, val status: DecisionStatus, val madeAtMs: Long)

data class PlanOutcomeRecord(val plan: PlanRecord, val grid: GridDuringNight, val actualNightKwh: Double?, val actualDawnPct: Double?,
                             val demandWithinBand: Boolean?, val reserveComparable: Boolean, val reserveConservative: Boolean?, val note: String) {
    /** Always false while switching is simulated: an observation is never proof that the strategy was carried out. */
    val strategyExecuted: Boolean get() = plan.status == DecisionStatus.EXECUTED
}

object PlanOutcomes {
    /** Observed breaker state through the night from readings (epoch minutes, closed?); needs 90 % of minutes known. */
    fun gridDuring(readings: List<Pair<Long, Boolean?>>, fromMinute: Long, toMinute: Long): GridDuringNight {
        val known = readings.filter { it.first in fromMinute until toMinute && it.second != null }.distinctBy { it.first }
        if (toMinute <= fromMinute || known.size < (toMinute - fromMinute) * 0.9) return GridDuringNight.UNKNOWN
        return when { known.all { it.second == false } -> GridDuringNight.OPEN_ALL; known.all { it.second == true } -> GridDuringNight.CLOSED_ALL; else -> GridDuringNight.MIXED }
    }

    private fun assumed(s: Strategy) = when (s) { Strategy.GRID_ON -> GridDuringNight.CLOSED_ALL; Strategy.SOLAR_BATTERY_THROUGH_NIGHT -> GridDuringNight.OPEN_ALL
        Strategy.SOLAR_BATTERY_THEN_GRID -> null }

    /** Null when the record belongs to another installation, inverter or authority than [current]: such a record is discarded. */
    fun evaluate(p: PlanRecord, current: PlanBinding, grid: GridDuringNight, actualNightKwh: Double?, actualDawnPct: Double?): PlanOutcomeRecord? {
        if (p.binding.installation != current.installation || p.binding.equipment != current.equipment || p.binding.authority != current.authority) return null
        val demand = if (actualNightKwh == null) null else actualNightKwh <= p.predictedNightHighKwh * 1.05
        val comparable = assumed(p.strategy)?.let { it == grid } ?: false
        val conservative = if (!comparable || p.predictedDawnLowPct == null || actualDawnPct == null) null else actualDawnPct >= p.predictedDawnLowPct - 2.0
        val note = when {
            p.status == DecisionStatus.SIMULATED && !comparable -> "Simulation: the plan was not carried out and the grid was ${grid.name.lowercase().replace('_', ' ')}, so only the demand prediction is checked."
            p.status == DecisionStatus.SIMULATED -> "Simulation: the grid happened to be in the state this plan assumed; the reserve prediction is checked, the strategy itself was not carried out."
            else -> "Executed."
        }
        return PlanOutcomeRecord(p, grid, actualNightKwh, actualDawnPct, demand, comparable, conservative, note)
    }

    fun encode(p: PlanRecord): JSONObject = JSONObject().put("from", p.nightFrom).put("to", p.nightTo).put("strategy", p.strategy.name)
        .put("dawnLowPct", p.predictedDawnLowPct ?: JSONObject.NULL).put("nightHighKwh", p.predictedNightHighKwh)
        .put("installation", p.binding.installation).put("equipment", p.binding.equipment ?: JSONObject.NULL).put("authority", p.binding.authority)
        .put("status", p.status.name).put("madeAt", p.madeAtMs)

    fun decode(j: JSONObject): PlanRecord? = runCatching {
        PlanRecord(j.getLong("from"), j.getLong("to"), Strategy.valueOf(j.getString("strategy")), if (j.isNull("dawnLowPct")) null else j.getDouble("dawnLowPct"),
            j.getDouble("nightHighKwh"), PlanBinding(j.getString("installation"), if (j.isNull("equipment")) null else j.getString("equipment"), j.getString("authority")),
            DecisionStatus.valueOf(j.getString("status")), j.getLong("madeAt"))
    }.getOrNull()

    fun encode(o: PlanOutcomeRecord): JSONObject = encode(o.plan).put("grid", o.grid.name).put("actualNightKwh", o.actualNightKwh ?: JSONObject.NULL)
        .put("actualDawnPct", o.actualDawnPct ?: JSONObject.NULL).put("demandWithinBand", o.demandWithinBand ?: JSONObject.NULL)
        .put("reserveComparable", o.reserveComparable).put("reserveConservative", o.reserveConservative ?: JSONObject.NULL)
        .put("strategyExecuted", o.strategyExecuted).put("note", o.note)
}
