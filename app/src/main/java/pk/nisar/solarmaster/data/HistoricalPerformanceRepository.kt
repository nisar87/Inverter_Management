package pk.nisar.solarmaster.data

import android.os.SystemClock
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.History
import pk.nisar.solarmaster.ui.Demo
import java.security.MessageDigest

/** Temporary local product-intelligence gate. Shared architecture will distribute master-produced snapshots.
 * Never treat a configured but offline or secondary phone as the active master. */
internal object ProductAnalysis {
    fun allowed(): Boolean {
        if (Demo.on || !Store.ready || !Store.secureOk) return false
        val link = DeviceLinkRepository.state.value
        // A remembered server with missing credentials is not a new standalone installation.
        if (!DeviceLinkRepository.configured) return !link.linked &&
            Store.s("server_url","").isBlank() && Store.s("device_token_origin","").isBlank() &&
            Store.deviceToken.isBlank()
        val now = SystemClock.elapsedRealtime()
        val confirmedAt = link.lastOkMono ?: return false
        val status = link.status ?: return false
        return link.error == null && now-confirmedAt in 0..30_000 &&
            link.role(now) == DeviceRole.CONTROLLER && status.state == "active" &&
            status.controllerHealthy
    }
    fun fingerprint(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

object HistoricalPerformanceRepository {
    private val sources = setOf("import","live_verified_v2","live_verified_v3")
    private data class Cache(val key: String, val at: Long, val value: PerformanceSummary?)
    private var cache: Cache? = null

    @Synchronized fun refresh(now: Long = System.currentTimeMillis()): PerformanceSummary? {
        if (!ProductAnalysis.allowed()) { cache = null; return null }
        val p = SystemProfile.current()
        val today = MeterAccounting.date(now)
        val from = today.minusDays(30)
        fun configuration(profile: SystemProfile) =
            listOf(today,Store.loadGeneration(),Store.panelW,profile.ratedW,profile.bankV,profile.signature()).joinToString("|")
        val key = configuration(p)
        val old = cache
        if (old != null && old.key == key && now-old.at in 0..120_000) return old.value
        val result = try {
            val db = History.meterDatabase() ?: return null
            val rows = db.telemetry().range(MeterAccounting.startOf(from)/60_000,
                MeterAccounting.startOf(today)/60_000+1)
            val points = rows.filter { it.source in sources }.map {
                PerformanceMinute(it.minute,it.pvW,it.loadW,it.battV,it.chargeA,it.dischargeA)
            }
            HistoricalPerformance.analyze(points,from,today.minusDays(1),today,
                Store.panelW.toDouble()*1.5,p.ratedW*1.5,p.bankV)
        } catch (e: Exception) { null }
        if (!ProductAnalysis.allowed() || configuration(SystemProfile.current()) != key) return null
        cache = Cache(key,now,result)
        return result
    }
}
