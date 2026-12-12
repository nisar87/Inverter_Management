package pk.nisar.solarmaster.service

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.DecisionRow
import pk.nisar.solarmaster.data.db.History
import java.time.LocalDate

/**
 * Runs the decision engine on real observations every two minutes and records the answer and the reasons.
 * It always runs in SIMULATION: this build has no way to switch the breaker, so nothing is ever sent.
 */
object SimController {
    private val band = SolarBand(Policy().solarOffW)
    private val deficitBand = ConditionBand()
    private val solarPeaks = ArrayDeque<Pair<Long, Double>>()
    val latest = kotlinx.coroutines.flow.MutableStateFlow<Decision?>(null)
    /** FINAL-01: the unified plan of this tick (requirement, compared strategies, chosen one), from the same context. */
    val plan = kotlinx.coroutines.flow.MutableStateFlow<IntelligencePlan?>(null)
    @Volatile var lastPumpEvidence: PumpEvidence? = null; private set
    /** GAP-09: the single explanation of [latest], built from the same tick. */
    val brief = kotlinx.coroutines.flow.MutableStateFlow<DecisionBrief?>(null)
    @Volatile private var last = 0L
    /** Wall-clock steps make dwell and transition timing untrustworthy; the newest wall time survives restarts. */
    private val clock by lazy { ClockIntegrity(Store.l("clock_newest_wall_ms", -1).takeIf { it > 0 }) }
    @Volatile private var clockOk: Boolean? = null
    /** FINAL-06: whether the wall clock is trusted now (no recent jump or rollback). Unknown counts as not trusted. */
    fun clockTrusted(): Boolean = runCatching { clock.observe(System.currentTimeMillis(), pk.nisar.solarmaster.data.DeviceLinkRepository.monoClock()) }.getOrDefault(false)

    var intent: Intent
        get() = try { Intent.valueOf(Store.s("intent_mode", "AUTO")) } catch (e: Exception) { Intent.AUTO }
        set(v) { Store.set("intent_mode", v.name); Store.set("intent_since", System.currentTimeMillis()) }

    fun baseline(meter: Int): Long? = Store.l("ledger_base_$meter", -1).takeIf { it >= 0 }
    fun baselineDate(): LocalDate? = try { Store.s("ledger_base_date", "").takeIf { it.isNotEmpty() }?.let { LocalDate.parse(it) } } catch (e: Exception) { null }

    // GAP-20: meterView() had no callers and was removed.

    @Volatile private var lastAnomalies: Set<String> = emptySet()
    fun evaluate(force: Boolean = false): Decision? {
        if (!Store.ready) return null
        val now = System.currentTimeMillis()
        if (!force && now - last < 120_000L) return null
        last = now
        val st = Engine.status.value
        val b = TuyaMonitor.state.value
        val r = b.reading
        val breakerKnown = b.freshness in setOf(TuyaDecode.Freshness.FRESH, TuyaDecode.Freshness.UNCHANGED) &&
            b.readAt in 1..now && now - b.readAt <= 180_000 && r?.faultBits != null &&
            r.prepaidOn != null && (r.prepaidOn == false || r.prepaidKwh != null)
        val closed = if (breakerKnown) r?.closed else null
        val mono0 = pk.nisar.solarmaster.data.DeviceLinkRepository.monoClock()
        clockOk = clock.observe(now, mono0).also { clock.newestWallMs()?.let { w -> Store.quiet("clock_newest_wall_ms", w) } }
        val rec = observeBreaker(if (breakerKnown) b.readAt else null, closed, if (breakerKnown) r?.faultBits else null)
        val sinceSwitch = rec.minutesSinceSwitch(now, Policy().dwellMin)
        val perHour = rec.transitionsLastHour(now)
        // M01: decision anomalies, logged when they appear (not on every evaluation).
        val anomalies = buildSet { if (clockOk == false) add("clock"); if ((perHour ?: 0) > 4) add("frequent-switching"); if (!breakerKnown && b.readAt > 0 && now - b.readAt > 600_000) add("breaker-stale") }
        (anomalies - lastAnomalies).forEach { pk.nisar.solarmaster.core.Diag.warn(pk.nisar.solarmaster.core.DiagCat.DECISION, "anomaly.$it", ctx = mapOf("transitionsLastHour" to perHour)) }
        lastAnomalies = anomalies
        val meterState = pk.nisar.solarmaster.data.db.MeterRepository.state.value
        val remaining = meterState.active?.let { meterState.current(it, now) }
        val ageSec = st?.let { if (it.updateAgeMin !in 0..1440 || it.missing.isNotEmpty() || it.fetchedAt !in 1..now) null else it.updateAgeMin * 60 + (now - it.fetchedAt) / 1000 }
        val tuyaAge = if (!breakerKnown) null else (now - b.readAt) / 1000
        val base = Policy()
        val liveSolar = st?.observedPvW?.takeIf { ageSec != null && ageSec in 0..180 }
        val liveLoad = st?.observedLoadW?.takeIf { ageSec != null && ageSec in 0..180 }
        // The sustained test follows the real surplus (solar covering the load), not solar watts alone, so one dip in the load cannot count (audit M-8).
        val sustained = band.update(now, st?.pvWatt?.takeIf { ageSec != null && ageSec in 0..180 }?.let { w -> if (liveLoad != null && w < liveLoad) 0.0 else w })
        val fresh = ageSec != null && ageSec in 0..180
        val dischargeW = if (!fresh) null else st?.let { x ->
            val a = x.observedDischargeA; val v = x.observedBattV
            if (a != null && v != null && a in 0.0..500.0 && v in 5.0..80.0) a * v else null
        }
        // Real drawdown counts at any solar level; low solar with demand still counts when discharge is not measured.
        val deficitMin = deficitBand.update(now, if (liveSolar == null || liveLoad == null) null
            else (dischargeW != null && dischargeW >= base.minDischargeW) || (liveSolar <= base.solarOnW && liveLoad - liveSolar >= base.minDeficitW))
        liveSolar?.let { solarPeaks.addLast(now to it) }
        while (solarPeaks.isNotEmpty() && now - solarPeaks.first().first > 15 * 60_000L) solarPeaks.removeFirst()
        val shortfall = ShortfallClassifier.classify(liveSolar, liveLoad, dischargeW, solarPeaks.maxOfOrNull { it.second }, deficitMin, base)
        val profile = SystemProfile.current()
        val est = pk.nisar.solarmaster.data.BatteryRepository.simulationEstimate(now)
        // Dynamic reserve from sunset, expected demand, tomorrow's forecast and recent battery stress.
        val site = pk.nisar.solarmaster.data.WeatherRepository.site()
        val zone = MeterAccounting.zone
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val sun = site?.let { SunTimes.of(today, it.latitude, it.longitude) }
        val nowLocal = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalTime()
        val minToSunset = sun?.let { java.time.Duration.between(nowLocal, it.second).toMinutes().toInt() }
        val minToSunrise = sun?.let { val m = java.time.Duration.between(nowLocal, it.first).toMinutes().toInt(); if (m > 0) m else m + 1440 }
        val predictions = pk.nisar.solarmaster.data.WeatherRepository.state.value.predictions
        // Pump protection: positive evidence only, from the confirmed load comparison.
        val ls = pk.nisar.solarmaster.data.LoadRepository.state.value
        val comparable = pk.nisar.solarmaster.data.LoadRepository.comparable() && ls.source == pk.nisar.solarmaster.data.Store.loadGeneration()
        val external = ls.external.takeIf { comparable }
        val pumpEvidence = PumpProtection.evaluate(external?.watts, external?.toleranceW, external?.let { (now - it.atMs) / 1000 }, comparable,
            // Any episode counts, including ones too short to display; an unreadable history leaves no episode time and is ruled out below.
            ls.lastEpisodeThroughMs?.let { ((now - it) / 60_000L).toInt().coerceAtLeast(0) },
            PumpProtection.trainingState(ls.trained && comparable, ls.trainedAtMs, now), ls.pattern.takeIf { comparable })
        val planIntent = pk.nisar.solarmaster.data.DeviceLinkRepository.let { r -> if (r.member) r.decisionIntent(r.monoClock()) ?: Intent.AUTO else intent }
        // FINAL-01: one source-bound planning context per tick. Learned harvest only (reference potential never stands in for it);
        // qualified night demand from completed nights (never a running average of daytime load).
        val night = pk.nisar.solarmaster.data.BatteryRepository.state.value.nightPlan?.demand
        fun learned(p: SolarPrediction?) = p?.harvestKwh?.takeIf { it.isFinite() && it >= 0 }
        val todayPrediction = predictions.firstOrNull { it.date == today }
        val tomorrowPrediction = predictions.firstOrNull { it.date == today.plusDays(1) }
        val producedToday = Store.days[today.toString()]?.pv
        val lowVolt = pk.nisar.solarmaster.data.BatteryRepository.state.value.days.takeLast(3).sumOf { it.lowVoltageMinutes }
        val meterNow = pk.nisar.solarmaster.data.db.MeterRepository.state.value
        val recovery = pk.nisar.solarmaster.data.ChargeRecoveryRepository.state.value?.let {
            RecoveryAdvice(it.phase != RecoveryPhase.WAITING && it.scenario.currentA != null, it.scenario.currentA, it.scenario.reason.name, null) }
        val ctxPlan = PlanningContext(now, night?.lowKwh, night?.typicalKwh, night?.highKwh, night?.let { (it.toMinute - it.fromMinute) / 60.0 },
            learned(tomorrowPrediction)?.let { tomorrowPrediction?.lowKwh ?: it }, learned(tomorrowPrediction),
            learned(todayPrediction)?.let { h -> producedToday?.let { (h - it).coerceAtLeast(0.0) } },
            est?.lowPct, est?.uncertaintyPct, profile.bankWh.takeIf { it > 0 }?.let { it * pk.nisar.solarmaster.data.EquipmentProfiles.usableShare.coerceIn(0.5, 1.0) },
            (0..1).map { meterNow.current(it, now) }, meterNow.active,
            marginalPaisaPerKwh = runCatching { pk.nisar.solarmaster.data.VerifiedCost.marginalPaisaPerKwh(meterNow.active, now) }.getOrNull(),
            pump = pumpEvidence, essentialLoadW = liveLoad, intent = planIntent, recovery = recovery,
            policy = Policy(pvMinV = profile.pvMinV, reservePct = profile.reservePct + (if (lowVolt > 0) DynamicReserve.STRESSED_BATTERY_MARGIN else 0.0) +
                pk.nisar.solarmaster.data.ExperienceRecall.plannerExtraReservePct()),
            demandCorrection = pk.nisar.solarmaster.data.ExperienceRecall.plannerCorrection(),
            // LAI-FINAL-01: the other validated principles for the equipment in force (neutral when none).
            adjust = pk.nisar.solarmaster.data.ExperienceRecall.plannerAdjustments())
        runCatching { pk.nisar.solarmaster.data.ExperienceRecall.refresh(ctxPlan, now) }
        val intelligence = IntelligenceEngine.plan(ctxPlan)
        pk.nisar.solarmaster.data.PlanOutcomeRepository.context(ctxPlan)
        plan.value = intelligence
        val required = ReserveRequirement(intelligence.requiredReservePct, intelligence.reserveReasons)
        val snap = Snapshot(
            inverterAgeSec = ageSec, tuyaAgeSec = tuyaAge, breakerClosed = closed,
            solarW = st?.observedPvW, loadW = st?.observedLoadW,
            reservePct = est?.percent,                 // scenario estimate from inverter current, simulation only
            externalLoadW = external?.watts,
            remainingHundredths = remaining, baselineKnown = remaining != null,
            faultOrTrip = (r?.faultBits ?: 0L) != 0L, prepaidLow = r?.prepaidOn == true && (r.prepaidKwh ?: 0.0) < 10.0,
            solarSustainedMin = sustained, minutesSinceSwitch = sinceSwitch, transitionsLastHour = perHour,
            commissioning = Commissioning.SIMULATION, deficitSustainedMin = deficitMin,
            batteryDischargeW = dischargeW, shortfall = shortfall, reserveLowPct = est?.lowPct, reserveUncertaintyPct = est?.uncertaintyPct,
            pumpEvidence = pumpEvidence,
            openCause = rec.openCauseNow(now),
            exceptionRemainingHundredths = exceptionRemaining(now),
            pvVolt = st?.pvVolt?.takeIf { fresh && it.isFinite() && it >= 0 }   // 0 V is kept: 0 V with real watts is a contradiction and must veto an OFF candidate (audit H-2)
        ).let { DecisionPipeline.snapshot(it, intelligence, planIntent, DecisionPipeline.inWindow(now, night?.fromMinute, night?.toMinute)) }
        lastRequiredPct = required.pct
        lastPumpEvidence = pumpEvidence
        lastLoadW = liveLoad
        // One membership rule for every entry point: a phone that joined an installation is never standalone, even when its
        // credential, keystore or connection is gone. Without a fresh server confirmation it holds.
        val repo = pk.nisar.solarmaster.data.DeviceLinkRepository
        val mono = repo.monoClock()
        val link = repo.state.value
        val policy = Policy(pvMinV = profile.pvMinV, reservePct = profile.reservePct)
        val d: Decision; val mode: Intent; val roleText: String
        if (repo.member) {
            val shared = repo.decisionIntent(mono)
            val role = link.role(mono)
            mode = shared ?: Intent.AUTO
            roleText = role.name
            d = when {
                shared == null -> Decision(Action.HOLD, listOf("LINK_NOT_CONFIRMED"), false)
                !repo.mayDecide(mono) -> Decision(Action.HOLD, listOf("NOT_CONTROLLER"), false)
                else -> DecisionPipeline.decide(snap, shared, policy,
                    scopedEvidence(now, mono, otherUnresolved = repo.gridCommandsUnresolved(mono), manual = shared == Intent.KEEP_ON)).let { e ->
                    // A request needs a live approval for this exact operation; the cached cycle approval is not enough.
                    if ((e.action == Action.REQUEST_ON || e.action == Action.REQUEST_OFF) && !repo.authorizeFor("sim:${now}:${e.action}", mono))
                        Decision(Action.HOLD, listOf("SERVER_APPROVAL_REFUSED") + e.reasons, false) else e
                }
            }
        } else {
            mode = repo.decisionIntent(mono) ?: Intent.AUTO; roleText = "STANDALONE"
            // A standalone phone has no grid request path at all (no server, no actuator), so no other command can be unresolved.
            d = DecisionPipeline.decide(snap, mode, policy, scopedEvidence(now, mono, otherUnresolved = false, manual = mode == Intent.KEEP_ON))
        }
        record(now, d, snap, mode, roleText)
        latest.value = d
        // GAP-09: the Home card is built from this very snapshot and decision, never recomputed elsewhere.
        brief.value = DecisionBriefs.build(d, snap, mode, policy, now, plan.value).let { b ->
            // LAI-14: whether tonight's plan rests on validated local knowledge, tested AI-derived knowledge, or incomplete evidence.
            runCatching { pk.nisar.solarmaster.data.IntelligenceOverview.basis() }.getOrNull()?.let { basis -> b.copy(plan = b.plan?.let { "$it $basis" }) } ?: b }
        runCatching { pk.nisar.solarmaster.data.PlanOutcomeRepository.tick(now, plan.value, est?.lowPct) }
        runCatching { pk.nisar.solarmaster.data.RetentionRepository.maybeRun(now) }
        runCatching { pk.nisar.solarmaster.data.ArchiveRepository.maybeRun(now) }
        return d
    }

    @Volatile private var lastRequiredPct: Double? = null
    @Volatile private var lastLoadW: Double? = null

    /**
     * CP1-03: the breaker record for the current evidence scope (installation membership and breaker identity). A record kept for
     * another installation or another breaker is discarded; readings are applied at their own reading time.
     */
    @Synchronized private fun observeBreaker(readAt: Long?, closed: Boolean?, faultBits: Long?): BreakerRecord {
        val scope = pk.nisar.solarmaster.data.DeviceLinkRepository.evidenceScope() + "|" +
            (pk.nisar.solarmaster.data.EquipmentIdentity.current(HistoryIdentity.BREAKER) ?: "unbound")
        val rec = BreakerRecord.load(Store.s("breaker_record", ""), scope)
        val next = if (readAt == null) rec else rec.observe(readAt, closed, faultBits, controllerOffConfirmedAtMs = null)
        if (next != rec || Store.s("breaker_record", "").isEmpty()) Store.quiet("breaker_record", next.encode())
        return next
    }

    /**
     * Interlock evidence, the same for the simulation and for every request (CP1-03): authority, instruction and unresolved commands are
     * read live for the current controller generation; breaker history comes from the scope-bound record; reserve and runway from the
     * battery's lower-bound estimate. Commissioning facts are all false in this build, so closing is always held.
     */
    /** GAP-07: remaining allowance on the active meter under the owner's budget exception in force, if any. */
    private fun exceptionRemaining(now: Long): Long? {
        val meterState = pk.nisar.solarmaster.data.db.MeterRepository.state.value
        val active = meterState.active ?: return null
        val e = pk.nisar.solarmaster.data.BudgetExceptionRepository.inForce(active, now) ?: return null
        return meterState.current(active, now, e.upToHundredths)
    }

    private fun scopedEvidence(now: Long, mono: Long, otherUnresolved: Boolean?, manual: Boolean = false): InterlockEvidence {
        val repo = pk.nisar.solarmaster.data.DeviceLinkRepository
        val b = TuyaMonitor.state.value
        val r = b.reading
        val fresh = b.freshness in setOf(TuyaDecode.Freshness.FRESH, TuyaDecode.Freshness.UNCHANGED) && b.readAt in 1..now
        val age = if (fresh) (now - b.readAt) / 1000 else null
        val rec = observeBreaker(if (fresh && r?.faultBits != null) b.readAt else null, if (fresh) r?.closed else null, if (fresh) r?.faultBits else null)
        val meterState = pk.nisar.solarmaster.data.db.MeterRepository.state.value
        val remaining = meterState.active?.let { meterState.current(it, now) }
        val ls = pk.nisar.solarmaster.data.LoadRepository.state.value
        val comparable = pk.nisar.solarmaster.data.LoadRepository.comparable() && ls.source == Store.loadGeneration()
        val external = ls.external.takeIf { comparable }
        val pump = PumpProtection.evaluate(external?.watts, external?.toleranceW, external?.let { (now - it.atMs) / 1000 }, comparable,
            ls.lastEpisodeThroughMs?.let { ((now - it) / 60_000L).toInt().coerceAtLeast(0) },
            PumpProtection.trainingState(ls.trained && comparable, ls.trainedAtMs, now), ls.pattern.takeIf { comparable })
        val profile = SystemProfile.current()
        val policy = Policy(pvMinV = profile.pvMinV, reservePct = profile.reservePct)
        val est = pk.nisar.solarmaster.data.BatteryRepository.simulationEstimate(now)
        val low = est?.takeIf { it.uncertaintyPct.isFinite() && it.uncertaintyPct <= policy.maxReserveUncertaintyPct }?.lowPct
        val st = Engine.status.value
        val stAge = st?.let { if (it.updateAgeMin !in 0..1440 || it.fetchedAt !in 1..now) null else it.updateAgeMin * 60 + (now - it.fetchedAt) / 1000 }
        val load = st?.observedLoadW?.takeIf { stAge != null && stAge in 0..180 }?.let { maxOf(it, lastLoadW ?: it) }
        return InterlockEvidence(
            authorityCurrent = repo.mayDecide(mono), intentGenerationCurrent = repo.decisionIntent(mono) != null,
            breakerClosed = if (fresh) r?.closed else null, breakerAgeSec = age,
            faultBits = if (fresh) r?.faultBits else null, prepaidOn = if (fresh) r?.prepaidOn else null, prepaidKwh = if (fresh) r?.prepaidKwh else null,
            openCause = rec.openCauseNow(now), externalLoadW = external?.watts, pumpEvidence = pump,
            otherCommandUnresolved = otherUnresolved, remainingHundredths = remaining, baselineKnown = remaining != null,
            minutesSinceSwitch = rec.minutesSinceSwitch(now, policy.dwellMin), transitionsLastHour = rec.transitionsLastHour(now), clockTrusted = clockOk,
            measuredW = if (fresh) r?.watts else null, commissioning = CommissioningFacts.NONE,
            reserveLowPct = low, reserveRequiredPct = lastRequiredPct,
            runwayMin = Runway.minutes(low, policy.runwayFloorPct, profile.bankWh.takeIf { it > 0 }, load),
            // The exception counts only for the owner's own manual ON, never for an automatic decision.
            exceptionRemainingHundredths = if (manual) exceptionRemaining(now) else null)
    }

    /** For a breaker request from any phone, evaluated by the master immediately before acting. Empty means no interlock objects. */
    fun interlocksFor(on: Boolean, otherUnresolved: Boolean?): List<String> {
        if (!Store.ready) return listOf("EVIDENCE_UNAVAILABLE")
        val now = System.currentTimeMillis()
        val mono = pk.nisar.solarmaster.data.DeviceLinkRepository.monoClock()
        clockOk = clock.observe(now, mono)
        // Requests reach this from an owner's phone: they are manual by construction.
        return CommandInterlocks.check(on, scopedEvidence(now, mono, otherUnresolved, manual = true), Policy(pvMinV = SystemProfile.current().pvMinV, reservePct = SystemProfile.current().reservePct))
    }

    /** The current open cause for the current scope; UNKNOWN once observation has lapsed. */
    fun openCause(): OpenCause = BreakerRecord.load(Store.s("breaker_record", ""), pk.nisar.solarmaster.data.DeviceLinkRepository.evidenceScope() + "|" +
        (pk.nisar.solarmaster.data.EquipmentIdentity.current(HistoryIdentity.BREAKER) ?: "unbound")).openCauseNow(System.currentTimeMillis())

    private fun record(now: Long, d: Decision, s: Snapshot, mode: Intent, role: String) {
        val key = "${mode.name}|${d.action}|${d.reasons.joinToString(",")}"
        if (key == Store.s("sim_last_key", "") && now - Store.l("sim_last_ms", 0) < 15 * 60_000L) return
        Store.quiet("sim_last_key", key); Store.quiet("sim_last_ms", now)
        val equipment = "inv=${pk.nisar.solarmaster.data.EquipmentIdentity.current(HistoryIdentity.INVERTER)?.take(8) ?: "-"} " +
            "brk=${pk.nisar.solarmaster.data.EquipmentIdentity.current(HistoryIdentity.BREAKER)?.take(8) ?: "-"} "
        val inputs = equipment + "solar=${s.solarW?.toInt() ?: "-"}W load=${s.loadW?.toInt() ?: "-"}W reserve=${s.reservePct?.toInt() ?: "-"}% " +
            "phone=$role discharge=${s.batteryDischargeW?.toInt() ?: "-"}W need=${s.reserveRequiredPct?.toInt() ?: "-"}% pump=${s.pumpEvidence} shortfall=${s.shortfall} " +
            "breaker=${s.breakerClosed ?: "unknown"} inverterAge=${s.inverterAgeSec ?: "-"}s tuyaAge=${s.tuyaAgeSec ?: "-"}s " +
            "meterLeft=${s.remainingHundredths?.let { it / 100.0 } ?: "unknown"}kWh" +
            plan.value.let { p -> " plan=${p?.chosen ?: "-"} planNeed=${p?.requiredReservePct?.toInt() ?: "-"}% planWhy=${p?.reserveReasons?.joinToString("+") ?: "-"}" }
        History.addDecision(DecisionRow(0, now, mode.name, d.action.name, d.reasons.joinToString(","), false, "SIMULATION", inputs))
    }
}
