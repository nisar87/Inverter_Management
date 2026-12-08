package pk.nisar.solarmaster.core

import java.time.LocalDate

/** Plain-words text for every reason code the decision engine can give. */
object Reasons {
    val text = mapOf(
        "BREAKER_FAULT" to "The breaker reports a fault or trip. The app will not close it.",
        "PREPAID_LOW" to "The prepaid balance on the breaker is low.",
        "BREAKER_STATE_UNKNOWN" to "The breaker position is not known right now.",
        "MANUAL_ON" to "You chose Keep ON, so the grid stays on.",
        "MANUAL_OFF" to "You chose Keep OFF, so the grid stays off.",
        "METER_LOCKED" to "The active meter has no allowance left, or its starting reading is not entered.",
        "EXTERNAL_LOAD_UNKNOWN" to "The app cannot tell whether the pump is running, so it keeps the grid on.",
        "HEAVY_LOAD_ACTIVE" to "A large load outside the inverter looks active, so the grid stays on.",
        "DATA_STALE" to "The inverter data is old or incomplete, so nothing is decided.",
        "DWELL" to "The grid changed a few minutes ago. Waiting before changing again.",
        "TRANSITION_LIMIT" to "Too many grid changes in the last hour. Waiting.",
        "SOLAR_NOT_SUFFICIENT" to "Solar is not enough to carry the house yet.",
        "RESERVE_LOW" to "The battery reserve is below the level you set.",
        "WAITING_FOR_STABLE_SUN" to "Solar looks good, but it has not held for long enough.",
        "SOLAR_SUFFICIENT" to "Solar can carry the house and the battery is ready.",
        "SOLAR_IN_BAND" to "Solar is between the on and off levels. Keeping things as they are.",
        "RESERVE_NEEDED" to "The battery reserve is low, so the grid is needed.",
        "LOW_SOLAR" to "Solar has stayed low while the house draws on the battery, so the grid is needed.",
        "LOW_SOLAR_NO_DEFICIT" to "Solar is low, but the battery is not being drawn down much, so the grid is not needed yet.",
        "PUMP_EVIDENCE_UNKNOWN" to "There is no reliable reading of the grid-only load, so the grid stays on to protect the pump.",
        "PUMP_EVIDENCE_NOT_CONFIRMED" to "The two energy meters are not confirmed as the same installation, so the pump cannot be ruled out.",
        "PUMP_EVIDENCE_STALE" to "The pump check is out of date, so the grid stays on.",
        "PUMP_EVIDENCE_PUMP_ACTIVE" to "The pump looks active, so the grid stays on.",
        "LINK_NOT_CONFIRMED" to "This phone is linked to a server that has not confirmed it just now, so nothing is decided here.",
        "NOT_CONTROLLER" to "Another phone is the controller, or none is, so this phone does not decide.",
        "SERVER_APPROVAL_REFUSED" to "The server did not approve this action just now, so it is held.",
        "PUMP_EVIDENCE_TRAINING_MISSING" to "The pump has not been learned yet, so a small reading cannot rule it out and the grid stays on.",
        "PUMP_EVIDENCE_TRAINING_EXPIRED" to "The learned pump readings are out of date, so the grid stays on until they are refreshed.",
        "PUMP_EVIDENCE_AMBIGUOUS" to "The grid-only load matches neither the pump running nor the pump off, so the grid stays on.",
        "PUMP_EVIDENCE_CONFLICT" to "The measurements disagree about the pump, so the grid stays on.",
        "PUMP_EVIDENCE_PUMP_RECENT" to "The pump ran a few minutes ago and may start again, so the grid stays on.",
        "RESERVE_UNKNOWN" to "The battery reserve cannot be estimated right now, so the grid is left as it is.",
        "RESERVE_UNCERTAIN" to "The battery reserve estimate is too uncertain to switch the grid off.",
        "RESERVE_UNKNOWN_WAITING" to "The reserve is unknown and the battery is being used. Waiting to confirm before asking for the grid.",
        "RESERVE_UNKNOWN_DISCHARGING" to "The reserve is unknown and the battery keeps discharging, so the grid is needed.",
        "BATTERY_DRAWDOWN" to "The house keeps drawing on the battery even though solar is producing, so the grid is needed.",
        "EXCESSIVE_LOAD" to "Demand is higher than solar can carry and the battery is draining, so the grid is needed.",
        "WAITING_FOR_SUSTAINED_DEFICIT" to "Solar is low and the battery is being used, but it may be a passing cloud. Waiting to be sure."
    )
    fun explain(code: String) = text[code] ?: code
}

/** Tracks how long solar has stayed at or above a level, from the times it was sampled. */
class SolarBand(private val level: Double) {
    private var since: Long? = null
    private var last: Long? = null
    fun update(nowMs: Long, solarW: Double?): Int {
        val previous = last
        last = nowMs
        if (previous != null && (nowMs < previous || nowMs - previous > 180_000)) since = null
        if (solarW == null || !solarW.isFinite() || solarW < level) { since = null; return 0 }
        val s = since ?: nowMs.also { since = it }
        return ((nowMs - s) / 60_000L).toInt()
    }
}

/** Minutes a condition has held, from sample times. A gap, a clock step back or a missing reading restarts it. */
class ConditionBand {
    private var since: Long? = null
    private var last: Long? = null
    fun update(nowMs: Long, holds: Boolean?): Int {
        val previous = last
        last = nowMs
        if (previous != null && (nowMs < previous || nowMs - previous > 180_000)) since = null
        if (holds != true) { since = null; return 0 }
        val s = since ?: nowMs.also { since = it }
        return ((nowMs - s) / 60_000L).toInt()
    }
}

/** Ledger observations kept as text lines: counter|meter|date. */
object LedgerLog {
    private const val KEEP = 6000
    fun encode(e: LedgerEvent) = "${e.counter}|${e.meter}|${e.date}"
    fun decode(l: String): LedgerEvent? {
        val p = l.split("|"); if (p.size != 3) return null
        return try { LedgerEvent(p[0].toLong(), p[1].toInt(), LocalDate.parse(p[2])) } catch (e: Exception) { null }
    }
    fun parse(text: String) = text.lines().mapNotNull { if (it.isBlank()) null else decode(it) }

    /** Adds an observation unless the counter has not moved and the last one is less than an hour old. */
    fun append(text: String, e: LedgerEvent, nowMs: Long, lastMs: Long): String {
        val last = parse(text).lastOrNull()
        if (last != null && last.counter == e.counter && last.meter == e.meter && nowMs - lastMs < 3_600_000L) return text
        val lines = (text.lines().filter { it.isNotBlank() } + encode(e)).takeLast(KEEP)
        return lines.joinToString("\n")
    }
}

/** Remaining allowance of one meter from ledger lines and the owner's entered starting readings (hundredths of kWh used so far). */
object LedgerView {
    data class Meter(val usedHundredths: Long, val remainingHundredths: Long?, val baselineKnown: Boolean, val unassigned: Long)

    fun meter(meter: Int, events: List<LedgerEvent>, baseline: Long?, baselineDate: LocalDate?, today: LocalDate): Meter {
        val monthStart = today.withDayOfMonth(1)
        val tracked = MeterLedger.usage(events, baselineDate ?: monthStart, today.plusDays(1))[meter] ?: MeterBudget(0, 0)
        val known = baseline != null && baselineDate != null
        if (!known) return Meter(tracked.usedHundredths, null, false, tracked.unassignedHundredths)
        val planning = MeterLedger.usage(events, monthStart, today.plusDays(1))[meter] ?: MeterBudget(0, 0)
        // The month may have started before tracking did; then the entered figure stands in for the missing part (never less than used).
        val planningUsed = if (baselineDate!!.isAfter(monthStart)) planning.usedHundredths + baseline!! else planning.usedHundredths
        val rem = MeterLedger.remaining(planningUsed, tracked.usedHundredths, baseline!!, tracked.unassignedHundredths)
        return Meter(baseline + tracked.usedHundredths, rem, true, tracked.unassignedHundredths)
    }
}
