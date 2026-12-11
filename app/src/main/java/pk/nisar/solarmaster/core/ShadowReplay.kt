package pk.nisar.solarmaster.core

/** One recorded moment. Nulls mean "not measured", exactly as the live controller would see them. */
data class ReplaySample(
    val tMs: Long, val solarW: Double?, val loadW: Double?, val dischargeW: Double?, val reservePct: Double?,
    val reserveLowPct: Double? = reservePct, val reserveUncertaintyPct: Double? = 0.0, val requiredReservePct: Double? = null,
    val inverterAgeSec: Long? = 20, val breakerAgeSec: Long? = 20, val breakerClosed: Boolean? = true,
    val externalW: Double? = 0.0, val externalToleranceW: Double? = 100.0, val pumpConfirmed: Boolean = true,
    val minutesSincePumpEpisode: Int? = null, val remainingHundredths: Long? = 10_000,
    val pumpTraining: TrainingState = TrainingState.MISSING, val pumpPattern: Boolean? = null
)

data class ReplayStep(val sample: ReplaySample, val decision: Decision, val breakerClosed: Boolean?)
data class ReplayResult(val steps: List<ReplayStep>) {
    val requests get() = steps.filter { it.decision.action == Action.REQUEST_ON || it.decision.action == Action.REQUEST_OFF }
    val actuated get() = steps.count { it.decision.actuate }
    fun reasons() = steps.groupingBy { it.decision.reasons.firstOrNull() ?: "-" }.eachCount()
}

/**
 * Shadow-mode replay. Feeds recorded samples through the same pure policy and the same timing helpers the live
 * controller uses, and tracks what the breaker WOULD be doing, so a policy change can be judged on history before it
 * is trusted. Nothing here can send a command; the result must show no actuation unless commissioning allows it.
 */
object ShadowReplay {
    fun run(samples: List<ReplaySample>, intent: Intent = Intent.AUTO, policy: Policy = Policy(),
            mode: Commissioning = Commissioning.SIMULATION, startClosed: Boolean = true,
            // Replay assumption, stated explicitly: a replay that starts open treats that opening as the controller's own.
            // Openings made by the replay itself are always the controller's. Live operation classifies real openings instead.
            initialOpenCause: OpenCause = OpenCause.CONTROLLER_CONFIRMED,
            /** Scenario assumption: the replayed breaker had not changed for a long time before the first sample (CP1-03 makes it explicit). */
            settledBeforeStart: Boolean = true): ReplayResult {
        val solarBand = SolarBand(policy.solarOffW)
        val deficitBand = ConditionBand()
        val peaks = ArrayDeque<Pair<Long, Double>>()
        var closed = startClosed
        var lastSwitch: Long? = null
        val switches = ArrayDeque<Long>()
        val steps = ArrayList<ReplayStep>()
        for (s in samples) {
            while (switches.isNotEmpty() && s.tMs - switches.first() >= 3_600_000L) switches.removeFirst()
            val invFresh = s.inverterAgeSec != null && s.inverterAgeSec in 0..policy.maxDataAgeSec
            val sol = s.solarW.takeIf { invFresh }
            if (sol != null) { peaks.addLast(s.tMs to sol); while (peaks.first().first < s.tMs - 15 * 60_000L) peaks.removeFirst() }
            val draining = s.dischargeW != null && s.dischargeW >= policy.minDischargeW
            val deficitMin = deficitBand.update(s.tMs, if (!invFresh || s.solarW == null || s.loadW == null) null
                else draining || (s.solarW <= policy.solarOnW && s.loadW - s.solarW >= policy.minDeficitW))
            val shortfall = ShortfallClassifier.classify(s.solarW.takeIf { invFresh }, s.loadW.takeIf { invFresh }, s.dischargeW,
                peaks.maxOfOrNull { it.second }, deficitMin, policy)
            val pump = PumpProtection.evaluate(s.externalW, s.externalToleranceW, s.breakerAgeSec, s.pumpConfirmed, s.minutesSincePumpEpisode, s.pumpTraining, s.pumpPattern)
            val snap = Snapshot(
                inverterAgeSec = s.inverterAgeSec, tuyaAgeSec = s.breakerAgeSec, breakerClosed = if (s.breakerAgeSec == null) null else closed,
                solarW = s.solarW, loadW = s.loadW, reservePct = s.reservePct, externalLoadW = s.externalW,
                remainingHundredths = s.remainingHundredths, baselineKnown = s.remainingHundredths != null,
                faultOrTrip = false, prepaidLow = false, solarSustainedMin = solarBand.update(s.tMs, sol),
                minutesSinceSwitch = lastSwitch?.let { ((s.tMs - it) / 60_000L).toInt() } ?: Int.MAX_VALUE.takeIf { settledBeforeStart },
                transitionsLastHour = switches.size.takeIf { settledBeforeStart || lastSwitch != null },
                commissioning = mode, deficitSustainedMin = deficitMin, batteryDischargeW = s.dischargeW, shortfall = shortfall,
                reserveLowPct = s.reserveLowPct, reserveUncertaintyPct = s.reserveUncertaintyPct,
                reserveRequiredPct = s.requiredReservePct, pumpEvidence = pump,
                openCause = if (lastSwitch == null) initialOpenCause else OpenCause.CONTROLLER_CONFIRMED)
            val d = EnergyDecisionEngine.evaluate(snap, intent, policy)
            // The shadow breaker follows the request, as if the owner had accepted it: that is what "would have happened".
            when (d.action) {
                Action.REQUEST_OFF -> if (closed) { closed = false; lastSwitch = s.tMs; switches.addLast(s.tMs) }
                Action.REQUEST_ON -> if (!closed) { closed = true; lastSwitch = s.tMs; switches.addLast(s.tMs) }
                else -> Unit
            }
            steps.add(ReplayStep(s, d, if (s.breakerAgeSec == null) null else closed))
        }
        return ReplayResult(steps)
    }
}
