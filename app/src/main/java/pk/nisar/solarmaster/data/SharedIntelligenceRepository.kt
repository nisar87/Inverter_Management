package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.core.*

/**
 * FINAL-02: the controller publishes its learned intelligence (forecast and quality, night plan, reserve and calibration, recovery
 * scenario, unified plan and decision, maintenance, pump and abnormal-consumption evidence, reports); every other enrolled phone
 * reads it instead of learning, polling or spending itself. Never invokes weather, history learning, AI or a vendor service on a
 * secondary phone. What a secondary phone shows is withdrawn as soon as authority, equipment or freshness no longer hold.
 */
object SharedIntelligenceRepository {
    class Received internal constructor(val envelope: SharedIntelligenceEnvelope, val began: Long, internal val session: DeviceLinkRepository.LiveSession)
    val state = MutableStateFlow<Received?>(null)
    private val flight = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var lastPublished: String? = null
    @Volatile private var lastPublishedAt = 0L

    /** What a secondary phone may show now, or null. */
    fun current(received: Received? = state.value, mono: Long = DeviceLinkRepository.monoClock()): SharedIntelligence? {
        val r = received ?: return null
        val link = DeviceLinkRepository.state.value
        if (!r.session.current() || link.error != null || !link.linked || link.role(mono) != DeviceRole.VIEWER) return null
        val data = SharedIntelligenceCodec.current(r.envelope, link.status, mono - r.began) ?: return null
        // A replaced inverter withdraws learned claims at once, even before the server drops them.
        val eq = EquipmentIdentity.current(EquipmentIdentity.INVERTER)
        return data.takeIf { eq == null || it.equipment == eq }
    }

    /** Builds the snapshot from this phone's own learned state (controller only). Pure apart from reading repositories. */
    fun localSnapshot(now: Long = System.currentTimeMillis()): SharedIntelligence? {
        val plan = pk.nisar.solarmaster.service.SimController.plan.value ?: return null
        val weather = WeatherRepository.state.value
        val battery = BatteryRepository.state.value
        val days = weather.predictions.take(7).map { p ->
            SharedForecastDay(p.date.toString(), p.lowKwh?.takeIf { p.harvestKwh != null }, p.harvestKwh, p.referenceKwh) }
            .map { d -> if (d.lowKwh != null && d.kwh != null && d.lowKwh > d.kwh) d.copy(lowKwh = d.kwh) else d }
        val quality = weather.calibration?.let { c -> SharedForecastQuality(c.days.coerceIn(0, 3650),
            c.validationMaeKwh?.let { mae -> days.firstOrNull { it.kwh != null && it.kwh > 0 }?.kwh?.let { (mae / it * 100).coerceIn(0.0, 1000.0) } }) }
        val night = battery.nightPlan?.demand?.let { SharedNight(it.fromMinute, it.toMinute, it.lowKwh, it.typicalKwh.coerceAtLeast(it.lowKwh),
            it.highKwh.coerceAtLeast(it.typicalKwh), it.nights) }
        val est = battery.reserve
        val reserve = SharedReserve(plan.requiredReservePct.coerceIn(0.0, 100.0), plan.reserveReasons.take(12), est?.lowPct?.coerceIn(0.0, 100.0),
            est?.uncertaintyPct?.coerceIn(0.0, 100.0), if (battery.anchor != null) "ANCHORED" else "NOT_ANCHORED")
        val recovery = plan.recovery?.let { SharedRecovery(it.active, it.tierA?.coerceIn(0, 200), it.reason.uppercase().replace(Regex("[^A-Z0-9_]"), "_").take(48)) }
        val sharedPlan = SharedPlan(plan.chosen?.name, plan.why.take(600), plan.outcomes.map { o ->
            SharedOutcome(o.strategy.name, o.feasible, o.dawnLowPct?.coerceIn(-1000.0, 1000.0), o.gridKwhHigh?.coerceIn(0.0, 100.0), o.blockedBy.take(12)) })
        val brief = pk.nisar.solarmaster.service.SimController.brief.value
        val decision = brief?.takeIf { it.atMs <= now }?.let { SharedDecision(it.action.uppercase().replace(Regex("[^A-Z0-9_]"), "_").take(48).ifEmpty { "HOLD" },
            it.reason.take(600), it.whatWouldChange.take(600), it.codes.filter { c -> c.matches(Regex("[A-Z0-9_]{1,48}")) }.take(16), it.atMs) }
        val zone = MeterAccounting.zone
        val maintenance = pk.nisar.solarmaster.data.db.MaintenanceRepository.state.value.plans.take(40).map { m ->
            val overdue = !m.due.isAfter(java.time.LocalDate.now(zone))
            SharedMaintenance(m.task.name.lowercase(), m.task.title.take(120), when { m.outcome == MaintenanceOutcome.ATTENTION -> "ATTENTION"; overdue -> "DUE"; else -> "OK" },
                m.due.atStartOfDay(zone).toInstant().toEpochMilli()) }
        val abnormal = PlanOutcomeRepository.scores().takeLast(7).filter { it.optBoolean("demandWithinBand", true) == false }
            .map { val d = java.time.Instant.ofEpochSecond(it.optLong("night") * 60).atZone(MeterAccounting.zone).toLocalDate()
                "Night of ${d.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", java.util.Locale.ENGLISH))}: demand ${"%.1f".format(it.optDouble("actualNightKwh"))} kWh, above the learned high" }.take(10)
        val evidence = pk.nisar.solarmaster.service.SimController.lastPumpEvidence?.name ?: "UNKNOWN"
        val reports = ReportShare.local(now).take(10)
        return SharedIntelligence(now, EquipmentIdentity.current(EquipmentIdentity.INVERTER), days.takeIf { it.isNotEmpty() }, quality, night, reserve, recovery,
            sharedPlan, decision, maintenance, SharedPump(evidence, abnormal), reports)
    }

    fun sync() {
        val session = DeviceLinkRepository.liveSession() ?: run { state.value = null; return }
        if (!session.current() || !flight.compareAndSet(false, true)) return
        try {
            val link = DeviceLinkRepository.state.value
            val mono = DeviceLinkRepository.monoClock()
            if (!link.linked || link.error != null) { state.value = null; return }
            val a = link.status ?: run { state.value = null; return }
            if (a.youAreController) {
                state.value = null
                if (!DeviceLinkRepository.mayRunAutonomous()) return
                val now = System.currentTimeMillis()
                val snap = runCatching { localSnapshot(now) }.getOrNull()
                if (!session.current() || !DeviceLinkRepository.mayRunAutonomous() || DeviceLinkRepository.state.value.status?.generation != a.generation) return
                // Publish on change, and at least every five minutes so the shared copy never ages out while the controller is healthy.
                val content = snap?.let { SharedIntelligenceCodec.encode(it.copy(issuedAt = 1)).toString() }
                if (content == lastPublished && now - lastPublishedAt < 5 * 60_000L) return
                if (session.link.publishIntelligence(a.generation, snap).value == true) { lastPublished = content; lastPublishedAt = now }
            } else if (link.role(mono) == DeviceRole.VIEWER) {
                val got = session.link.intelligence().value?.snapshot
                if (!session.current()) return
                val elapsed = DeviceLinkRepository.monoClock() - mono
                val current = DeviceLinkRepository.state.value
                state.value = got?.takeIf { current.error == null && current.linked && current.role(DeviceLinkRepository.monoClock()) == DeviceRole.VIEWER &&
                    SharedIntelligenceCodec.current(it, current.status, elapsed) != null }?.let { Received(it, mono, session) }
            } else state.value = null
        } finally { flight.set(false) }
    }
}

/** Reports shared with every phone: the controller's own periodic health report text; AI reports join through [AiReports]. */
object ReportShare {
    private fun key() = "shared_reports_" + DeviceLinkRepository.evidenceScope()
    fun local(now: Long): List<SharedReport> = runCatching {
        val a = org.json.JSONArray(Store.s(key(), "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map { SharedReport(it.getString("kind"), it.getString("period"), it.getString("text"),
            it.getString("source"), it.getLong("atMs")) }.filter { it.atMs <= now && it.kind in SharedIntelligenceCodec.REPORT_KINDS }
    }.getOrDefault(emptyList())

    /** Keeps the newest report per kind and period; bounded. */
    @Synchronized fun put(r: SharedReport) {
        require(r.kind in SharedIntelligenceCodec.REPORT_KINDS && r.text.length <= 4000 && r.period.length <= 32)
        val list = (local(Long.MAX_VALUE).filterNot { it.kind == r.kind && it.period == r.period } + r).sortedBy { it.atMs }.takeLast(10)
        Store.quiet(key(), org.json.JSONArray(list.map { org.json.JSONObject().put("kind", it.kind).put("period", it.period).put("text", it.text)
            .put("source", it.source).put("atMs", it.atMs) }).toString())
    }
}
