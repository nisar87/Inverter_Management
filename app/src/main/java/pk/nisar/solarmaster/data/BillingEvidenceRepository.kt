package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.MeterRepository

/** On-demand master-only evidence adapter. The quality engine consumes the
 * returned typed input after integration. No additional worker, local account
 * enrollment, vendor polling or tariff calculation is introduced. */
internal object BillingEvidenceRepository{
    /** UI calls beginReview only from the actual local BillIdentity registry.
     * No raw account identity or synthetic digest may be supplied by a viewer.
     * This hook is not automatically invoked during background collection. */
    fun beginReview(meter:Int,reviewedIdentity:()->String?):BillingReviewContext?{
        if(meter !in 0..1 || !DeviceLinkRepository.member || !DeviceLinkRepository.mayRunAutonomous())return null
        val identity=reviewedIdentity()?.takeIf{it.matches(Regex("[0-9a-f]{64}"))} ?:return null
        val session=DeviceLinkRepository.liveSession() ?:return null
        val scope=DeviceLinkRepository.billingProofScope() ?:return null
        val load=Store.loadGeneration()
        val began=DeviceLinkRepository.monoClock()
        fun current()=session.current() && DeviceLinkRepository.mayRunAutonomous() &&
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

    fun confirmReview(expected:BillingReviewContext,physicallyReviewed:Boolean,
        reviewedIdentity:()->String?):Boolean{
        if(!physicallyReviewed)return false
        val current=beginReview(expected.meter,reviewedIdentity)
        val p=BillingProofPolicy.confirm(expected,current,true,System.currentTimeMillis()) ?:return false
        if(!DeviceLinkRepository.mayRunAutonomous() || reviewedIdentity()!=expected.privateIdentityDigest)return false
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

    private fun prepare(privateProof:BillingPrivateProof,reviewedIdentity:()->String?):BillingInputResult{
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
        if(input is BillingInputResult.Available && !MeterRepository.billingCaptureStillCurrent(capture))
            return no(BillingEvidenceIssue.BASELINE_REVIEW_REQUIRED)
        return input.takeIf{current()} ?:no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
    }
}
