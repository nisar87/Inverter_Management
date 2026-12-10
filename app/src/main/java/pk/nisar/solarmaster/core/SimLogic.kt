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
        "DWELL_UNKNOWN" to "When the grid last changed is not known yet. Waiting until it has been watched long enough.",
        "PLAN_GRID_ON" to "Tonight's plan keeps the grid on: the battery should not carry the night.",
        "PLAN_BATTERY_MARGIN" to "Tonight's plan would use the battery, but the reserve is not yet clearly above what the night needs.",
        "PLAN_SOLAR_BATTERY_THROUGH_NIGHT" to "Tonight's plan: the battery can safely carry the whole night.",
        "PLAN_SOLAR_BATTERY_THEN_GRID" to "Tonight's plan: use the battery down to the safe reserve, then the grid.",
        "HARVEST_NOT_LEARNED" to "Tomorrow's solar has not been learned from this site yet, so a safety margin is added.",
        "WEAK_HARVEST_TOMORROW" to "Tomorrow's learned solar may not cover tonight's demand, so more battery is kept.",
        "NIGHT_DEMAND_HIGH" to "Tonight's high learned demand sets the safe battery reserve.",
        "BANK_UNKNOWN" to "The battery size is not set, so a safety margin is added.",
        "NIGHT_DEMAND_UNQUALIFIED" to "Not enough complete nights have been recorded to know tonight's demand.",
        "DAWN_BELOW_FLOOR" to "On a high-demand night the battery could fall below its protected level before sunrise.",
        "BELOW_REQUIRED_RESERVE" to "The battery is below the reserve tonight's demand and tomorrow's learned solar call for.",
        "BUDGET_EXCEPTION" to "Allowed by your budget exception for this meter, up to its ceiling and until it expires.",
        "TRANSITION_STATE_UNKNOWN" to "Recent grid changes could not be counted. Waiting.",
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
        "WAITING_FOR_SUSTAINED_DEFICIT" to "Solar is low and the battery is being used, but it may be a passing cloud. Waiting to be sure.",
        "OPEN_CAUSE_EXTERNAL_UNEXPLAINED" to "The breaker was opened by something other than this app (a person, the Tuya app, a timer or a trip). The app will not close it; check it and close it yourself if it is safe.",
        "OPEN_CAUSE_TRIP_SUSPECTED" to "The breaker reports a fault, so it may have tripped. The app will never close it; have the cause checked.",
        "OPEN_CAUSE_UNKNOWN" to "The breaker is open and the app cannot tell why. It will not close it; check it yourself.",
        "OPEN_CAUSE_POWER_RESTORE" to "The breaker came back open after a supply cut. Closing it after an outage is not commissioned yet.",
        "INTERLOCK" to "A safety check held this action."
    )
    /** Command interlocks (see CommandInterlocks); decisions carry them with an "IL_" prefix. */
    val interlock = mapOf(
        "EVIDENCE_UNAVAILABLE" to "The safety evidence for this command could not be gathered, so nothing is sent.",
        "AUTHORITY_NOT_CURRENT" to "This phone is not the confirmed controller at this moment.",
        "INTENT_GENERATION_STALE" to "The owner's instruction changed or could not be confirmed, so the earlier decision is void.",
        "BREAKER_STATE_UNKNOWN" to "The breaker's current position is not freshly known.",
        "ALREADY_IN_STATE" to "The breaker is already in that position; nothing would be sent.",
        "FAULT_STATE_UNKNOWN" to "The breaker's fault status could not be read.",
        "BREAKER_FAULT" to "The breaker reports a fault or trip.",
        "PREPAID_STATE_UNKNOWN" to "The breaker's prepaid status could not be read.",
        "PREPAID_LOW" to "The breaker's prepaid balance is low.",
        "COMMAND_STATE_UNKNOWN" to "Earlier breaker commands could not be checked, so no new one is started.",
        "UNRESOLVED_COMMAND" to "An earlier breaker command was never confirmed. It must be reviewed first.",
        "CLOCK_UNTRUSTED" to "The phone's clock jumped or looks wrong, so timing limits cannot be trusted for a while.",
        "DWELL" to "The breaker changed a few minutes ago. Waiting before changing it again.",
        "DWELL_UNKNOWN" to "When the breaker last changed is not known yet. Waiting until the app has watched it long enough.",
        "RESERVE_UNKNOWN" to "The battery reserve is not known well enough to leave the house on battery.",
        "RESERVE_LOW" to "The battery reserve is below what is needed to leave the house on battery.",
        "RUNWAY_UNKNOWN" to "How long the battery could carry the house is not known.",
        "RUNWAY_SHORT" to "The battery could not carry the present load for long enough on its own.",
        "TRANSITION_STATE_UNKNOWN" to "Recent breaker changes could not be counted.",
        "TRANSITION_LIMIT" to "Too many breaker changes in the last hour.",
        "EVIDENCE_CONTRADICTORY" to "The breaker reports open but measures power flowing. The readings disagree.",
        "RECOVERY_NOT_COMMISSIONED" to "Closing the breaker after a supply cut has not been commissioned.",
        "MOTOR_RESTART_UNVERIFIED" to "Closing would restart grid-only loads such as the pump motor; that has not been checked by an electrician.",
        "METER_LOCKED" to "The active meter has no confirmed allowance left.",
        "EXTERNAL_LOAD_UNKNOWN" to "The grid-only load (such as the pump) is not known.",
        "HEAVY_LOAD_ACTIVE" to "A large grid-only load looks active."
    ) + OpenCause.values().filter { it != OpenCause.CONTROLLER_CONFIRMED }.associate { "OPEN_CAUSE_" + it.name to (text["OPEN_CAUSE_" + it.name] ?: it.name) } +
        PumpEvidence.values().filter { it != PumpEvidence.CLEAR }.associate { "PUMP_EVIDENCE_" + it.name to (text["PUMP_EVIDENCE_" + it.name] ?: it.name) }

    fun explain(code: String) = text[code] ?: (if (code.startsWith("IL_")) interlock[code.removePrefix("IL_")] else null) ?: code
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
