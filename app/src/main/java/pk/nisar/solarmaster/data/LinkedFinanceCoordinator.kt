package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.core.finance.AuthoritativeBillPricing
import pk.nisar.solarmaster.data.db.BillIdentityRepository
import pk.nisar.solarmaster.data.db.MeterRepository

/** Master-only follow-up to the existing shared ledger round, not a new
 * worker. No polling of the inverter, breaker, weather or AI provider.
 * The private proof and real identity registry are mandatory. */
internal object LinkedFinanceCoordinator{
    private data class PublicationScope(val credentialScope:String,val generation:Long)
    private var possiblyLive:PublicationScope?=null

    internal fun identity(meter:Int):String?=BillIdentityRepository.reviewedIdentityDigest(meter){
        DeviceLinkRepository.member && DeviceLinkRepository.mayRunAutonomous()
    }

    @Synchronized fun afterLedger(report:SyncReport){
        if(!DeviceLinkRepository.member || !DeviceLinkRepository.mayRunAutonomous())return
        val gen=DeviceLinkRepository.state.value.status?.generation ?:return
        val scope=DeviceLinkRepository.billingProofScope() ?:return
        val session=DeviceLinkRepository.liveSession() ?:return
        val key=PublicationScope(scope,gen)
        if(possiblyLive!=key)possiblyLive=null
        fun current()=session.current() && DeviceLinkRepository.member &&
            DeviceLinkRepository.mayRunAutonomous() && DeviceLinkRepository.billingProofScope()==scope &&
            DeviceLinkRepository.state.value.status?.generation==gen
        if(!current())return
        val meter=MeterRepository.state.value.active?.takeIf{it in 0..1}
        // Never create an association or fetch pricing evidence merely because
        // the app is installed. Only a previously reviewed account can qualify.
        if(report.ok && !report.partial && report.deferred==0 && report.conflicts.isEmpty() &&
            meter!=null && Store.billingProof(meter)!=null){
            val result=runCatching{
                BillingEvidenceRepository.publishFor(meter,{identity(meter)}){input->
                    AuthoritativeBillPricing.project(input).also{p->VerifiedCost.offer(meter,p)}
                }
            }.getOrNull()
            if(result?.ok==true){possiblyLive=key;VerifiedCost.confirm(meter);return}
            VerifiedCost.clear()
            // A lost acknowledgement can conceal a committed publication.
            // Do not treat it as success; withdraw if authority still permits.
            if(result==null || result.unreachable || result.code>=500 ||
                result.reason=="publication_authority_changed")possiblyLive=key
        }
        if(possiblyLive==key && current()){
            val withdrawn=runCatching{
                session.link.publishFinanceProjection(gen,System.currentTimeMillis(),null,null)
            }.getOrNull()
            if(withdrawn?.ok==true && current())possiblyLive=null
        }
        // On loss of authority or process restart the host's evidence fence
        // and bounded expiry are the fallback. Never resend an old projection.
    }
}

/**
 * FINAL-01: the verified conditional cost the plan may use. Only a projection built by the authoritative pricing chain AND accepted
 * by the server counts; its marginal price is the slope of the energy charge between the typical and high scenarios of the active
 * meter, so it reflects the slab the next units fall into. Expires quickly; with no verified projection the plan uses no price.
 */
internal object VerifiedCost {
    private data class Held(val meter: Int, val p: SharedFinanceProjection, val atMs: Long, val confirmed: Boolean)
    @Volatile private var held: Held? = null
    const val MAX_AGE_MS = 30 * 60_000L
    fun offer(meter: Int, p: SharedFinanceProjection?) { held = p?.let { Held(meter, it, System.currentTimeMillis(), false) } }
    fun confirm(meter: Int) { held = held?.takeIf { it.meter == meter }?.copy(confirmed = true, atMs = System.currentTimeMillis()) }
    fun clear() { held = null }
    fun marginalPaisaPerKwh(meter: Int?, now: Long = System.currentTimeMillis()): Long? {
        val h = held?.takeIf { it.confirmed && it.meter == meter && now - it.atMs in 0..MAX_AGE_MS } ?: return null
        return slope(h.p)
    }
    fun slope(p: SharedFinanceProjection): Long? {
        val du = p.high.unitsHundredths - p.typical.unitsHundredths
        val dc = p.high.energyChargePaisa - p.typical.energyChargePaisa
        if (du <= 0 || dc < 0) return null
        return (dc * 100 / du).takeIf { it in 1..100_000 }
    }
}
