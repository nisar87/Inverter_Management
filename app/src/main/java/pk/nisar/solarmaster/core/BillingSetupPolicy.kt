package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.core.finance.BillingWindow
import pk.nisar.solarmaster.core.finance.IescoTariff2026
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/** Explicit owner reviews only, process-local and single-use. No raw bill
 * identifiers in tickets or server payloads. */
internal data class SetupTicket<T>(val review:T,val generation:Long,val issuedMono:Long,val nonce:String){
    fun fresh(gen:Long,mono:Long)=gen>0 && generation==gen && issuedMono>=0 &&
        mono>=issuedMono && mono-issuedMono<=BillingReviewGate.MAX_AGE_MS
}
internal class SetupReviewGate<T>{
    private var pending:SetupTicket<T>?=null
    @Synchronized fun issue(review:T,gen:Long,mono:Long):SetupTicket<T>?{
        pending=null
        if(gen<=0 || mono<0)return null
        return SetupTicket(review,gen,mono,UUID.randomUUID().toString()).also{pending=it}
    }
    @Synchronized fun consume(t:SetupTicket<T>,gen:Long,mono:Long,confirmed:Boolean):Boolean{
        if(pending!=t)return false
        pending=null
        return confirmed && t.fresh(gen,mono)
    }
    @Synchronized fun cancel(t:SetupTicket<T>){if(pending==t)pending=null}
    @Synchronized fun invalidate(){pending=null}
}

internal object BillingSetupPolicy{
    /** Existing binding is NEVER replaced. For the second account, reuse
     * the shared source epoch only after a real independently reviewed
     * local proof for the other slot matches this counter and installation. */
    fun bindingChange(registry:BillingRegistryView,meter:Int,counter:String,load:String,
        otherProof:BillingPrivateProof?,otherIdentity:String?,scope:String,now:Long,
        newAccount:String,newSource:String):BillingChange.Bind?{
        if(meter !in 0..1 || registry.meters.getOrNull(meter)?.meter!=meter ||
            registry.meters[meter].binding!=null || !BillingEvidenceCodec.validEpoch(newAccount) ||
            !BillingEvidenceCodec.validEpoch(newSource))return null
        val other=registry.meters.getOrNull(1-meter)?.binding
        val source=if(other==null)newSource else{
            val proof=otherProof ?:return null
            if(proof.review.meter!=1-meter || proof.review.counterFingerprint!=counter ||
                !BillingProofPolicy.matches(proof,registry,otherIdentity ?:return null,scope,load,now))return null
            other.sourceEpoch
        }
        if(newAccount==registry.meters.getOrNull(1-meter)?.binding?.accountEpoch)return null
        return BillingChange.Bind(meter,newAccount,source)
    }

    /** A previous private proof may be re-reviewed after credential rotation,
     * never silently reused to adopt a different account or counter source. */
    fun compatiblePrior(p:BillingPrivateProof?,registry:BillingRegistryView,meter:Int,
        identity:String,counter:String,load:String):Boolean{
        if(p==null)return true
        val b=registry.meters.getOrNull(meter)?.binding ?:return false
        val r=p.review
        return r.meter==meter && r.streamId==registry.streamId && r.accountEpoch==b.accountEpoch &&
            r.sourceEpoch==b.sourceEpoch && r.bindingRev==b.rev && r.bindingAt==b.confirmedAt &&
            r.privateIdentityDigest==identity && r.counterFingerprint==counter && r.loadGeneration==load
    }

    /** No inferred reading date, billed month, classification or tariff
     * extension into an unreviewed year. Null phase/load remain unknown. */
    fun period(registry:BillingRegistryView,meter:Int,billDate:LocalDate,billRevision:Int,
        billingMonth:YearMonth?,nextReading:LocalDate?,category:BillingScenarioClass?,
        loadHundredths:Long?,singlePhase:Boolean?,normal:Boolean,residential:Boolean,
        tariffReviewed:Boolean,now:Long):BillingChange.Period?{
        if(meter !in 0..1 || !normal || !residential || !tariffReviewed || billingMonth==null ||
            nextReading==null || category==null || billRevision !in 1..100_000)return null
        val binding=registry.meters.getOrNull(meter)?.binding ?:return null
        val today=MeterAccounting.date(now)
        if(today<billDate || today>=nextReading || billingMonth.year !in 2000..2100 ||
            (loadHundredths!=null && loadHundredths !in 1..499))return null
        val schedule=IescoTariff2026.catalog.forWindow(BillingWindow(billDate,nextReading,true)) ?:return null
        if(category==BillingScenarioClass.LIFELINE && (singlePhase!=true || loadHundredths==null || loadHundredths !in 1L..100L))return null
        val change=BillingChange.Period(meter,binding.accountEpoch,binding.sourceEpoch,billingMonth,billDate,
            nextReading,billRevision,loadHundredths,singlePhase,category,schedule.version)
        return runCatching{BillingEvidenceCodec.encodeChange(change);change}.getOrNull()
    }
}
