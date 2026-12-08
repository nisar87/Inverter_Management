package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.History
import pk.nisar.solarmaster.service.Engine
import pk.nisar.solarmaster.service.TuyaMonitor

data class LoadSnapshot(val grid: GridPowerPoint?=null, val external: ExternalPower?=null,
    val anomaly: LoadAnomaly?=null, val comparable: Boolean=false, val error: String?=null)

object LoadRepository {
    val state=MutableStateFlow(LoadSnapshot())
    private var lastAnalysis=0L
    private var lastDevice=""
    private var previousAnomaly: LoadAnomaly?=null

    // Confirmation is bound to this breaker and inverter credential, never exported in preference backup.
    private fun identity(): String {
        if(Store.tuyaId.isBlank() || Store.apiKey.isBlank()) return ""
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest((Store.tuyaId+"|"+Store.apiKey).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    fun comparable(): Boolean {
        val id=identity()
        return id.isNotBlank() && Store.s("load_comparable_identity","")==id
    }
    @Synchronized fun confirmComparable(confirmed: Boolean) {
        val id=identity()
        require(!confirmed || id.isNotBlank()) { "Configure both devices first" }
        Store.set("load_comparable_identity",if(confirmed) id else "")
        state.value=LoadSnapshot(comparable=comparable())
    }

    /** IO only; independently sampled power is approximate, never proof a pump is off. */
    @Synchronized fun refresh(now: Long=System.currentTimeMillis()): LoadSnapshot {
        val b=TuyaMonitor.state.value
        val r=b.reading
        val id=Store.tuyaId
        if(id!=lastDevice) {
            lastDevice=id
            previousAnomaly=null
            lastAnalysis=0
        }
        val grid=if(TuyaMonitor.configured && r!=null) GridPowerPoint(b.readAt,r.watts,r.volts,r.amps,r.powerFactor,r.closed,r.faultBits,
            b.freshness in setOf(TuyaDecode.Freshness.FRESH,TuyaDecode.Freshness.UNCHANGED))
            .takeIf { LoadIntelligence.validGrid(it) && now-it.atMs in 0..LoadIntelligence.MAX_GAP_MS } else null
        val st=Engine.status.value
        val zone=runCatching { java.time.ZoneId.of(Store.s("vendor_zone","Asia/Karachi")) }.getOrDefault(MeterAccounting.zone)
        val at=st?.let { VendorObservation.timestampMs(it.lastUpdate,zone) }
        val confirmed=comparable()
        val residual=if(grid!=null && st!=null && at!=null && st.acKnown && st.fetchedAt in at..now)
            LoadIntelligence.residual(grid,InputPowerPoint(at,st.observedAcW,st.acVolt),confirmed,now) else null
        val snapshot=try {
            // Historical rows predate identity tagging; until source-bound history exists, do not
            // compare potentially mixed breaker histories or claim an appliance anomaly.
            if(grid==null) previousAnomaly=null
            LoadSnapshot(grid,residual,previousAnomaly,confirmed)
        } catch(e:Exception) { LoadSnapshot(grid,residual,null,confirmed,"Load history unavailable") }
        state.value=snapshot
        return snapshot
    }
}
