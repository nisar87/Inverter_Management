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
    val latest = kotlinx.coroutines.flow.MutableStateFlow<Decision?>(null)
    @Volatile private var last = 0L
    private var lastClosed: Boolean? = null

    var intent: Intent
        get() = try { Intent.valueOf(Store.s("intent_mode", "AUTO")) } catch (e: Exception) { Intent.AUTO }
        set(v) { Store.set("intent_mode", v.name); Store.set("intent_since", System.currentTimeMillis()) }

    fun baseline(meter: Int): Long? = Store.l("ledger_base_$meter", -1).takeIf { it >= 0 }
    fun baselineDate(): LocalDate? = try { Store.s("ledger_base_date", "").takeIf { it.isNotEmpty() }?.let { LocalDate.parse(it) } } catch (e: Exception) { null }

    fun meterView(meter: Int): LedgerView.Meter =
        LedgerView.meter(meter, LedgerLog.parse(Store.s("ledger_log", "")), baseline(meter), baselineDate(), LocalDate.now())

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
        if (closed != null && lastClosed != null && closed != lastClosed) {
            Store.quiet("breaker_changed_ms", now)
            Store.quiet("breaker_changes", (Store.s("breaker_changes", "").split(",").mapNotNull { it.toLongOrNull() }.filter { now - it < 3_600_000L } + now).joinToString(","))
        }
        if (closed != null) lastClosed = closed
        val sinceSwitch = Store.l("breaker_changed_ms", 0).takeIf { it > 0 }?.let { ((now - it) / 60_000L).toInt() }
        val perHour = Store.s("breaker_changes", "").split(",").count { (it.toLongOrNull() ?: 0) > now - 3_600_000L }
        val meterState = pk.nisar.solarmaster.data.db.MeterRepository.state.value
        val remaining = meterState.active?.let { meterState.current(it, now) }
        val ageSec = st?.let { if (it.updateAgeMin !in 0..1440 || it.missing.isNotEmpty() || it.fetchedAt !in 1..now) null else it.updateAgeMin * 60 + (now - it.fetchedAt) / 1000 }
        val tuyaAge = if (!breakerKnown) null else (now - b.readAt) / 1000
        val sustained = band.update(now, st?.pvWatt?.takeIf { ageSec != null && ageSec in 0..180 })
        val base = Policy()
        val liveSolar = st?.observedPvW?.takeIf { ageSec != null && ageSec in 0..180 }
        val liveLoad = st?.observedLoadW?.takeIf { ageSec != null && ageSec in 0..180 }
        val deficitMin = deficitBand.update(now, if (liveSolar == null || liveLoad == null) null
            else liveSolar <= base.solarOnW && liveLoad - liveSolar >= base.minDeficitW)
        val snap = Snapshot(
            inverterAgeSec = ageSec, tuyaAgeSec = tuyaAge, breakerClosed = closed,
            solarW = st?.observedPvW, loadW = st?.observedLoadW,
            reservePct = pk.nisar.solarmaster.data.BatteryRepository.simulationReserve(now), // conservative scenario estimate, simulation only
            externalLoadW = null,                      // whether the inverter's AC power matches the breaker's power is not verified, so it stays unknown
            remainingHundredths = remaining, baselineKnown = remaining != null,
            faultOrTrip = (r?.faultBits ?: 0L) != 0L, prepaidLow = r?.prepaidOn == true && (r.prepaidKwh ?: 0.0) < 10.0,
            solarSustainedMin = sustained, minutesSinceSwitch = sinceSwitch, transitionsLastHour = perHour,
            commissioning = Commissioning.SIMULATION, deficitSustainedMin = deficitMin
        )
        val d = EnergyDecisionEngine.evaluate(snap, intent, Policy(reservePct = SystemProfile.current().reservePct))
        record(now, d, snap)
        latest.value = d
        return d
    }

    private fun record(now: Long, d: Decision, s: Snapshot) {
        val key = "${intent.name}|${d.action}|${d.reasons.joinToString(",")}"
        if (key == Store.s("sim_last_key", "") && now - Store.l("sim_last_ms", 0) < 15 * 60_000L) return
        Store.quiet("sim_last_key", key); Store.quiet("sim_last_ms", now)
        val inputs = "solar=${s.solarW?.toInt() ?: "-"}W load=${s.loadW?.toInt() ?: "-"}W reserve=${s.reservePct?.toInt() ?: "-"}% " +
            "breaker=${s.breakerClosed ?: "unknown"} inverterAge=${s.inverterAgeSec ?: "-"}s tuyaAge=${s.tuyaAgeSec ?: "-"}s " +
            "meterLeft=${s.remainingHundredths?.let { it / 100.0 } ?: "unknown"}kWh"
        History.addDecision(DecisionRow(0, now, intent.name, d.action.name, d.reasons.joinToString(","), false, "SIMULATION", inputs))
    }
}
