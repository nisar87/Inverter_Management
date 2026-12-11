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
    val commissioning: CommissioningFacts = CommissioningFacts.NONE,
    /** Lower bound of the battery reserve estimate (CP1-03); opening the breaker needs it known and above the requirement. */
    val reserveLowPct: Double? = null,
    /** Dynamic reserve requirement; never below the policy level. */
    val reserveRequiredPct: Double? = null,
    /** Minutes the battery, from its lower-bound level down to the runway floor, can carry the observed load alone. */
    val runwayMin: Int? = null,
    /** GAP-07: remaining allowance under the owner's budget exception; present only for the owner's own manual ON. */
    val exceptionRemainingHundredths: Long? = null
)

/** CP1-03: how long the battery alone can carry [loadW] from [lowPct] down to [floorPct]; null when anything is unknown. */
object Runway {
    fun minutes(lowPct: Double?, floorPct: Double, bankWh: Double?, loadW: Double?): Int? {
        if (lowPct == null || bankWh == null || loadW == null || !lowPct.isFinite() || !bankWh.isFinite() || !loadW.isFinite()) return null
        if (bankWh <= 0 || loadW < 0 || lowPct !in 0.0..100.0) return null
        val usableWh = (lowPct - floorPct).coerceAtLeast(0.0) / 100.0 * bankWh
        if (loadW < 1.0) return if (usableWh > 0) Int.MAX_VALUE else 0
        return (usableWh / loadW * 60.0).coerceAtMost(Int.MAX_VALUE.toDouble()).toInt()
    }
}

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
        // CP1-03: an unknown time since the last change is not "long ago".
        when {
            e.minutesSinceSwitch == null -> out += "DWELL_UNKNOWN"
            e.minutesSinceSwitch < p.dwellMin -> out += "DWELL"
        }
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
            if (!MeterLedger.reconnectAllowed(e.remainingHundredths, e.baselineKnown) &&
                !MeterLedger.reconnectAllowed(e.exceptionRemainingHundredths, e.baselineKnown)) out += "METER_LOCKED"
        } else {
            val known = e.externalLoadW != null && e.externalLoadW.isFinite() && e.externalLoadW >= 0
            if (!known) out += "EXTERNAL_LOAD_UNKNOWN"
            else if (e.externalLoadW!! >= p.heavyExternalW) out += "HEAVY_LOAD_ACTIVE"
            if (e.pumpEvidence != PumpEvidence.CLEAR) out += "PUMP_EVIDENCE_" + e.pumpEvidence.name
            // CP1-03: opening leaves the battery carrying the house. Manual and automatic requests alike need the reserve and the
            // runway positively known and sufficient.
            val need = maxOf(p.reservePct, e.reserveRequiredPct?.takeIf { it.isFinite() } ?: 0.0).coerceAtMost(100.0)
            when {
                e.reserveLowPct == null || !e.reserveLowPct.isFinite() || e.reserveLowPct !in 0.0..100.0 -> out += "RESERVE_UNKNOWN"
                e.reserveLowPct < need -> out += "RESERVE_LOW"
            }
            when {
                e.runwayMin == null -> out += "RUNWAY_UNKNOWN"
                e.runwayMin < p.minRunwayMin -> out += "RUNWAY_SHORT"
            }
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

/**
 * CP1-03: the breaker's observed history, bound to one installation scope and one breaker identity. Pure; the caller persists
 * [encode]. Observation is continuous only while readings arrive at most [CONTINUOUS_MS] apart on a clock that never runs backwards;
 * across any gap the open cause becomes UNKNOWN (never carried over), a change of position counts as a change at the moment it is seen,
 * and dwell and transition counts are unknown until the record again covers the period they need.
 */
data class BreakerRecord(
    val scope: String,
    val lastSeenMs: Long? = null,
    val lastClosed: Boolean? = null,
    val continuousSinceMs: Long? = null,
    val transitionsMs: List<Long> = emptyList(),
    val openCause: OpenCause? = null,
    val lastClosedSeenMs: Long? = null
) {
    companion object {
        const val CONTINUOUS_MS = 180_000L
        private const val KEEP_MS = 2 * 3_600_000L

        fun decode(text: String): BreakerRecord? = runCatching {
            val f = text.split("|")
            if (f.size != 7) return null
            fun l(i: Int) = f[i].ifEmpty { null }?.toLong()
            val scope = String(f[0].chunked(2).map { it.toInt(16).toByte() }.toByteArray(), Charsets.UTF_8)
            BreakerRecord(scope, l(1), f[2].ifEmpty { null }?.toBooleanStrict(), l(3),
                f[4].split(",").filter { it.isNotEmpty() }.map { it.toLong() }, f[5].ifEmpty { null }?.let { OpenCause.valueOf(it) }, l(6))
        }.getOrNull()

        /** The record for [scope]: a stored record for any other installation or breaker is discarded, never reused. */
        fun load(text: String, scope: String): BreakerRecord = decode(text)?.takeIf { it.scope == scope } ?: BreakerRecord(scope)
    }

    fun encode() = listOf(scope.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }, lastSeenMs ?: "", lastClosed ?: "", continuousSinceMs ?: "", transitionsMs.joinToString(","),
        openCause?.name ?: "", lastClosedSeenMs ?: "").joinToString("|")

    /** One reading of the breaker at [atMs]. A missing reading changes nothing: the gap simply grows. */
    fun observe(atMs: Long, closed: Boolean?, faultBits: Long?, controllerOffConfirmedAtMs: Long? = null): BreakerRecord {
        if (closed == null) return this
        val prev = lastSeenMs
        if (prev != null && atMs == prev && closed == lastClosed) return this
        val continuous = prev != null && atMs > prev && atMs - prev <= CONTINUOUS_MS
        val changed = lastClosed != null && lastClosed != closed
        val since = if (continuous) continuousSinceMs ?: atMs else atMs
        val trans = (if (changed) transitionsMs + atMs else transitionsMs).filter { it in (atMs - KEEP_MS)..atMs }
        val closedSeen = if (closed) atMs else lastClosedSeenMs?.takeIf { it <= atMs }
        val cause = when {
            closed -> null
            faultBits != null && faultBits != 0L -> OpenCause.TRIP_SUSPECTED
            // Across a gap nothing earlier is trusted: the opening's cause is unknown until seen closed again.
            !continuous -> OpenCause.UNKNOWN
            // Continuously open: keep the classification, which can only become more serious (see above).
            !changed && openCause != null -> openCause
            else -> OpenCauseClassifier.classify(atMs, faultBits, if (changed) prev else lastClosedSeenMs, controllerOffConfirmedAtMs, null)
        }
        return copy(lastSeenMs = atMs, lastClosed = closed, continuousSinceMs = since, transitionsMs = trans, openCause = cause, lastClosedSeenMs = closedSeen)
    }

    private fun live(nowMs: Long) = lastSeenMs != null && nowMs >= lastSeenMs && nowMs - lastSeenMs <= CONTINUOUS_MS
    private fun coveredSince(nowMs: Long): Long? = continuousSinceMs?.takeIf { live(nowMs) }

    /** Minutes since the last change; when none is recorded, the minutes of continuous coverage, but only once that covers [dwellMin]. */
    fun minutesSinceSwitch(nowMs: Long, dwellMin: Int): Int? {
        val since = coveredSince(nowMs) ?: return null
        transitionsMs.lastOrNull()?.let { if (it <= nowMs) return ((nowMs - it) / 60_000L).toInt() }
        val covered = ((nowMs - since) / 60_000L).toInt()
        return covered.takeIf { it >= dwellMin }
    }

    /** Changes in the last hour, only while the record covers the whole hour continuously; otherwise unknown. */
    fun transitionsLastHour(nowMs: Long): Int? {
        val since = coveredSince(nowMs) ?: return null
        if (since > nowMs - 3_600_000L) return null
        return transitionsMs.count { it in (nowMs - 3_600_000L)..nowMs }
    }

    /** The open cause while observation is live; UNKNOWN once readings have stopped (a later opening could have been anything). */
    fun openCauseNow(nowMs: Long): OpenCause = if (lastClosed == false && live(nowMs)) openCause ?: OpenCause.UNKNOWN else OpenCause.UNKNOWN
}
