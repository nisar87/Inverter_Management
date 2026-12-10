package pk.nisar.solarmaster.core

/**
 * GAP-07 / AUD-10: the owner's explicit, audited exception to the meter budget, for one meter, for a short time, up to a ceiling no
 * higher than the 200 kWh billed ceiling. It changes only the budget check of the owner's own manual ON (Keep ON or a manual request);
 * automatic decisions never use it, and it never bypasses any other protection (motor restart, open cause, dwell, faults, reserve).
 */
data class BudgetException(val id: String, val meter: Int, val upToHundredths: Long, val reason: String,
                           val openedAtMs: Long, val expiresAtMs: Long, val closed: Boolean = false) {
    fun active(meter: Int, nowMs: Long) = !closed && this.meter == meter && nowMs >= openedAtMs && nowMs < expiresAtMs
}

object BudgetExceptions {
    const val MAX_DURATION_MS = 48 * 3_600_000L

    fun valid(e: BudgetException): Boolean = Regex("^[A-Za-z0-9_-]{8,64}$").matches(e.id) && e.meter in 0..1 &&
        e.upToHundredths in (MeterLedger.TARGET_HUNDREDTHS + 1)..MeterLedger.CEILING_HUNDREDTHS &&
        e.reason.isNotBlank() && e.reason.length <= 200 && e.expiresAtMs - e.openedAtMs in 1..MAX_DURATION_MS

    /** The exception in force for [meter] now, if any; the most recently opened wins, and a closed one never counts. */
    fun inForce(all: List<BudgetException>, meter: Int, nowMs: Long): BudgetException? =
        all.filter { valid(it) && it.active(meter, nowMs) }.maxByOrNull { it.openedAtMs }
}
