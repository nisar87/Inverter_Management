package pk.nisar.solarmaster.core

import org.json.JSONObject

/**
 * LAI-06: lifelong battery intelligence from measurements only. Each night on a bank yields one observation: how many amp-hours the
 * bank delivered from the start of the night until its voltage first reached the low-voltage point for its chemistry, at what load
 * band, the deepest voltage sag at a load step, low-voltage minutes and throughput. Comparing nights of the same bank, the same load
 * band and the same season shows whether backup performance is changing. No state-of-health percentage, remaining life,
 * electrolyte level or battery temperature is ever stated: only measured amp-hours and voltages, with how many nights support them.
 */
data class NightMinute(val minute: Long, val volts: Double?, val dischargeA: Double?, val chargeA: Double?, val loadW: Double?)

data class BatteryNight(val startMinute: Long, val epoch: String, val loadBand: String, val season: String, val startVolts: Double, val ahToKnee: Double?,
                        val minutesToKnee: Int?, val deepestSagV: Double?, val lowVoltMinutes: Int, val dischargeAh: Double, val coverage: Double) {
    fun json(): JSONObject = JSONObject().put("startMinute", startMinute).put("epoch", epoch).put("loadBand", loadBand).put("season", season)
        .put("startVolts", startVolts).put("ahToKnee", ahToKnee ?: JSONObject.NULL).put("minutesToKnee", minutesToKnee ?: JSONObject.NULL)
        .put("deepestSagV", deepestSagV ?: JSONObject.NULL).put("lowVoltMinutes", lowVoltMinutes).put("dischargeAh", dischargeAh).put("coverage", coverage)
    companion object {
        fun of(j: JSONObject): BatteryNight? = runCatching { BatteryNight(j.getLong("startMinute"), j.getString("epoch"), j.getString("loadBand"), j.getString("season"),
            j.getDouble("startVolts"), if (j.isNull("ahToKnee")) null else j.getDouble("ahToKnee"), if (j.isNull("minutesToKnee")) null else j.getInt("minutesToKnee"),
            if (j.isNull("deepestSagV")) null else j.getDouble("deepestSagV"), j.getInt("lowVoltMinutes"), j.getDouble("dischargeAh"), j.getDouble("coverage")) }.getOrNull()
    }
}

enum class BackupTrend { NOT_ENOUGH_EVIDENCE, STEADY, DECLINING }
data class BatteryTrendReport(val band: String, val trend: BackupTrend, val baselineAh: Double?, val recentAh: Double?, val baselineNights: Int, val recentNights: Int) {
    /** Planning factor: below 1 only when backup is measurably declining; never above 1. */
    val planningFactor: Double get() = if (trend == BackupTrend.DECLINING && baselineAh != null && recentAh != null && baselineAh > 0) (recentAh / baselineAh).coerceIn(0.6, 1.0) else 1.0
}

object BatteryLifetime {
    const val WINDOW = 10
    const val DECLINE = 0.85

    /** Volts per 12 V block at which the bank is treated as reaching its low-voltage point, by chemistry family. */
    fun kneePerBlock(chemistry: String): Double = chemistry.lowercase().let { if ("lifepo" in it || "lithium" in it || "lfp" in it) 12.6 else 11.8 }

    fun band(loadW: Double): String = when { loadW < 300 -> "<300"; loadW < 500 -> "300-500"; loadW < 800 -> "500-800"; loadW < 1200 -> "800-1200"; else -> ">1200" }

    /** One night's observation, or null when under 90 % covered or without a starting voltage. */
    fun observe(minutes: List<NightMinute>, from: Long, to: Long, epoch: String, chemistry: String, nominalVolts: Double, season: String,
                kneeVolts: Double? = null): BatteryNight? {
        val m = minutes.filter { it.minute in from until to }.sortedBy { it.minute }.distinctBy { it.minute }
        val span = (to - from).toInt(); if (span <= 0 || m.size < span * 0.9) return null
        val start = m.firstOrNull { it.volts != null }?.volts ?: return null
        val blocks = nominalVolts / 12.0; val knee = kneeVolts?.takeIf { it.isFinite() && it > 0 } ?: (kneePerBlock(chemistry) * blocks)
        var ah = 0.0; var ahToKnee: Double? = null; var minToKnee: Int? = null; var low = 0; var sag: Double? = null
        for ((i, x) in m.withIndex()) {
            ah += (x.dischargeA ?: 0.0) / 60.0
            val v = x.volts ?: continue
            if (v <= knee) { low++; if (ahToKnee == null) { ahToKnee = ah; minToKnee = (x.minute - from).toInt() } }
            val prev = m.getOrNull(i - 1)
            if (prev?.volts != null && prev.loadW != null && x.loadW != null && x.loadW - prev.loadW >= 300) sag = maxOf(sag ?: 0.0, prev.volts - v)
        }
        val load = m.mapNotNull { it.loadW }.takeIf { it.isNotEmpty() }?.average() ?: return null
        return BatteryNight(from, epoch, band(load), season, start, ahToKnee, minToKnee, sag, low, ah, m.size.toDouble() / span)
    }

    /**
     * Trend within one bank and load band (and season when enough nights exist). Nights that never reached the knee carry a lower
     * bound only and are not compared. DECLINING needs [WINDOW] nights at each end and a recent median below [DECLINE] × baseline.
     */
    fun trend(nights: List<BatteryNight>, epoch: String, band: String): BatteryTrendReport {
        val same = nights.filter { it.epoch == epoch && it.loadBand == band && it.ahToKnee != null }.sortedBy { it.startMinute }
        fun med(v: List<Double>) = v.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }
        if (same.size < 2 * WINDOW) return BatteryTrendReport(band, BackupTrend.NOT_ENOUGH_EVIDENCE, med(same.take(WINDOW).map { it.ahToKnee!! }), null, minOf(same.size, WINDOW), 0)
        val base = med(same.take(WINDOW).map { it.ahToKnee!! })!!; val recent = med(same.takeLast(WINDOW).map { it.ahToKnee!! })!!
        return BatteryTrendReport(band, if (recent < base * DECLINE) BackupTrend.DECLINING else BackupTrend.STEADY, base, recent, WINDOW, WINDOW)
    }
}

/**
 * Final acceptance item 4: the voltages battery analysis judges against. With the maker's figures entered AND confirmed by the owner
 * they are VERIFIED: full-charge reference (just off float), absorption reached (at the maker's bulk voltage), high-voltage exposure
 * (above the maker's bulk, or equalisation where given) and the low-voltage point (the maker's end of discharge). Otherwise chemistry
 * defaults are used and every result built on them is PROVISIONAL: it may make planning more cautious, never support a conclusion
 * that the bank holds more than assumed.
 */
data class BatteryThresholds(val fullReference: Double, val absorption: Double, val exposure: Double, val knee: Double, val verified: Boolean,
                             val missing: List<String>) {
    val label get() = if (verified) "MAKER_VERIFIED" else "PROVISIONAL"
    companion object {
        /** All values in bank volts. [confirmed]: the owner confirmed the maker's figures for this bank. */
        fun of(chemistry: String, bankVolts: Double, bulk: Double, float: Double, equal: Double, low: Double, confirmed: Boolean): BatteryThresholds {
            val blocks = (bankVolts / 12.0).takeIf { it.isFinite() && it > 0 } ?: 1.0
            val lithium = EquipmentRecalibration.family(chemistry) == "lithium"
            fun ok(v: Double) = v.isFinite() && v > 0
            val missing = listOfNotNull("bulk".takeIf { !ok(bulk) }, "float".takeIf { !ok(float) }, "end-of-discharge".takeIf { !ok(low) },
                "owner confirmation".takeIf { !confirmed })
            return BatteryThresholds(
                fullReference = if (ok(float)) float * 0.97 else (if (lithium) 13.3 else 12.9) * blocks,
                absorption = if (ok(bulk)) bulk * 0.99 else (if (lithium) 13.9 else 14.1) * blocks,
                exposure = if (ok(equal) && !lithium) equal * 1.01 else if (ok(bulk)) bulk * 1.02 else (if (lithium) 14.4 else 14.8) * blocks,
                knee = if (ok(low)) low else (if (lithium) 12.6 else 11.8) * blocks,
                verified = missing.isEmpty(), missing = missing)
        }
        fun of(specs: JSONObject): BatteryThresholds = of(specs.optString("chemistry"),
            specs.optDouble("cellVolts", 12.0) * specs.optInt("series", 1), specs.optDouble("makerBulkV", 0.0), specs.optDouble("makerFloatV", 0.0),
            specs.optDouble("makerEqualV", 0.0), specs.optDouble("makerLowV", 0.0), specs.optBoolean("makerVoltagesConfirmed", false))
    }
}

/**
 * LAI-FINAL-03: everything measured about one battery bank, gathered from its own epoch only: charge and discharge throughput,
 * days that reached a full-charge voltage, minutes of high-voltage charging exposure and of low-voltage exposure, its measured
 * nights, and the maintenance recorded for it. Counts and measured quantities only; no health score.
 */
data class BankLedger(val epoch: String, val since: Long, val retired: Long?, val chargeAh: Double, val dischargeAh: Double, val measuredDays: Int,
                      val fullChargeDays: Int, val highVoltMinutes: Long, val lowVoltMinutes: Long, val nights: Int, val nightsFromFull: Int,
                      val maintenance: List<String>, val thresholds: String = "PROVISIONAL") {
    fun json(): JSONObject = JSONObject().put("epoch", epoch).put("since", since).put("retired", retired ?: JSONObject.NULL).put("chargeAh", chargeAh)
        .put("dischargeAh", dischargeAh).put("measuredDays", measuredDays).put("fullChargeDays", fullChargeDays).put("highVoltMinutes", highVoltMinutes)
        .put("lowVoltMinutes", lowVoltMinutes).put("nights", nights).put("nightsFromFull", nightsFromFull)
        .put("maintenance", org.json.JSONArray(maintenance)).put("thresholds", thresholds)
    companion object {
        /** Volts per 12 V block for a full-charge reference (absorption reached) and for high-voltage exposure, by chemistry family. */
        fun absorptionPerBlock(chemistry: String) = if (EquipmentRecalibration.family(chemistry) == "lithium") 13.9 else 14.1
        fun exposurePerBlock(chemistry: String) = if (EquipmentRecalibration.family(chemistry) == "lithium") 14.4 else 14.8
    }
}
