package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.Status
import java.time.ZoneId

enum class HomeReadingQuality { LIVE, PARTIAL, STALE, UNAVAILABLE, DEMO }

/** Display-only projection. Positive battery DC watts = charge, negative = discharge.
 * Grid input watts describe the inverter input, never physical breaker position or
 * whole-house grid use. No missing observation becomes a zero or a live claim. */
data class HomePower(
    val quality: HomeReadingQuality,
    val reportedAt: Long? = null,
    val solarW: Double? = null,
    val inverterGridW: Double? = null,
    val inverterLoadW: Double? = null,
    val batteryDcW: Double? = null,
    val batteryV: Double? = null,
    val reportedPct: Double? = null,
    val inverterTemperatureC: Double? = null
)

object HomePowerEvidence {
    const val MAX_AGE_MS = 180_000L
    private fun valid(v: Double?,lo:Double,hi:Double) =
        v?.takeIf { it.isFinite() && it in lo..hi }
    /** The clock a reading is judged against is never older than the reading itself (a UI clock that ticks slower than the polls must not make a fresh reading look like it is from the future). */
    fun judgedAt(now:Long,s:Status?):Long=maxOf(now,s?.fetchedAt ?: 0L)
    fun fromStatus(s:Status?,now:Long,zone:ZoneId,demo:Boolean=false):HomePower {
        if(s==null)return HomePower(if(demo) HomeReadingQuality.DEMO else HomeReadingQuality.UNAVAILABLE)
        val at=VendorObservation.timestampMs(s.lastUpdate,zone)
        if(!demo && (at==null || at<=0 || s.fetchedAt !in at..now ||
            now-at !in 0..MAX_AGE_MS || now-s.fetchedAt !in 0..MAX_AGE_MS ||
            s.updateAgeMin<0 || s.stale))return HomePower(HomeReadingQuality.STALE,at?.takeIf{it in 1..now})
        val solar=valid(if(demo)s.pvWatt else s.observedPvW,0.0,150000.0)
        val grid=valid(if(demo)s.acWatt else s.observedAcW,0.0,150000.0)
        val load=valid(if(demo)s.loadW else s.observedLoadW,0.0,150000.0)
        val voltage=valid(if(demo)s.battVolt else s.observedBattV,1.0,200.0)
        val charge=valid(if(demo)s.chgA else s.observedChargeA,0.0,500.0)
        val discharge=valid(if(demo)s.disA else s.observedDischargeA,0.0,500.0)
        val dc=if(voltage!=null && charge!=null && discharge!=null &&
            !(charge>2 && discharge>2))voltage*(charge-discharge) else null
        val pct=valid(if(demo)s.battPct else s.observedSoc,0.0,100.0)
        val temp=(if(demo)listOf(s.temp1,s.temp2) else s.observedTempsC)
            .mapNotNull{valid(it,-40.0,125.0)}.maxOrNull()
        val quality=when {
            demo->HomeReadingQuality.DEMO
            listOf(solar,grid,load,dc).any{it==null}->HomeReadingQuality.PARTIAL
            else->HomeReadingQuality.LIVE
        }
        return HomePower(quality,if(demo)null else at,solar,grid,load,dc,voltage,pct,temp)
    }
}
