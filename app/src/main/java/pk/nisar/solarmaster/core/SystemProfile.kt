package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.Store

/** Grid loss and return levels of the inverter, per "AC Input Range" setting. */
data class GridLimits(
    val upsLow: Double = 170.0, val upsBack: Double = 180.0,
    val appLow: Double = 90.0, val appBack: Double = 100.0,
    val highOff: Double = 280.0, val highBack: Double = 270.0
)

/**
 * Everything that describes the owner's equipment. Defaults are the owner's values today (Phoenix TX-2500 x2, Inverex Yukon 3.2 kW);
 * every one is editable so new batteries or a new inverter need new values, not a new app. Maker's voltages and current are 0 = "not entered".
 */
data class SystemProfile(
    // battery
    val battType: String = "Tubular flooded", val capAh: Double = 230.0, val battV: Double = 12.0, val series: Int = 2,
    val installed: String = "2026-08", val reservePct: Double = 45.0,
    val makerBulk: Double = 0.0, val makerFloat: Double = 0.0, val makerEqual: Double = 0.0, val makerMaxChgA: Double = 0.0,
    /** The owner's own limits (not the maker's): never charge above [ownerMaxChgA]; the normal ("base") current is [baseChgA]. 0 = not set. */
    val ownerMaxChgA: Double = 0.0, val baseChgA: Double = 0.0,
    /** The maker's end-of-discharge (low-voltage) point for the bank, V; 0 = not entered. */
    val makerLowV: Double = 0.0,
    // inverter
    val ratedW: Double = 3200.0, val overloadPct: Double = 110.0, val overloadSec: Double = 10.0,
    val overload2Pct: Double = 150.0, val overload2Sec: Double = 5.0,
    val pvMaxW: Double = 4000.0, val pvMinV: Double = 120.0, val pvMaxV: Double = 450.0, val pvOcV: Double = 500.0,
    val maxChgA: Double = 80.0, val cutoffMinV: Double = 21.0, val cutoffMaxV: Double = 24.0,
    val warnLowV: Double = 22.0, val warnHighLoadV: Double = 21.0, val highCutV: Double = 33.0,
    val grid: GridLimits = GridLimits(),
    /** "health" = battery health first (default); "units" = fewest grid units first. */
    val goal: String = "health"
) {
    val bankV: Double get() = battV * series
    val bankWh: Double get() = bankV * capAh
    val isFlooded: Boolean get() = battType.contains("flooded", true) || battType.contains("tubular", true)

    /** Highest charging current to allow: the maker's figure, else 20% of capacity. */
    val chargeCeilingA: Double get() = listOf(makerMaxChgA, ownerMaxChgA).filter { it > 0 }.minOrNull() ?: (capAh * 0.20)
    /** Normal charging current: 10% of capacity, never above the ceiling. */
    val chargeTargetA: Double get() = minOf(if (baseChgA > 0) baseChgA else capAh * 0.10, chargeCeilingA)
    /** The "Solar voltage high" alert sits 15 V under the absolute maximum, the critical one 5 V under. */
    val pvAlertV: Double get() = pvOcV - 15.0
    val pvCriticalV: Double get() = pvOcV - 5.0

    fun signature(): String = "$battType|$capAh|$installed"

    companion object {
        private fun f(k: String, d: Double, get: (String, Float) -> Float) = get("sp_$k", d.toFloat()).toDouble()

        fun load(get: (String, Float) -> Float, gets: (String, String) -> String): SystemProfile {
            val d = SystemProfile()
            return SystemProfile(
                battType = gets("sp_batt_type", d.battType), capAh = f("cap_ah", d.capAh, get), battV = f("batt_v", d.battV, get),
                series = f("series", d.series.toDouble(), get).toInt().coerceAtLeast(1), installed = gets("sp_installed", d.installed),
                reservePct = f("reserve", d.reservePct, get),
                makerBulk = f("m_bulk", 0.0, get), makerFloat = f("m_float", 0.0, get), makerEqual = f("m_equal", 0.0, get), makerMaxChgA = f("m_maxchg", 0.0, get), ownerMaxChgA = f("owner_maxchg", 40.0, get), baseChgA = f("base_chg", 10.0, get), makerLowV = f("m_low", 0.0, get),
                ratedW = get("capacity_w", d.ratedW.toFloat()).toDouble(),
                overloadPct = f("ov_pct", d.overloadPct, get), overloadSec = f("ov_sec", d.overloadSec, get),
                overload2Pct = f("ov2_pct", d.overload2Pct, get), overload2Sec = f("ov2_sec", d.overload2Sec, get),
                pvMaxW = f("pv_max_w", d.pvMaxW, get), pvMinV = f("pv_min_v", d.pvMinV, get), pvMaxV = f("pv_max_v", d.pvMaxV, get), pvOcV = f("pv_oc_v", d.pvOcV, get),
                maxChgA = f("max_chg", d.maxChgA, get), cutoffMinV = f("cut_min", d.cutoffMinV, get), cutoffMaxV = f("cut_max", d.cutoffMaxV, get),
                warnLowV = f("warn_low", d.warnLowV, get), warnHighLoadV = f("warn_hi", d.warnHighLoadV, get), highCutV = f("high_cut", d.highCutV, get),
                grid = GridLimits(f("g_ups_low", 170.0, get), f("g_ups_back", 180.0, get), f("g_app_low", 90.0, get), f("g_app_back", 100.0, get),
                    f("g_high_off", 280.0, get), f("g_high_back", 270.0, get)),
                goal = gets("sp_goal", d.goal)
            )
        }

        fun current(): SystemProfile = if (!Store.ready) SystemProfile() else load({ k, d -> Store.f(k, d) }, { k, d -> Store.s(k, d) })

        /**
         * Call when the battery section is shown or used. When type, capacity or install date changed, the health trend starts
         * again from today and the owner is asked to confirm the maker's voltages again.
         */
        fun syncSignature() {
            if (!Store.ready) return
            val sig = current().signature()
            val old = Store.s("sp_battery_sig", "")
            if (old == sig) return
            Store.set("sp_battery_sig", sig)
            if (old.isNotEmpty()) {
                Store.set("sp_battery_epoch", java.time.LocalDate.now().toString())
                Store.set("sp_confirm_needed", true)
            }
        }

        /** First day to count for the battery health trend (the day the battery data was last reset). */
        fun healthSince(): String = if (Store.ready) Store.s("sp_battery_epoch", "") else ""
    }
}
