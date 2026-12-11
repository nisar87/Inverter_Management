package pk.nisar.solarmaster.core

enum class Intent { AUTO, KEEP_ON, KEEP_OFF }
enum class Commissioning { MANUAL_ONLY, SIMULATION, AUTO_ENABLED }
enum class Action { HOLD, REQUEST_ON, REQUEST_OFF, ALERT_ONLY }

data class Snapshot(
    val inverterAgeSec: Long?, val tuyaAgeSec: Long?,
    val breakerClosed: Boolean?,                 // reported position, null = unknown
    val solarW: Double?, val loadW: Double?,
    val reservePct: Double?,                     // estimated usable reserve, null = unknown
    val externalLoadW: Double?,                  // grid-only load such as the pump, null = unknown
    val remainingHundredths: Long?, val baselineKnown: Boolean,
    val faultOrTrip: Boolean, val prepaidLow: Boolean,
    val solarSustainedMin: Int,                  // minutes the current solar band has held
    val minutesSinceSwitch: Int?, val transitionsLastHour: Int?,
    val commissioning: Commissioning,
    val deficitSustainedMin: Int = 0,            // minutes the battery has really been drawn on (measured discharge, or low solar with demand)
    val batteryDischargeW: Double? = null,       // measured battery discharge power, null = not measured
    val shortfall: Shortfall = Shortfall.UNKNOWN,
    val reserveLowPct: Double? = null,           // lower bound of the reserve estimate; the estimate itself when absent
    val reserveUncertaintyPct: Double? = null,
    val reserveRequiredPct: Double? = null,      // dynamic requirement (night demand, forecast, battery condition); never below the policy level
    val pumpEvidence: PumpEvidence = PumpEvidence.UNKNOWN,  // disconnection needs CLEAR; the default is deliberately not
    val openCause: OpenCause = OpenCause.UNKNOWN,            // why an open breaker is open; only a confirmed controller opening is ordinary
    /** GAP-07: remaining allowance under the owner's budget exception for the active meter; null when none is in force. */
    val exceptionRemainingHundredths: Long? = null,
    /**
     * Item 5: the unified plan's strategy for the coming night, present only inside the planning window and only in Auto. It
     * changes what the engine prefers once every safety, data, dwell, load, pump and reserve gate has passed; it never relaxes one.
     */
    val plannedStrategy: Strategy? = null,
    /** Fresh PV string voltage; null = unknown. Below the inverter's tracking range the sun is not real (dawn, dusk, heavy cloud). */
    val pvVolt: Double? = null
)

data class Policy(
    val solarOffW: Double = 500.0, val solarOnW: Double = 400.0, val dwellMin: Int = 10,
    /** Lower end of the inverter's MPPT range (Inverex Yukon 3.2 kW datasheet: 120-450 V). */
    val pvMinV: Double = 120.0,
    val maxTransitionsPerHour: Int = 2, val maxDataAgeSec: Long = 180,
    val reservePct: Double = 45.0, val heavyExternalW: Double = 1500.0,
    val minDeficitW: Double = 150.0, val deficitSustainedMin: Int = 5, val minDischargeW: Double = 150.0,
    val maxReserveUncertaintyPct: Double = 25.0,  // engineering defaults, to be validated in shadow mode
    /** Opening the breaker leaves the battery carrying the whole house: it must be able to for at least this long at the observed load. */
    val minRunwayMin: Int = 120,
    /** Battery level treated as empty for the runway (the inverter's own cut-off sits below it). */
    val runwayFloorPct: Double = 20.0
)

data class Decision(val action: Action, val reasons: List<String>, val actuate: Boolean)

/**
 * Pure policy: no network, no storage. Order: safety and data first, then the owner's intent (which is never cancelled
 * by sunshine, a pump stopping or the date), then heavy-load protection, then the meter budget, then battery, then cost.
 * "Hold" is always a valid answer. The command door runs its own checks again before anything is sent.
 */
object EnergyDecisionEngine {
    /** A planned evening opening needs this much reserve above the requirement. */
    const val PLAN_MARGIN_PCT = 5.0
    /** Necessary, never sufficient: the command interlocks still decide whether a close may be sent (see [CommandInterlocks]). */
    fun reclosable(c: OpenCause) = c == OpenCause.CONTROLLER_CONFIRMED || c == OpenCause.POWER_RESTORE

    fun evaluate(s: Snapshot, intent: Intent, p: Policy = Policy()): Decision {
        fun d(a: Action, vararg r: String) = Decision(a, r.toList(), a != Action.HOLD && a != Action.ALERT_ONLY && s.commissioning == Commissioning.AUTO_ENABLED)

        if (s.faultOrTrip) return d(Action.ALERT_ONLY, "BREAKER_FAULT")                    // never reclose after a trip
        if (s.prepaidLow) return d(Action.ALERT_ONLY, "PREPAID_LOW")
        val breakerFresh = s.tuyaAgeSec != null && s.tuyaAgeSec in 0..p.maxDataAgeSec && s.breakerClosed != null
        if (!breakerFresh) return d(Action.HOLD, "BREAKER_STATE_UNKNOWN")
        val closed = s.breakerClosed == true
        val budgetOk = MeterLedger.reconnectAllowed(s.remainingHundredths, s.baselineKnown)
        val externalKnown = s.externalLoadW != null && s.externalLoadW.isFinite() && s.externalLoadW >= 0
        val heavy = !externalKnown || (s.externalLoadW ?: 0.0) >= p.heavyExternalW

        when (intent) {
            // Keep ON is the owner's standing wish, not permission to close a breaker that opened for an unexplained reason.
            Intent.KEEP_ON -> return if (closed) d(Action.HOLD, "MANUAL_ON")
                else if (!reclosable(s.openCause)) d(Action.ALERT_ONLY, "MANUAL_ON", "OPEN_CAUSE_" + s.openCause.name)
                else if (!budgetOk && s.baselineKnown && (s.exceptionRemainingHundredths ?: 0L) > 0L) d(Action.REQUEST_ON, "MANUAL_ON", "BUDGET_EXCEPTION")
                else if (!budgetOk) d(Action.ALERT_ONLY, "MANUAL_ON", "METER_LOCKED")
                else d(Action.REQUEST_ON, "MANUAL_ON")
            Intent.KEEP_OFF -> return if (!closed) d(Action.HOLD, "MANUAL_OFF")
                else if (heavy) d(Action.ALERT_ONLY, "MANUAL_OFF", if (!externalKnown) "EXTERNAL_LOAD_UNKNOWN" else "HEAVY_LOAD_ACTIVE")
                // The owner's request stands, but the same pump safeguard as Auto applies: execution is inhibited and says why.
                else if (s.pumpEvidence != PumpEvidence.CLEAR) d(Action.ALERT_ONLY, "MANUAL_OFF", "PUMP_EVIDENCE_" + s.pumpEvidence.name)
                else d(Action.REQUEST_OFF, "MANUAL_OFF")
            Intent.AUTO -> Unit
        }

        // Automatic control needs fresh inverter data and a full set of numbers.
        val fresh = s.inverterAgeSec != null && s.inverterAgeSec in 0..p.maxDataAgeSec
        if (!fresh || s.solarW == null || s.loadW == null ||
            !s.solarW.isFinite() || s.solarW < 0 || !s.loadW.isFinite() || s.loadW < 0)
            return d(Action.HOLD, "DATA_STALE")
        // A reserve that is missing, out of range or too uncertain is not treated as "fine": estimates use their lower bound.
        val reserveOk = s.reservePct != null && s.reservePct in 0.0..100.0
        val low = s.reserveLowPct?.takeIf { it in 0.0..100.0 && reserveOk && it <= s.reservePct!! } ?: s.reservePct.takeIf { reserveOk }
        val uncertain = s.reserveUncertaintyPct != null && (!s.reserveUncertaintyPct.isFinite() || s.reserveUncertaintyPct > p.maxReserveUncertaintyPct)
        val needPct = maxOf(p.reservePct, s.reserveRequiredPct?.takeIf { it.isFinite() } ?: 0.0).coerceAtMost(100.0)
        val draining = s.batteryDischargeW != null && s.batteryDischargeW.isFinite() && s.batteryDischargeW >= p.minDischargeW
        // CP1-03: missing switch history is not "no recent switch".
        if (s.minutesSinceSwitch == null) return d(Action.HOLD, "DWELL_UNKNOWN")
        if (s.minutesSinceSwitch < p.dwellMin) return d(Action.HOLD, "DWELL")
        if (s.transitionsLastHour == null) return d(Action.HOLD, "TRANSITION_STATE_UNKNOWN")
        if (s.transitionsLastHour >= p.maxTransitionsPerHour) return d(Action.HOLD, "TRANSITION_LIMIT")

        if (closed) {
            // Grid is on. Candidate OFF only on a stable surplus with a safe reserve and no grid-only load.
            val surplus = s.solarW >= p.solarOffW && s.solarW >= s.loadW && (s.pvVolt == null || s.pvVolt >= p.pvMinV)
            // The plan may move the evening onto the battery: only a battery strategy, with the same gates as a surplus opening,
            // and with a margin above the requirement so the grid is not closed again moments later.
            val planBattery = s.plannedStrategy == Strategy.SOLAR_BATTERY_THROUGH_NIGHT || s.plannedStrategy == Strategy.SOLAR_BATTERY_THEN_GRID
            if (!surplus && !planBattery) return d(Action.HOLD, if (s.plannedStrategy == Strategy.GRID_ON) "PLAN_GRID_ON" else "SOLAR_NOT_SUFFICIENT")
            if (heavy) return d(Action.HOLD, if (!externalKnown) "EXTERNAL_LOAD_UNKNOWN" else "HEAVY_LOAD_ACTIVE")
            // Positive evidence that the pump is not running is required, not merely the absence of a heavy reading.
            if (s.pumpEvidence != PumpEvidence.CLEAR) return d(Action.HOLD, "PUMP_EVIDENCE_" + s.pumpEvidence.name)
            if (!reserveOk || low == null) return d(Action.HOLD, "RESERVE_UNKNOWN")
            if (uncertain) return d(Action.HOLD, "RESERVE_UNCERTAIN")
            if (low < needPct) return d(Action.HOLD, "RESERVE_LOW")
            if (!surplus) {
                if (low < needPct + PLAN_MARGIN_PCT) return d(Action.HOLD, "PLAN_BATTERY_MARGIN")
                return d(Action.REQUEST_OFF, "PLAN_" + s.plannedStrategy!!.name)
            }
            if (s.solarSustainedMin < p.dwellMin) return d(Action.HOLD, "WAITING_FOR_STABLE_SUN")
            return d(Action.REQUEST_OFF, "SOLAR_SUFFICIENT")
        } else {
            // An opening this controller did not command and confirm is never treated as ordinary: report it, do not close it.
            if (!reclosable(s.openCause)) return d(Action.ALERT_ONLY, "OPEN_CAUSE_" + s.openCause.name)
            // Grid is off. Candidate ON on low sun or a low reserve; the meter must allow it.
            val reserveNeeded = reserveOk && low != null && low < needPct
            // Low PV alone is not a deficit: with a full battery and little demand the array is simply curtailed.
            val lowSolar = s.solarW <= p.solarOnW
            // Real drawdown counts at any solar level: a house heavier than the array is a deficit even at 1.5 kW of PV.
            val deficit = draining || (lowSolar && s.loadW - s.solarW >= p.minDeficitW)
            if (!reserveOk && !(draining && s.deficitSustainedMin >= p.deficitSustainedMin))
                return d(Action.HOLD, if (deficit) "RESERVE_UNKNOWN_WAITING" else "RESERVE_UNKNOWN")
            if (!reserveNeeded && !deficit) return d(Action.HOLD, if (lowSolar) "LOW_SOLAR_NO_DEFICIT" else "SOLAR_IN_BAND")
            if (!budgetOk) return d(Action.ALERT_ONLY, "METER_LOCKED")
            if (reserveNeeded) return d(Action.REQUEST_ON, "RESERVE_NEEDED")
            // A battery plan carries the night on the battery while the reserve stays above the requirement (and is certain enough);
            // the requirement itself already includes tonight's high demand. Grid-on plans keep the existing behaviour.
            if ((s.plannedStrategy == Strategy.SOLAR_BATTERY_THROUGH_NIGHT || s.plannedStrategy == Strategy.SOLAR_BATTERY_THEN_GRID) &&
                reserveOk && low != null && !uncertain && low >= needPct) return d(Action.HOLD, "PLAN_" + s.plannedStrategy.name)
            // A passing cloud must not bring the grid back: the shortfall has to persist.
            if (s.shortfall == Shortfall.PASSING_CLOUD || s.deficitSustainedMin < p.deficitSustainedMin) return d(Action.HOLD, "WAITING_FOR_SUSTAINED_DEFICIT")
            if (!reserveOk) return d(Action.REQUEST_ON, "RESERVE_UNKNOWN_DISCHARGING")
            return d(Action.REQUEST_ON, when {
                s.shortfall == Shortfall.EXCESSIVE_LOAD -> "EXCESSIVE_LOAD"
                !lowSolar -> "BATTERY_DRAWDOWN"
                else -> "LOW_SOLAR"
            })
        }
    }
}
