package pk.nisar.solarmaster.data

import android.os.SystemClock
import pk.nisar.solarmaster.core.*
import java.time.LocalDate
import java.time.YearMonth

data class BatteryCareSnapshot(val profileKey:String,val generatedMs:Long,val evidence:BatteryCareReview?)

internal object BatteryCareRepository {
    private data class Cache(val identity:String,val atMono:Long,val snapshot:BatteryCareSnapshot)
    private var cache:Cache?=null
    private const val CACHE_MS=15*60_000L

    private fun identity(p:SystemProfile):String = listOf(BatteryRepository.profileKey(p),
        Store.loadGeneration(),p.warnLowV,p.makerMaxChgA,Store.b("sp_confirm_needed",false)).joinToString("|")

    fun current(snapshot:BatteryCareSnapshot,now:Long):Boolean =
        ProductAnalysis.allowed() && snapshot.profileKey==identity(SystemProfile.current()) &&
            now-snapshot.generatedMs in 0..20*60_000L

    /** Reuse already validated battery samples read by the master. No new worker, query, API call or
     * setting write. Installation binding of legacy imported history is still an integration prerequisite. */
    @Synchronized fun refresh(p:SystemProfile,samples:List<BatteryMinute>,now:Long,force:Boolean):BatteryCareSnapshot? {
        if(!ProductAnalysis.allowed()){cache=null;return null}
        val key=identity(p)
        val today=MeterAccounting.date(now)
        val mono=SystemClock.elapsedRealtime()
        cache?.let{
            if(!force && it.identity==key && mono-it.atMono in 0 until CACHE_MS &&
                MeterAccounting.date(it.snapshot.generatedMs)==today && now>=it.snapshot.generatedMs)return it.snapshot
        }
        val installed=runCatching{YearMonth.parse(p.installed).atDay(1)}.getOrNull()
        val changed=SystemProfile.healthSince().takeIf{it.isNotBlank()}?.let{
            runCatching{LocalDate.parse(it)}.getOrNull() ?: return null
        }
        val from=maxOf(today.minusDays(14),installed ?: today,changed?.plusDays(1) ?: LocalDate.MIN)
        val warning=p.warnLowV.takeIf{it.isFinite() && it in p.bankV*0.7..p.bankV*1.1}
        val entered=p.makerMaxChgA.takeIf{!Store.b("sp_confirm_needed",false) && it.isFinite() && it in 0.1..500.0}
        val review=if(!p.isFlooded || from>=today)null else BatteryCareAnalysis.evaluate(samples,from,today.minusDays(1),today,
            BatteryCareLimits(p.capAh,p.bankV,warning,entered))
        if(!ProductAnalysis.allowed() || identity(SystemProfile.current())!=key)return null
        val result=BatteryCareSnapshot(key,now,review)
        cache=Cache(key,mono,result)
        return result
    }
}
