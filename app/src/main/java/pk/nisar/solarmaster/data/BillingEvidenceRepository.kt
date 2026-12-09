package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.MeterRepository

/** On-demand master-only evidence adapter. The quality engine consumes the
 * returned typed input after integration. No additional worker, local account
 * enrollment, vendor polling or tariff calculation is introduced. */
internal object BillingEvidenceRepository{
    private val reviews=BillingReviewGate()
    private fun generation():Long?=DeviceLinkRepository.state.value.status?.generation
        ?.takeIf{it>0 && DeviceLinkRepository.mayRunAutonomous()}

    /** UI calls beginReview only from the actual local BillIdentity registry.
     * No raw account identity or synthetic digest may be supplied by a viewer.
     * This hook is not automatically invoked during background collection. */
    @Synchronized fun beginReview(meter:Int,reviewedIdentity:()->String?):BillingReviewTicket?{
        reviews.invalidate()
        val gen=generation() ?:return null
        val context=captureReview(meter,reviewedIdentity,gen) ?:return null
        if(generation()!=gen)return null
        return reviews.issue(context,gen,DeviceLinkRepository.monoClock())
    }

    @Synchronized fun cancelReview(ticket:BillingReviewTicket){reviews.cancel(ticket)}

    private fun captureReview(meter:Int,reviewedIdentity:()->String?,gen:Long):BillingReviewContext?{
        if(meter !in 0..1 || !DeviceLinkRepository.member || !DeviceLinkRepository.mayRunAutonomous())return null
        val identity=reviewedIdentity()?.takeIf{it.matches(Regex("[0-9a-f]{64}"))} ?:return null
        val session=DeviceLinkRepository.liveSession() ?:return null
        val scope=DeviceLinkRepository.billingProofScope() ?:return null
        val load=Store.loadGeneration()
        val began=DeviceLinkRepository.monoClock()
        fun current()=session.current() && generation()==gen &&
            DeviceLinkRepository.billingProofScope()==scope && Store.loadGeneration()==load &&
            reviewedIdentity()==identity && DeviceLinkRepository.monoClock()-began in 0..15_000
        val result=session.link.billingEvidence()
        val registry=result.value ?:return null
        if(!result.ok || !current())return null
        val binding=registry.meters.getOrNull(meter)?.binding ?:return null
        val source=MeterRepository.billingReviewSource(meter,System.currentTimeMillis()) ?:return null
        if(!current())return null
        return BillingReviewContext(registry.streamId,registry.rev,meter,binding.accountEpoch,binding.sourceEpoch,
            binding.rev,binding.confirmedAt,identity,scope,source.fingerprint,load,source.selectionId).takeIf{it.valid()}
    }

    @Synchronized fun confirmReview(ticket:BillingReviewTicket,physicallyReviewed:Boolean,
        reviewedIdentity:()->String?):Boolean{
        val gen=generation() ?:run{reviews.cancel(ticket);return false}
        if(!reviews.consume(ticket,gen,DeviceLinkRepository.monoClock(),physicallyReviewed))return false
        val expected=ticket.context
        val current=captureReview(expected.meter,reviewedIdentity,gen)
        fun fresh()=generation()==gen && ticket.fresh(gen,DeviceLinkRepository.monoClock()) &&
            reviewedIdentity()==expected.privateIdentityDigest &&
            DeviceLinkRepository.billingProofScope()==expected.linkScope && Store.loadGeneration()==expected.loadGeneration
        if(!fresh())return false
        val source=MeterRepository.billingReviewSource(expected.meter,System.currentTimeMillis()) ?:return false
        if(source.selectionId!=expected.selectionId || source.fingerprint!=expected.counterFingerprint || !fresh())return false
        val p=BillingProofPolicy.confirm(expected,current,true,System.currentTimeMillis()) ?:return false
        if(!fresh())return false
        return Store.writeBillingProof(expected.meter,BillingProofPolicy.encode(p),expected.loadGeneration,expected.linkScope)
    }

    /** Forecast input only from a durable, owner-reviewed private proof and
     * the still-current local identity registry. No automatic proof creation. */
    fun prepareFor(meter:Int,reviewedIdentity:()->String?):BillingInputResult{
        fun no(reason:BillingEvidenceIssue)=BillingInputResult.Unavailable(reason)
        if(meter !in 0..1 || !DeviceLinkRepository.member || !DeviceLinkRepository.mayRunAutonomous())
            return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        val proof=Store.billingProof(meter)?.let(BillingProofPolicy::decode)
            ?:return no(BillingEvidenceIssue.ASSOCIATION_UNCONFIRMED)
        if(proof.review.meter!=meter)return no(BillingEvidenceIssue.ASSOCIATION_UNCONFIRMED)
        return prepare(proof,reviewedIdentity)
    }

    /** On-demand combined adapter. The caller supplies only the tariff
     * calculation, never the authority, timestamps, proof or ledger fence.
     * No caller is enabled on this independent branch; no new scheduler.
     * A failed or uncertain publication must not be shown as confirmed. */
    @Synchronized fun publishFor(meter:Int,reviewedIdentity:()->String?,
        price:(VerifiedBillingInput)->SharedFinanceProjection?):LinkResult<FinancePublishAck>{
        fun no(reason:String)=LinkResult<FinancePublishAck>(null,409,reason)
        if(meter !in 0..1 || !DeviceLinkRepository.member)return no("authority_unconfirmed")
        val gen=generation() ?:return no("authority_unconfirmed")
        val session=DeviceLinkRepository.liveSession() ?:return no("authority_unconfirmed")
        val scope=DeviceLinkRepository.billingProofScope() ?:return no("authority_unconfirmed")
        val load=Store.loadGeneration()
        val identity=reviewedIdentity() ?:return no("association_unconfirmed")
        val raw=Store.billingProof(meter) ?:return no("association_unconfirmed")
        val proof=BillingProofPolicy.decode(raw) ?:return no("association_unconfirmed")
        val began=DeviceLinkRepository.monoClock()
        fun fresh()=session.current() && generation()==gen &&
            DeviceLinkRepository.billingProofScope()==scope && Store.loadGeneration()==load &&
            Store.billingProof(meter)==raw && reviewedIdentity()==identity &&
            DeviceLinkRepository.monoClock()-began in 0..30_000
        if(proof.review.meter!=meter || !fresh())return no("association_unconfirmed")
        val remote=session.link.financeFence()
        if(!remote.ok || !fresh())return no("finance_fence_unavailable")
        val reply=remote.value ?:return no("finance_fence_unavailable")
        val fence=reply.fence ?:return no("finance_fence_unavailable")
        if(reply.generation!=gen || fence.meter!=meter)return no("finance_fence_changed")
        var captured:Triple<BillingRegistryView,LocalBillingAssociation,BillingLedgerCapture>?=null
        val prepared=prepare(proof,reviewedIdentity){r,a,c,i->
            val sync=DeviceLinkRepository.financeSyncEvidence()
            if(sync!=null && fresh() && BillingPublicationPolicy.matches(fence,r,a,c,i,sync,System.currentTimeMillis())){
                captured=Triple(r,a,c);true
            }else false
        }
        if(prepared !is BillingInputResult.Available)
            return no("billing_evidence_unavailable")
        val (registry,association,capture)=captured ?:return no("finance_fence_changed")
        val input=prepared.input
        if(!fresh())return no("authority_unconfirmed")
        val projection=runCatching{price(input)}.getOrNull() ?:return no("calculation_unavailable")
        if(!BillingPublicationPolicy.matchesProjection(input,projection))return no("calculation_mismatch")
        val sync=DeviceLinkRepository.financeSyncEvidence() ?:return no("ledger_not_ready")
        if(!fresh() || !BillingPublicationPolicy.matches(fence,registry,association,capture,input,sync,System.currentTimeMillis()) ||
            !MeterRepository.billingCaptureStillCurrent(capture))return no("finance_fence_changed")
        // Re-read the actual scoped outbox after the local ledger recheck;
        // the server independently revalidates its fence at receipt.
        val finalSync=DeviceLinkRepository.financeSyncEvidence() ?:return no("ledger_not_ready")
        if(!fresh() || finalSync!=sync || !finalSync.covers(fence))return no("finance_fence_changed")
        val result=session.link.publishFinanceProjection(gen,input.generatedAt,fence,projection)
        return if(fresh())result else no("publication_authority_changed")
    }

    private fun prepare(privateProof:BillingPrivateProof,reviewedIdentity:()->String?,
        accept:((BillingRegistryView,LocalBillingAssociation,BillingLedgerCapture,VerifiedBillingInput)->Boolean)?=null):BillingInputResult{
        val association=privateProof.association()
        fun no(reason:BillingEvidenceIssue)=BillingInputResult.Unavailable(reason)
        if(!DeviceLinkRepository.member || !DeviceLinkRepository.mayRunAutonomous())
            return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        val proof=association
        val identity=reviewedIdentity() ?:return no(BillingEvidenceIssue.ASSOCIATION_UNCONFIRMED)
        val scope=DeviceLinkRepository.billingProofScope() ?:return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        val session=DeviceLinkRepository.liveSession() ?:return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        val gen=DeviceLinkRepository.state.value.status?.generation
            ?:return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        val began=DeviceLinkRepository.monoClock()
        fun current()=session.current() && DeviceLinkRepository.mayRunAutonomous() &&
            DeviceLinkRepository.state.value.status?.generation==gen &&
            Store.loadGeneration()==proof.loadGeneration && DeviceLinkRepository.billingProofScope()==scope &&
            reviewedIdentity()==identity && DeviceLinkRepository.monoClock()-began in 0..30_000
        if(!current())return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        val result=session.link.billingEvidence(proof.streamId)
        val registry=result.value ?:return no(BillingEvidenceIssue.REGISTRY_UNAVAILABLE)
        if(!result.ok || !current())return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        if(!BillingProofPolicy.matches(privateProof,registry,identity,scope,Store.loadGeneration(),System.currentTimeMillis()))
            return no(BillingEvidenceIssue.ACCOUNT_OR_SOURCE_CHANGED)
        val capture=MeterRepository.billingCapture(proof,System.currentTimeMillis())
            ?:return no(BillingEvidenceIssue.BASELINE_REVIEW_REQUIRED)
        if(!current())return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        val input=BillingInputPolicy.prepare(registry,proof,capture,System.currentTimeMillis())
        // Server publication must additionally compare registry revision and
        // current bill/selection evidence; this input is not a publication.
        if(!current())return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        if(input is BillingInputResult.Available){
            if(!MeterRepository.billingCaptureStillCurrent(capture))
                return no(BillingEvidenceIssue.BASELINE_REVIEW_REQUIRED)
            if(accept!=null && !accept(registry,proof,capture,input.input))
                return no(BillingEvidenceIssue.BASELINE_REVIEW_REQUIRED)
        }
        return input.takeIf{current()} ?:no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
    }
}
