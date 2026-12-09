package pk.nisar.solarmaster.data

import android.os.SystemClock
import pk.nisar.solarmaster.core.*

data class BatteryCycleSnapshot(val identity:String,val generatedMs:Long,val evidence:BatteryCycleReview?)

internal object BatteryCycleRepository {
    private const val LEDGER="battery_cycle_references_v1"
    private const val CACHE_MS=15*60_000L
    private data class Cache(val raw:String,val identity:String,val mono:Long,val snapshot:BatteryCycleSnapshot)
    private var cache:Cache?=null
    private fun identity(p:SystemProfile):String=ProductAnalysis.fingerprint(listOf(
        BatteryRepository.profileKey(p),Store.loadGeneration(),p.bankV,p.capAh,
        Store.b("sp_confirm_needed",false)).joinToString("|"))

    /** Called only after the existing explicit owner full-charge confirmation succeeds.
     * Failure to retain optional evidence never manufactures a reference. */
    @Synchronized fun record(p:SystemProfile,minute:Long) {
        if(!ProductAnalysis.allowed() || !p.isFlooded || Store.b("sp_confirm_needed",false))return
        val key=identity(p)
        val raw=Store.s(LEDGER,"")
        val next=BatteryReferenceLedger.append(raw,key,minute) ?:return
        if(ProductAnalysis.allowed() && identity(SystemProfile.current())==key){
            Store.quiet(LEDGER,next);cache=null
        }
    }
    @Synchronized fun clear(){
        if(!ProductAnalysis.allowed())return
        Store.quiet(LEDGER,"");cache=null
    }
    fun current(s:BatteryCycleSnapshot,now:Long):Boolean =
        ProductAnalysis.allowed() && s.identity==identity(SystemProfile.current()) &&
            now-s.generatedMs in 0..20*60_000L

    @Synchronized fun refresh(p:SystemProfile,samples:List<BatteryMinute>,now:Long,force:Boolean):BatteryCycleSnapshot? {
        if(!ProductAnalysis.allowed() || !p.isFlooded){cache=null;return null}
        val key=identity(p)
        val raw=Store.s(LEDGER,"")
        val mono=SystemClock.elapsedRealtime()
        cache?.let{
            if(!force && it.raw==raw && it.identity==key && mono-it.mono in 0 until CACHE_MS &&
                now>=it.snapshot.generatedMs)return it.snapshot
        }
        val refs=BatteryReferenceLedger.decode(raw)?.takeIf{it.identity==key}
        val review=refs?.let{BatteryCycleAnalysis.review(it.minutes,samples,p.bankV,p.capAh,now/60_000)}
        if(!ProductAnalysis.allowed() || identity(SystemProfile.current())!=key)return null
        val result=BatteryCycleSnapshot(key,now,review)
        cache=Cache(raw,key,mono,result)
        return result
    }
}
