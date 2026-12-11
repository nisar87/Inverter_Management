package pk.nisar.solarmaster.core

/**
 * GAP-07 / AUD-10: the owner's explicit, audited exception to the meter budget, for one meter, for a short time, up to a ceiling no
 * higher than the 200 kWh billed ceiling. It changes only the budget check of the owner's own manual ON (Keep ON or a manual request);
 * automatic decisions never use it, and it never bypasses any other protection (motor restart, open cause, dwell, faults, reserve).
 */
data class BudgetException(val id: String, val meter: Int, val upToHundredths: Long, val reason: String,
                           val openedAtMs: Long, val expiresAtMs: Long, val closed: Boolean = false,
                           /** FINAL-06: the billing account bound to the meter, and the billing period, when it was opened. */
                           val accountEpoch: String? = null, val periodStart: String? = null) {
    fun active(meter: Int, nowMs: Long) = !closed && this.meter == meter && nowMs >= openedAtMs && nowMs < expiresAtMs
}

object BudgetExceptions {
    const val MAX_DURATION_MS = 48 * 3_600_000L

    fun valid(e: BudgetException): Boolean = Regex("^[A-Za-z0-9_-]{8,64}$").matches(e.id) && e.meter in 0..1 &&
        e.upToHundredths in (MeterLedger.TARGET_HUNDREDTHS + 1)..MeterLedger.CEILING_HUNDREDTHS &&
        e.reason.isNotBlank() && e.reason.length <= 200 && e.expiresAtMs - e.openedAtMs in 1..MAX_DURATION_MS

    /**
     * The exception in force for [meter] now, if any (FINAL-06). Only the most recently opened exception for the meter can count, so
     * closing it never brings an older one back. It must be for the account bound now and the current billing period, while the
     * clock is trusted, and it never counts again once seen expired or closed ([retired]), whatever the clock says later.
     */
    fun inForce(all: List<BudgetException>, meter: Int, nowMs: Long, account: String? = null, periodStart: String? = null,
                clockTrusted: Boolean = true, retired: Set<String> = emptySet()): BudgetException? {
        if (!clockTrusted) return null
        val latest = all.filter { valid(it) && it.meter == meter }.maxByOrNull { it.openedAtMs } ?: return null
        if (latest.id in retired || !latest.active(meter, nowMs)) return null
        if (latest.accountEpoch != account || (latest.periodStart != null && latest.periodStart != periodStart)) return null
        return latest
    }

    /** Ids that must never count again: closed, or already past their expiry. */
    fun newlyRetired(all: List<BudgetException>, nowMs: Long): Set<String> = all.filter { it.closed || nowMs >= it.expiresAtMs }.map { it.id }.toSet()
}
