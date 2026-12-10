package pk.nisar.solarmaster.core

/**
 * Why the breaker is open, as far as the evidence shows. Only an opening that this controller itself commanded and confirmed is
 * ordinary; everything else is an exception that the app never resolves by closing the breaker.
 */
enum class OpenCause {
    /** This controller commanded OFF, the breaker's own read-back confirmed it, and it has been observed open ever since. */
    CONTROLLER_CONFIRMED,
    /** Observed closed, then observed open, with no confirmed controller command in between: a person, the Tuya app, a timer or a trip. */
    EXTERNAL_UNEXPLAINED,
    /** The breaker reports a fault/trip bit, or a protection event is suspected. */
    TRIP_SUSPECTED,
    /** Observation was lost while the utility supply was positively observed absent, and the breaker came back open. */
    POWER_RESTORE,
    /** Not enough evidence: first reading after start-up, an observation gap, or unreadable history. */
    UNKNOWN
}

/**
 * Facts that only supervised commissioning can establish. Until then every value is false and the matching interlocks hold.
 * They are not settings the app can change by itself.
 */
data class CommissioningFacts(
    /** Re-energising grid-only loads (the pump motor) after an opening has been checked by a qualified person. */
    val motorRestartVerified: Boolean = false,
    /** A recovery policy for closing after a confirmed utility outage has been approved. */
    val recoveryPolicyApproved: Boolean = false
) {
    companion object { val NONE = CommissioningFacts() }
}

/**
 * Everything a single breaker command must re-check at the moment it could be sent. `null` always means "not known" and holds.
 * The same evidence applies to automatic and manual commands: an owner's request is not permission to skip a protection.
 */
data class InterlockEvidence(
    val authorityCurrent: Boolean?,
    val intentGenerationCurrent: Boolean?,
    val breakerClosed: Boolean?,
    val breakerAgeSec: Long?,
    val faultBits: Long?,
    val prepaidOn: Boolean?,
    val prepaidKwh: Double?,
    val openCause: OpenCause,
    val externalLoadW: Double?,
    val pumpEvidence: PumpEvidence,
    val otherCommandUnresolved: Boolean?,
    val remainingHundredths: Long?,
    val baselineKnown: Boolean,
    val minutesSinceSwitch: Int?,
    val transitionsLastHour: Int?,
    val clockTrusted: Boolean?,
    /** Active power the breaker reports while it also reports itself open. */
    val measuredW: Double? = null,
    val commissioning: CommissioningFacts = CommissioningFacts.NONE
)

/**
 * The last gate before a breaker command. Pure: no clock, network or storage. An empty list means no interlock objects;
 * it never means the command was sent or that the breaker obeyed.
 */
object CommandInterlocks {
    /** Reasons that need the owner's attention rather than simply waiting. */
    val SAFETY = setOf(
        "BREAKER_FAULT", "FAULT_STATE_UNKNOWN", "PREPAID_STATE_UNKNOWN", "PREPAID_LOW", "UNRESOLVED_COMMAND", "COMMAND_STATE_UNKNOWN",
        "EVIDENCE_CONTRADICTORY", "MOTOR_RESTART_UNVERIFIED", "RECOVERY_NOT_COMMISSIONED", "CLOCK_UNTRUSTED", "METER_LOCKED"
    ) + OpenCause.values().filter { it != OpenCause.CONTROLLER_CONFIRMED }.map { "OPEN_CAUSE_" + it.name }

    /** Above this the breaker is plainly carrying load, which contradicts a report that it is open. */
    const val CONTRADICTION_W = 50.0
    const val PREPAID_MIN_KWH = 10.0

    fun check(on: Boolean, e: InterlockEvidence, p: Policy = Policy()): List<String> {
        val out = ArrayList<String>()
        if (e.authorityCurrent != true) out += "AUTHORITY_NOT_CURRENT"
        if (e.intentGenerationCurrent != true) out += "INTENT_GENERATION_STALE"
        val fresh = e.breakerClosed != null && e.breakerAgeSec != null && e.breakerAgeSec in 0..p.maxDataAgeSec
        if (!fresh) out += "BREAKER_STATE_UNKNOWN"
        else if (e.breakerClosed == on) out += "ALREADY_IN_STATE"
        when {
            e.faultBits == null -> out += "FAULT_STATE_UNKNOWN"
            e.faultBits != 0L -> out += "BREAKER_FAULT"
        }
        if (e.prepaidOn == null || (e.prepaidOn && (e.prepaidKwh == null || !e.prepaidKwh.isFinite()))) out += "PREPAID_STATE_UNKNOWN"
        else if (on && e.prepaidOn && e.prepaidKwh!! < PREPAID_MIN_KWH) out += "PREPAID_LOW"
        when (e.otherCommandUnresolved) {
            null -> out += "COMMAND_STATE_UNKNOWN"
            true -> out += "UNRESOLVED_COMMAND"
            false -> Unit
        }
        if (e.clockTrusted != true) out += "CLOCK_UNTRUSTED"
        if (e.minutesSinceSwitch != null && e.minutesSinceSwitch < p.dwellMin) out += "DWELL"
        when {
            e.transitionsLastHour == null -> out += "TRANSITION_STATE_UNKNOWN"
            e.transitionsLastHour >= p.maxTransitionsPerHour -> out += "TRANSITION_LIMIT"
        }
        if (e.breakerClosed == false && e.measuredW != null && (!e.measuredW.isFinite() || e.measuredW > CONTRADICTION_W))
            out += "EVIDENCE_CONTRADICTORY"
        if (on) {
            when (e.openCause) {
                OpenCause.CONTROLLER_CONFIRMED -> Unit
                OpenCause.POWER_RESTORE -> if (!e.commissioning.recoveryPolicyApproved) out += "RECOVERY_NOT_COMMISSIONED"
                else -> out += "OPEN_CAUSE_" + e.openCause.name
            }
            // Closing re-energises grid-only loads such as the pump motor.
            if (!e.commissioning.motorRestartVerified) out += "MOTOR_RESTART_UNVERIFIED"
            if (!MeterLedger.reconnectAllowed(e.remainingHundredths, e.baselineKnown)) out += "METER_LOCKED"
        } else {
            val known = e.externalLoadW != null && e.externalLoadW.isFinite() && e.externalLoadW >= 0
            if (!known) out += "EXTERNAL_LOAD_UNKNOWN"
            else if (e.externalLoadW!! >= p.heavyExternalW) out += "HEAVY_LOAD_ACTIVE"
            if (e.pumpEvidence != PumpEvidence.CLEAR) out += "PUMP_EVIDENCE_" + e.pumpEvidence.name
        }
        return out
    }

    /** Combines a policy decision with the interlocks. A request that any interlock objects to is not a request. */
    fun apply(d: Decision, e: InterlockEvidence, p: Policy = Policy()): Decision {
        val on = when (d.action) { Action.REQUEST_ON -> true; Action.REQUEST_OFF -> false; else -> return d }
        val blocks = check(on, e, p)
        if (blocks.isEmpty()) return d
        val safety = blocks.any { it in SAFETY }
        return Decision(if (safety) Action.ALERT_ONLY else Action.HOLD, listOf("INTERLOCK") + blocks.map { "IL_$it" } + d.reasons, false)
    }
}

/**
 * Classifies an opening at the moment it is first observed. The result is kept until the breaker is observed closed again,
 * so a later reading cannot launder an unexplained opening into an ordinary one.
 */
object OpenCauseClassifier {
    /** Longest silence that still counts as continuous observation of the breaker. */
    const val CONTINUOUS_MS = 180_000L

    fun classify(
        nowMs: Long,
        faultBits: Long?,
        lastClosedSeenAtMs: Long?,
        controllerOffConfirmedAtMs: Long?,
        utilityLossObservedDuringGap: Boolean?
    ): OpenCause {
        if (faultBits == null) return OpenCause.UNKNOWN
        if (faultBits != 0L) return OpenCause.TRIP_SUSPECTED
        if (controllerOffConfirmedAtMs != null && controllerOffConfirmedAtMs <= nowMs &&
            (lastClosedSeenAtMs == null || lastClosedSeenAtMs <= controllerOffConfirmedAtMs)) return OpenCause.CONTROLLER_CONFIRMED
        if (lastClosedSeenAtMs == null || lastClosedSeenAtMs > nowMs) return OpenCause.UNKNOWN
        val gap = nowMs - lastClosedSeenAtMs
        if (gap <= CONTINUOUS_MS) return OpenCause.EXTERNAL_UNEXPLAINED
        return if (utilityLossObservedDuringGap == true) OpenCause.POWER_RESTORE else OpenCause.UNKNOWN
    }
}

/**
 * Detects wall-clock steps by comparing them with a monotonic clock, and remembers the newest wall time across restarts.
 * After a step (or a rollback found at start-up) the clock is untrusted for [QUARANTINE_MS] of monotonic time.
 */
class ClockIntegrity(private var persistedWallMs: Long? = null, private val maxDriftMs: Long = 120_000L) {
    companion object {
        const val QUARANTINE_MS = 30 * 60_000L
        /** 2026-01-01T00:00Z. A wall clock earlier than this is plainly wrong. */
        const val PLAUSIBLE_FROM_MS = 1_767_225_600_000L
    }
    private var lastWall: Long? = null
    private var lastMono: Long? = null
    private var untrustedUntilMono: Long? = null

    /** Records one observation; returns whether the wall clock can be trusted now. */
    @Synchronized fun observe(wallMs: Long, monoMs: Long): Boolean {
        val w = lastWall; val m = lastMono
        if (w != null && m != null) {
            val drift = (wallMs - w) - (monoMs - m)
            if (monoMs < m || kotlin.math.abs(drift) > maxDriftMs) untrustedUntilMono = monoMs + QUARANTINE_MS
        } else {
            val persisted = persistedWallMs
            if (persisted != null && wallMs < persisted - 60_000L) untrustedUntilMono = monoMs + QUARANTINE_MS
        }
        lastWall = wallMs; lastMono = monoMs
        if (persistedWallMs == null || wallMs > persistedWallMs!!) persistedWallMs = wallMs
        val until = untrustedUntilMono
        return wallMs >= PLAUSIBLE_FROM_MS && (until == null || monoMs >= until)
    }

    /** Newest wall time seen; persist it so a rollback while the app was stopped is caught at the next start. */
    @Synchronized fun newestWallMs(): Long? = persistedWallMs
}
