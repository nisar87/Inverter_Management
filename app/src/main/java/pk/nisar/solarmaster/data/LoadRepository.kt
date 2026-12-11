package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.History
import pk.nisar.solarmaster.data.db.DemandEvent
import pk.nisar.solarmaster.data.db.PumpEpisode
import pk.nisar.solarmaster.data.db.PumpTraining
import pk.nisar.solarmaster.data.db.LoadSampleDao
import pk.nisar.solarmaster.data.db.LoadSample
import java.time.Instant
import pk.nisar.solarmaster.service.TuyaMonitor

data class LoadSnapshot(val grid: GridPowerPoint?=null, val external: ExternalPower?=null,
    val anomaly: LoadAnomaly?=null, val comparable: Boolean=false, val error: String?=null,
    val source: String="", val pattern: Boolean?=null, val inputW: Double?=null, val trained: Boolean=false,
    val episodes: List<PumpEpisode> = emptyList(), val trainedAtMs: Long? = null, val lastEpisodeThroughMs: Long? = null, val demandEvents: List<DemandEvent> = emptyList(),
    val durationAlerts: List<DurationAlert> = emptyList())

object LoadRepository {
    val state=MutableStateFlow(LoadSnapshot())
    private fun identity() = if (Store.tuyaId.isBlank() || Store.apiKey.isBlank()) "" else Store.loadGeneration()
    fun comparable(): Boolean {
        val id=identity()
        return id.isNotBlank() && Store.s("load_comparable_identity","")==id
    }
    @Synchronized fun confirmComparable(confirmed: Boolean) {
        val id=identity()
        require(!confirmed || id.isNotBlank()) { "Configure both devices first" }
        if (!confirmed && id.isNotEmpty()) History.meterDatabase()?.loads()?.forget(id)
        Store.set("load_comparable_identity",if(confirmed) id else "")
        state.value=LoadSnapshot(comparable=comparable())
    }

    private fun LoadSample.external(): ExternalPower? {
        val w = residualW ?: return null
        return ExternalPower(atMs, w, toleranceW ?: return null)
    }

    private fun signature(dao: LoadSampleDao, source: String, now: Long, sessions: List<PumpTraining>): PumpSignature? {
        fun samples(label: String): List<ExternalPower> {
            val session = sessions.singleOrNull { it.label == label } ?: return emptyList()
            if (now-session.throughMs !in 0..30L*86_400_000) return emptyList()
            return dao.interval(source, session.fromMs, session.throughMs).map { it.external() ?: return emptyList() }
        }
        return LoadIntelligence.learnPump(samples("OFF"), samples("ON"))
    }

    /** Label only an interval the owner personally observed, without operating any equipment. */
    @Synchronized fun labelRecent(source: String, running: Boolean, now: Long = System.currentTimeMillis()) {
        require(source.isNotEmpty() && source == identity() && comparable()) { "Confirm the current installation first." }
        val db = History.meterDatabase() ?: error("Load history unavailable.")
        db.runInTransaction {
            val dao = db.loads()
            val rows = dao.interval(source, now-240_000, now)
            require(rows.all { it.inputAt != null } && rows.zipWithNext().all { (first,second) -> second.inputAt!! > first.inputAt!! }) {
                "Training needs a distinct inverter report for each breaker sample."
            }
            val points = rows.map { it.external() ?: error("This interval contains missing or uncertain readings.") }
            require(points.size in 3..10 && now-points.last().atMs in 0..LoadIntelligence.MAX_GAP_MS &&
                LoadIntelligence.stableInterval(points) != null && dao.latest(source) == points.last().atMs) {
                "Wait for a stable four-minute interval with fresh paired readings."
            }
            val label = if (running) "ON" else "OFF"
            require(dao.sessions(source).none { it.label != label && it.fromMs <= points.last().atMs && it.throughMs >= points.first().atMs }) {
                "Choose separate observation periods for pump on and off."
            }
            dao.label(PumpTraining(source,label,points.first().atMs,points.last().atMs))
        }
    }

    @Synchronized fun acknowledge(source: String, fromMs: Long) {
        require(source == Store.loadGeneration())
        val dao = History.meterDatabase()?.loads() ?: error("Storage unavailable")
        dao.acknowledge(source,fromMs)
        if (state.value.source == source) state.value = state.value.copy(demandEvents=dao.demandEvents(source))
    }

    private fun alertKey(source: String) = "pump_duration_alerts_$source"

    /** Persistent long-run alerts for one installation: merged with new findings and kept until acknowledged. */
    private fun durationAlerts(dao: LoadSampleDao, source: String, now: Long): List<DurationAlert> {
        val since = now - PumpDuration.LOOKBACK_MS - 30L * 86_400_000L          // enough earlier runs to form a reference
        val found = PumpDuration.assess(dao.episodesSince(source, since).map { EpisodeSpan(it.fromMs, it.throughMs) }, now)
        val merged = PumpDurationAlerts.merge(PumpDurationAlerts.parse(Store.s(alertKey(source), "")), found)
        val text = PumpDurationAlerts.serialize(merged)
        if (text != Store.s(alertKey(source), "")) Store.quiet(alertKey(source), text)
        return PumpDurationAlerts.unacknowledged(merged)
    }

    @Synchronized fun acknowledgeDuration(source: String, fromMs: Long) {
        require(source == Store.loadGeneration())
        val updated = PumpDurationAlerts.acknowledge(PumpDurationAlerts.parse(Store.s(alertKey(source), "")), fromMs)
        Store.quiet(alertKey(source), PumpDurationAlerts.serialize(updated))
        if (state.value.source == source) state.value = state.value.copy(durationAlerts = PumpDurationAlerts.unacknowledged(updated))
    }

    /** IO only; independently sampled power is approximate, never proof a pump is off. */
    @Synchronized fun refresh(st: Status?, generation: String, now: Long=System.currentTimeMillis()): LoadSnapshot {
        val b=TuyaMonitor.state.value
        val r=b.reading
        val current = generation == Store.loadGeneration() && b.generation == generation && TuyaMonitor.configured
        val grid=if(current && r!=null) GridPowerPoint(b.readAt,r.watts,r.volts,r.amps,r.powerFactor,r.closed,r.faultBits,
            b.freshness in setOf(TuyaDecode.Freshness.FRESH,TuyaDecode.Freshness.UNCHANGED))
            .takeIf { LoadIntelligence.validGrid(it) && now-it.atMs in 0..LoadIntelligence.MAX_GAP_MS } else null
        val zone=runCatching { java.time.ZoneId.of(Store.s("vendor_zone","Asia/Karachi")) }.getOrDefault(MeterAccounting.zone)
        val at=st?.let { VendorObservation.timestampMs(it.lastUpdate,zone) }
        val confirmed=comparable()
        val residual=if(grid!=null && st!=null && at!=null && st.acKnown && st.fetchedAt in at..now &&
            LoadIntelligence.minuteComparable(grid.atMs,at,st.fetchedAt))
            LoadIntelligence.residual(grid,InputPowerPoint(at,st.observedAcW,st.acVolt),confirmed,now) else null
        val snapshot=try {
            val database = History.meterDatabase() ?: error("Storage unavailable")
            val dao = database.loads()
            val sessions = if (current && confirmed) dao.sessions(generation) else emptyList()
            val learned = signature(dao,generation,now,sessions)
            val anomaly = if (current && b.attemptedAt > 0 && now-b.attemptedAt in 0..LoadIntelligence.MAX_GAP_MS) {
                val local = Instant.ofEpochMilli(b.attemptedAt).atZone(MeterAccounting.zone)
                val row = LoadSample(generation,b.attemptedAt,local.hour,b.freshness.name,grid?.watts,
                    grid?.volts,grid?.amps,grid?.pf,at.takeIf { residual != null },
                    st?.observedAcW.takeIf { residual != null },st?.acVolt.takeIf { residual != null },residual?.watts,residual?.toleranceW)
                val latest = dao.latest(generation) ?: 0L
                if (row.atMs > latest) database.runInTransaction {
                    if (dao.insert(row) != -1L && learned != null && residual != null) {
                        val revision = sessions.sortedBy { it.label }.joinToString("/") { "${it.label}-${it.fromMs}-${it.throughMs}" }
                        PumpEpisode.observe(generation,revision,learned,residual,latest,dao.latestEpisode(generation))
                            ?.let { dao.saveEpisode(it) }
                    }
                }
                if (grid == null || row.atMs < latest) null else {
                    val start = local.toLocalDate().minusDays(21).atStartOfDay(MeterAccounting.zone).toInstant().toEpochMilli()
                    val history = dao.comparableHour(generation,local.hour,start,now)
                    LoadIntelligence.anomaly(history.map { it.gridPoint() },now)?.also { finding ->
                        val lastEvent = dao.demandEvents(generation).firstOrNull()
                        if (lastEvent == null || row.atMs > lastEvent.throughMs) {
                            // Only adjacent confirmed observations can extend the same finding.
                            val event = if (lastEvent != null && latest == lastEvent.throughMs &&
                                row.atMs-lastEvent.throughMs in 1..LoadIntelligence.MAX_GAP_MS)
                                lastEvent.copy(throughMs=row.atMs,peakW=maxOf(lastEvent.peakW,grid.watts!!))
                            else DemandEvent(generation,row.atMs,row.atMs,grid.watts!!,finding.referenceW,finding.referenceDays)
                            dao.saveDemand(event)
                        }
                    }
                }
            } else null
            LoadSnapshot(grid,residual,anomaly,confirmed,source=generation,
                pattern=residual?.let { LoadIntelligence.possiblePump(it,learned) },
                inputW=st?.observedAcW.takeIf { residual!=null }, trained=learned!=null,
                trainedAtMs=sessions.maxOfOrNull { it.throughMs }.takeIf { learned!=null }, lastEpisodeThroughMs=dao.latestEpisode(generation)?.throughMs,
                episodes=dao.recentEpisodes(generation), demandEvents=dao.demandEvents(generation),
                durationAlerts=durationAlerts(dao,generation,now))
        } catch(e:Exception) { LoadSnapshot(grid,residual,null,confirmed,"Load history unavailable") }
        state.value=snapshot
        return snapshot
    }
}
