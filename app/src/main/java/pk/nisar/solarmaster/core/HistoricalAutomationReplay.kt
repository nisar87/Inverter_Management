package pk.nisar.solarmaster.core

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Legacy inverter history has no trustworthy historical breaker state, pump evidence or reserve anchor.
 * These are measured channels only; the reported SOC is deliberately not an input. */
data class ReplayMinute(
    val minute: Long, val solarW: Double?, val loadW: Double?,
    val batteryV: Double?, val chargeA: Double?, val dischargeA: Double?
)

data class HistoricalReplayRequest(val minute: Long, val action: Action, val reason: String,
    val solarW: Double, val loadW: Double)

data class HistoricalReplayReport(
    val from: LocalDate, val through: LocalDate, val expectedMinutes: Int, val pairedMinutes: Int,
    val dischargeMinutes: Int, val largestMissingRun: Int, val expectedChecks: Int, val observedChecks: Int,
    val stableSolarChecks: Int, val sustainedDeficitChecks: Int, val evidenceHolds: Int,
    val scenarioSegments: Int, val scenarioOn: Int, val scenarioOff: Int,
    val scenarioReasons: Map<String, Int>, val recentScenarioRequests: List<HistoricalReplayRequest>,
    val assumedReservePct: Double, val requiredReservePct: Double
) {
    val coveragePct: Double get() = pairedMinutes * 100.0 / expectedMinutes
}

/**
 * Replays the existing pure decision policy at two-minute timestamps, with no I/O, no command path
 * and no commissioning parameter. Never reconstruct real breaker events from AC voltage, reported SOC,
 * a current meter allowance, or today's pump training.
 *
 * Evidence-only: missing historical control inputs remain unknown; evaluate the actual policy.
 * Scenario: a separate policy exercise with a fixed hypothetical reserve, healthy available grid,
 * known safe pump state, and sufficient fixed meter allowance. Each contiguous run starts with an
 * assumed closed breaker and no prior transitions. A gap ends that exercise; no time or state is
 * inferred across it. Recorded PV/load/discharge are not counterfactual measurements after a request.
 * Do not infer energy savings, real operating durations or live readiness from these results.
 */
object HistoricalAutomationReplay {
    const val MAX_DAYS = 30L
    const val ASSUMED_RESERVE = 80.0
    const val ASSUMED_ALLOWANCE = 10_000L
    private const val MAX_RECENT_REQUESTS = 12
    private data class Point(val solar: Double, val load: Double, val discharge: Double?)
    private fun watts(value: Double?, max: Double) = value?.takeIf { it.isFinite() && it in 0.0..max }
    private fun point(s: ReplayMinute, pvMaxW: Double, loadMaxW: Double, bankV: Double): Point? {
        val solar = watts(s.solarW, pvMaxW) ?: return null
        val load = watts(s.loadW, loadMaxW) ?: return null
        val v = s.batteryV?.takeIf { it.isFinite() && it in bankV * 0.7..bankV * 1.5 }
        val c = watts(s.chargeA, 500.0)
        val d = watts(s.dischargeA, 500.0)
        val discharge = if (v != null && c != null && d != null && !(c > 2 && d > 2)) v * d else null
        return Point(solar, load, discharge)
    }

    fun analyze(samples: List<ReplayMinute>, from: LocalDate, through: LocalDate, today: LocalDate,
                pvMaxW: Double, loadMaxW: Double, bankV: Double): HistoricalReplayReport? {
        val days = ChronoUnit.DAYS.between(from, through) + 1
        if (days !in 1L..MAX_DAYS || !through.isBefore(today) ||
            pvMaxW !in 1.0..150_000.0 || loadMaxW !in 1.0..150_000.0 || bankV !in 6.0..120.0) return null
        val start = MeterAccounting.startOf(from) / 60_000
        val end = MeterAccounting.startOf(through.plusDays(1)) / 60_000
        val expected = (end - start).toInt()
        if (expected <= 0) return null
        // Duplicate timestamps are ambiguous, regardless of ordering or identical values.
        val points = samples.asSequence().filter { it.minute in start until end }.groupBy { it.minute }
            .mapValues { (_, rows) -> rows.singleOrNull()?.let { point(it, pvMaxW, loadMaxW, bankV) } }
        val policy = Policy()
        var solarBand = SolarBand(policy.solarOffW)
        var deficitBand = ConditionBand()
        val peaks = ArrayDeque<Pair<Long, Double>>()
        val switches = ArrayDeque<Long>()
        var lastSwitch: Long? = null
        var inSegment = false
        var closed = true
        var paired = 0; var dc = 0; var gap = 0; var maxGap = 0
        var checks = 0; var stable = 0; var deficit = 0; var holds = 0
        var segments = 0; var on = 0; var off = 0
        val reasons = linkedMapOf<String, Int>()
        val recent = ArrayDeque<HistoricalReplayRequest>()

        for (minute in start until end) {
            val x = points[minute]
            if (x == null) {
                gap++
                maxGap = maxOf(gap, maxGap)
                // Even an intervening unscheduled minute with missing evidence breaks continuity.
                inSegment = false
                continue
            }
            gap = 0
            paired++
            if (x.discharge != null) dc++
            if ((minute - start) % 2L != 0L) continue
            val now = minute * 60_000L
            checks++
            if (!inSegment) {
                inSegment = true
                segments++
                solarBand = SolarBand(policy.solarOffW)
                deficitBand = ConditionBand()
                peaks.clear(); switches.clear()
                lastSwitch = null
                closed = true
            }
            val sunMin = solarBand.update(now, x.solar)
            val deficitMin = deficitBand.update(now, (x.discharge != null && x.discharge >= policy.minDischargeW) ||
                (x.solar <= policy.solarOnW && x.load - x.solar >= policy.minDeficitW))
            peaks.addLast(now to x.solar)
            while (peaks.isNotEmpty() && now - peaks.first().first > 15 * 60_000L) peaks.removeFirst()
            while (switches.isNotEmpty() && now - switches.first() >= 3_600_000L) switches.removeFirst()
            if (x.solar >= policy.solarOffW && x.solar >= x.load && sunMin >= policy.dwellMin) stable++
            if (deficitMin >= policy.deficitSustainedMin) deficit++
            val actualEvidence = Snapshot(
                inverterAgeSec = 0, tuyaAgeSec = null, breakerClosed = null,
                solarW = x.solar, loadW = x.load, reservePct = null, externalLoadW = null,
                remainingHundredths = null, baselineKnown = false, faultOrTrip = false, prepaidLow = false,
                solarSustainedMin = sunMin, minutesSinceSwitch = null, transitionsLastHour = 0,
                commissioning = Commissioning.SIMULATION, deficitSustainedMin = deficitMin,
                batteryDischargeW = x.discharge, shortfall = ShortfallClassifier.classify(
                    x.solar, x.load, x.discharge, peaks.maxOfOrNull { it.second }, deficitMin, policy),
                pumpEvidence = PumpEvidence.UNKNOWN
            )
            // False fault/prepaid flags here do not establish health: unknown breaker position blocks the policy.
            val evidence = EnergyDecisionEngine.evaluate(actualEvidence, Intent.AUTO, policy)
            check(!evidence.actuate && evidence.action == Action.HOLD)
            holds++
            val scenario = actualEvidence.copy(
                tuyaAgeSec = 0, breakerClosed = closed, reservePct = ASSUMED_RESERVE,
                reserveLowPct = ASSUMED_RESERVE, reserveUncertaintyPct = 0.0,
                reserveRequiredPct = policy.reservePct, externalLoadW = 0.0,
                remainingHundredths = ASSUMED_ALLOWANCE, baselineKnown = true,
                // Scenario assumption, like the reserve above: the scenario breaker starts settled, with no change before the segment.
                minutesSinceSwitch = lastSwitch?.let { ((now - it) / 60_000L).toInt() } ?: Int.MAX_VALUE,
                transitionsLastHour = switches.size, pumpEvidence = PumpEvidence.CLEAR,
                // The scenario breaker starts closed; any opening in it is the replay's own controller decision.
                openCause = OpenCause.CONTROLLER_CONFIRMED
            )
            val d = EnergyDecisionEngine.evaluate(scenario, Intent.AUTO, policy)
            check(!d.actuate)
            val reason = d.reasons.firstOrNull() ?: "UNKNOWN"
            reasons[reason] = (reasons[reason] ?: 0) + 1
            if (d.action == Action.REQUEST_ON || d.action == Action.REQUEST_OFF) {
                val requestedClosed = d.action == Action.REQUEST_ON
                if (requestedClosed != closed) {
                    if (requestedClosed) on++ else off++
                    closed = requestedClosed
                    lastSwitch = now
                    switches.addLast(now)
                    recent.addLast(HistoricalReplayRequest(minute, d.action, reason, x.solar, x.load))
                    if (recent.size > MAX_RECENT_REQUESTS) recent.removeFirst()
                }
            }
        }
        return HistoricalReplayReport(from, through, expected, paired, dc, maxGap, (expected + 1) / 2, checks,
            stable, deficit, holds, segments, on, off, reasons.toMap(), recent.toList(),
            ASSUMED_RESERVE, policy.reservePct)
    }
}
