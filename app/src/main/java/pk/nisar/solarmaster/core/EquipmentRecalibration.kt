package pk.nisar.solarmaster.core

import org.json.JSONObject

/**
 * LAI-05: what an equipment change means for the intelligence. Three classes of knowledge:
 *  - general energy-management knowledge — always kept;
 *  - installation and household knowledge (demand, weather, site, meters, pump) — kept across equipment changes;
 *  - equipment-specific knowledge (capacity, efficiency, charging behaviour, learned hypotheses for that bank) — kept as history of
 *    the old epoch, NEVER transferred as fact to the new one.
 * A new battery bank gets conservative provisional parameters from physical calculation (its own nominal energy, a usable fraction
 * well below 1), progressively validated from its own measurements. Charging currents are never scaled from the old bank: until the
 * new bank's manufacturer limit is verified there is no charging recommendation at all.
 */
data class BatterySpec(val chemistry: String, val nominalVolts: Double, val capacityAh: Double, val makerMaxChargeA: Double?, val ownerVerified: Boolean) {
    val nominalWh get() = nominalVolts * capacityAh
    companion object { fun of(p: SystemProfile, verified: Boolean) = BatterySpec(p.battType, p.bankV, p.capAh, p.makerMaxChgA.takeIf { it > 0 }, verified) }
}

data class Recalibration(
    val capacityChanged: Boolean,
    val chemistryChanged: Boolean,
    /** Planning uses this share of nominal energy until the bank's own measurements validate more. */
    val provisionalUsableFraction: Double,
    /** Chemistry changed, or the manufacturer limits are not verified: the owner must confirm them before anything battery-specific is used. */
    val safetyValidationRequired: Boolean,
    /** Knowledge classes carried over; equipment-specific knowledge of the old bank is history only. */
    val transferable: Set<String>,
    val notes: List<String>,
) {
    /** Never derived from the old bank's currents. Null means: no charging recommendation until verified. */
    fun chargingLimitA(spec: BatterySpec): Double? = spec.makerMaxChargeA.takeIf { spec.ownerVerified && !safetyValidationRequired }
}

object EquipmentRecalibration {
    const val SAME_CHEMISTRY_FRACTION = 0.8
    const val NEW_CHEMISTRY_FRACTION = 0.7
    const val VALIDATED_FRACTION = 0.9
    const val NIGHTS_TO_VALIDATE = 10

    private fun family(chem: String) = chem.lowercase().let { when {
        "lithium" in it || "lifepo" in it || "lfp" in it || "li-ion" in it -> "lithium"
        "gel" in it || "agm" in it || "sealed" in it -> "sealed-lead-acid"
        "tubular" in it || "flooded" in it || "lead" in it -> "flooded-lead-acid"
        else -> it.trim() } }

    fun assess(old: BatterySpec?, new: BatterySpec): Recalibration {
        val chemistryChanged = old != null && family(old.chemistry) != family(new.chemistry)
        val capacityChanged = old != null && kotlin.math.abs(old.nominalWh - new.nominalWh) > 1.0
        val validation = chemistryChanged || !new.ownerVerified || new.makerMaxChargeA == null
        val notes = ArrayList<String>()
        if (capacityChanged) notes += "Planning now uses the new bank's own nominal energy (${"%.2f".format(new.nominalWh / 1000)} kWh), at a provisional usable share until measured."
        if (chemistryChanged) notes += "The chemistry changed: the old bank's limits, behaviour and learned hypotheses do not apply; manufacturer limits must be confirmed."
        if (new.makerMaxChargeA == null || !new.ownerVerified) notes += "No charging recommendation until the new bank's manufacturer charging limit is confirmed."
        return Recalibration(capacityChanged, chemistryChanged, if (chemistryChanged) NEW_CHEMISTRY_FRACTION else SAME_CHEMISTRY_FRACTION, validation,
            setOf("general", "household", "weather", "meters", "pump"), notes)
    }

    /**
     * Progressive validation: the provisional share is raised to [VALIDATED_FRACTION] only after the owner has verified the
     * specification AND [NIGHTS_TO_VALIDATE] comparable nights on this bank showed the reserve prediction to be conservative,
     * with none contradicting it. A contradicting night returns it to provisional.
     */
    fun usableFraction(learned: JSONObject, spec: BatterySpec, conservativeNights: Int, contradictingNights: Int, chemistryChanged: Boolean): Pair<Double, String> = when {
        contradictingNights > 0 -> (if (chemistryChanged) NEW_CHEMISTRY_FRACTION else SAME_CHEMISTRY_FRACTION) to "PROVISIONAL"
        spec.ownerVerified && conservativeNights >= NIGHTS_TO_VALIDATE -> VALIDATED_FRACTION to "VALIDATED"
        else -> (learned.optJSONObject("usableFraction")?.optDouble("value")?.takeIf { it.isFinite() && it in 0.5..VALIDATED_FRACTION }
            ?: if (chemistryChanged) NEW_CHEMISTRY_FRACTION else SAME_CHEMISTRY_FRACTION) to "PROVISIONAL"
    }
}
