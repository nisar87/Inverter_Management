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
    val minutesSinceSwitch: Int?, val transitionsLastHour: Int,
    val commissioning: Commissioning,
    val deficitSustainedMin: Int = 0             // minutes solar has been low while the house really draws on the battery
)

data class Policy(
    val solarOffW: Double = 500.0, val solarOnW: Double = 400.0, val dwellMin: Int = 10,
    val maxTransitionsPerHour: Int = 2, val maxDataAgeSec: Long = 180,
    val reservePct: Double = 45.0, val heavyExternalW: Double = 1500.0,
    val minDeficitW: Double = 150.0, val deficitSustainedMin: Int = 5   // engineering defaults, to be validated in shadow mode
)

data class Decision(val action: Action, val reasons: List<String>, val actuate: Boolean)

/**
 * Pure policy: no network, no storage. Order: safety and data first, then the owner's intent (which is never cancelled
 * by sunshine, a pump stopping or the date), then heavy-load protection, then the meter budget, then battery, then cost.
 * "Hold" is always a valid answer. The command door runs its own checks again before anything is sent.
 */
object EnergyDecisionEngine {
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
            Intent.KEEP_ON -> return if (closed) d(Action.HOLD, "MANUAL_ON")
                else if (!budgetOk) d(Action.ALERT_ONLY, "MANUAL_ON", "METER_LOCKED")
                else d(Action.REQUEST_ON, "MANUAL_ON")
            Intent.KEEP_OFF -> return if (!closed) d(Action.HOLD, "MANUAL_OFF")
                else if (heavy) d(Action.ALERT_ONLY, "MANUAL_OFF", if (!externalKnown) "EXTERNAL_LOAD_UNKNOWN" else "HEAVY_LOAD_ACTIVE")
                else d(Action.REQUEST_OFF, "MANUAL_OFF")
            Intent.AUTO -> Unit
        }

        // Automatic control needs fresh inverter data and a full set of numbers.
        val fresh = s.inverterAgeSec != null && s.inverterAgeSec in 0..p.maxDataAgeSec
        if (!fresh || s.solarW == null || s.loadW == null || s.reservePct == null ||
            !s.solarW.isFinite() || s.solarW < 0 || !s.loadW.isFinite() || s.loadW < 0 || s.reservePct !in 0.0..100.0)
            return d(Action.HOLD, "DATA_STALE")
        if (s.minutesSinceSwitch != null && s.minutesSinceSwitch < p.dwellMin) return d(Action.HOLD, "DWELL")
        if (s.transitionsLastHour >= p.maxTransitionsPerHour) return d(Action.HOLD, "TRANSITION_LIMIT")

        if (closed) {
            // Grid is on. Candidate OFF only on a stable surplus with a safe reserve and no grid-only load.
            val surplus = s.solarW >= p.solarOffW && s.solarW >= s.loadW
            if (!surplus) return d(Action.HOLD, "SOLAR_NOT_SUFFICIENT")
            if (heavy) return d(Action.HOLD, if (!externalKnown) "EXTERNAL_LOAD_UNKNOWN" else "HEAVY_LOAD_ACTIVE")
            if (s.reservePct < p.reservePct) return d(Action.HOLD, "RESERVE_LOW")
            if (s.solarSustainedMin < p.dwellMin) return d(Action.HOLD, "WAITING_FOR_STABLE_SUN")
            return d(Action.REQUEST_OFF, "SOLAR_SUFFICIENT")
        } else {
            // Grid is off. Candidate ON on low sun or a low reserve; the meter must allow it.
            val reserveNeeded = s.reservePct < p.reservePct
            // Low PV alone is not a deficit: with a full battery and little demand the array is simply curtailed.
            val lowSolar = s.solarW <= p.solarOnW
            val deficit = lowSolar && s.loadW - s.solarW >= p.minDeficitW
            if (!reserveNeeded && !deficit) return d(Action.HOLD, if (lowSolar) "LOW_SOLAR_NO_DEFICIT" else "SOLAR_IN_BAND")
            if (!budgetOk) return d(Action.ALERT_ONLY, "METER_LOCKED")
            if (reserveNeeded) return d(Action.REQUEST_ON, "RESERVE_NEEDED")
            // A passing cloud must not bring the grid back: the shortfall has to persist.
            if (s.deficitSustainedMin < p.deficitSustainedMin) return d(Action.HOLD, "WAITING_FOR_SUSTAINED_DEFICIT")
            return d(Action.REQUEST_ON, "LOW_SOLAR")
        }
    }
}
