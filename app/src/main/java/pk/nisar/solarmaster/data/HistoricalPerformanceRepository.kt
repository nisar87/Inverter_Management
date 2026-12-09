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

data class InstallationReviewSnapshot(val configuration:String,val generatedAt:Long,val review:InstallationReview)

object HistoricalPerformanceRepository {
    private val sources = setOf("import","live_verified_v2","live_verified_v3")
    private data class Cache(val key:String,val at:Long,val mono:Long,val value:PerformanceSummary?,
        val review:InstallationReviewSnapshot?)
    private var cache:Cache?=null
    private const val CACHE_MS=120_000L
    private fun configuration(today:java.time.LocalDate,p:SystemProfile):String=ProductAnalysis.fingerprint(
        listOf(today,Store.loadGeneration(),Store.panelW,p,WeatherRepository.site()?.let{WeatherRepository.key(it)},
            Store.s("weather_training_from",""),SystemProfile.healthSince(),Store.s("vendor_zone","Asia/Karachi"))
            .joinToString("|"))
    fun reviewKey(now:Long=System.currentTimeMillis())=configuration(MeterAccounting.date(now),SystemProfile.current())
    fun currentReview(s:InstallationReviewSnapshot?,now:Long):InstallationReview? =
        s?.takeIf{ProductAnalysis.allowed() && it.configuration==reviewKey(now) &&
            now-it.generatedAt in 0..10*60_000L}?.review

    /** Both the existing history card and the new review reuse one bounded DB read.
     * Keep legacy import analysis, but use exclusively verified v3 live rows for the
     * intervention-free pattern review. Source v3 does not yet establish installation identity. */
    @Synchronized private fun load(now:Long):Cache? {
        if(!ProductAnalysis.allowed()){cache=null;return null}
        val p=SystemProfile.current()
        val today=MeterAccounting.date(now)
        val from=today.minusDays(InstallationReviewAnalysis.HISTORY_DAYS)
        val key=configuration(today,p)
        val mono=SystemClock.elapsedRealtime()
        cache?.let{if(it.key==key && mono-it.mono in 0 until CACHE_MS && now-it.at in 0 until CACHE_MS)return it}
        val result=try{
            val db=History.meterDatabase() ?:return null
            val rows=db.telemetry().range(MeterAccounting.startOf(from)/60_000,
                MeterAccounting.startOf(today)/60_000+1)
            val points=rows.filter{it.source in sources}.map{
                PerformanceMinute(it.minute,it.pvW,it.loadW,it.battV,it.chargeA,it.dischargeA)
            }
            val summary=HistoricalPerformance.analyze(points,from,today.minusDays(1),today,
                Store.panelW.toDouble()*1.5,p.ratedW*1.5,p.bankV)
            val review=runCatching{
                // Exclude the entire change date when the known epoch only supplies a date.
                val epochs=listOf(Store.s("weather_training_from",""),SystemProfile.healthSince())
                    .filter{it.isNotBlank()}.map{java.time.LocalDate.parse(it).plusDays(1)}
                val eligibleFrom=maxOf(from,epochs.maxOrNull() ?:from)
                val verified=HistoricalPerformance.analyze(rows.filter{it.source=="live_verified_v3"}.map{
                    PerformanceMinute(it.minute,it.pvW,it.loadW,it.battV,it.chargeA,it.dischargeA)
                },from,today.minusDays(1),today,Store.panelW.toDouble()*1.5,p.ratedW*1.5,p.bankV)
                val eligibleWeather=WeatherRepository.historicalWeather(now).filter{it.date>=eligibleFrom}
                InstallationReviewAnalysis.review(verified?.days.orEmpty(),eligibleWeather,today,
                    Store.panelW/1000.0,p.ratedW,p.bankV,eligibleFrom)
                    ?.let{InstallationReviewSnapshot(key,now,it)}
            }.getOrNull()
            Cache(key,now,mono,summary,review)
        }catch(_:Exception){return null}
        if(!ProductAnalysis.allowed() || configuration(MeterAccounting.date(System.currentTimeMillis()),SystemProfile.current())!=key)return null
        cache=result
        return result
    }
    fun refresh(now:Long=System.currentTimeMillis()):PerformanceSummary?=load(now)?.value
    fun review(now:Long=System.currentTimeMillis()):InstallationReviewSnapshot?=load(now)?.review
}
