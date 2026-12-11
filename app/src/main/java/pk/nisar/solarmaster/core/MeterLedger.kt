package pk.nisar.solarmaster.core

import java.time.LocalDate

/**
 * Whole-house grid energy per physical meter, from the breaker's lifetime counter (hundredths of kWh).
 * The counter already includes the water pump, so nothing is added on top of it. All amounts are integers.
 * A change of meter is recorded with the counter value at that moment; a gap that spans a change with no boundary
 * reading is kept as "unassigned" and counted against the more used meter, never guessed.
 */
data class LedgerEvent(val counter: Long, val meter: Int, val date: LocalDate)       // one counter observation while [meter] was in use

data class MeterBudget(val usedHundredths: Long, val unassignedHundredths: Long)

object MeterLedger {
    const val TARGET_HUNDREDTHS = 17_000L      // 170 kWh operational allowance
    const val CEILING_HUNDREDTHS = 20_000L     // 200 kWh desired billed ceiling

    /**
     * Usage per meter between [from] (inclusive) and [to] (exclusive) by walking consecutive observations.
     * Each step goes to the meter that was in use at both ends; a step whose ends differ in meter is unassigned.
     * A counter that goes backwards (reset or replaced device) contributes nothing and is not a negative step.
     */
    fun usage(events: List<LedgerEvent>, from: LocalDate, to: LocalDate): Map<Int, MeterBudget> {
        val used = hashMapOf(0 to 0L, 1 to 0L)
        var unassigned = 0L
        val sorted = events
        for (i in 1 until sorted.size) {
            val a = sorted[i - 1]; val b = sorted[i]
            val step = b.counter - a.counter
            if (step < 0) continue
            if (b.date.isBefore(from) || !b.date.isBefore(to)) continue
            if (a.meter == b.meter) used[a.meter] = used.getValue(a.meter) + step else unassigned += step
        }
        return mapOf(0 to MeterBudget(used.getValue(0), 0), 1 to MeterBudget(used.getValue(1), 0)).mapValues { MeterBudget(it.value.usedHundredths, unassigned) }
    }

    /**
     * Remaining allowance: the smaller of what the planning window and the physical billing window leave.
     * [physicalStartUsed] is what the owner confirmed was already used on that meter at the start of the tracked window
     * (the second meter may have been used before the app started). Unassigned energy is charged to the meter in use.
     */
    fun remaining(planningUsed: Long, physicalUsed: Long, physicalStartUsed: Long, unassignedOnThis: Long, target: Long = TARGET_HUNDREDTHS): Long {
        val byPlan = target - planningUsed - unassignedOnThis
        val byBill = target - physicalStartUsed - physicalUsed - unassignedOnThis
        return minOf(byPlan, byBill).coerceAtLeast(0)
    }

    /** Whether a routine reconnect is allowed on this meter. Unknown baseline never counts as zero used. */
    fun reconnectAllowed(remainingHundredths: Long?, baselineKnown: Boolean): Boolean =
        baselineKnown && remainingHundredths != null && remainingHundredths > 0

    fun kwh(h: Long) = h / 100.0
}
