package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.MeterRepository

/** On-demand master-only evidence adapter. The quality engine consumes the
 * returned typed input after integration. No additional worker, local account
 * enrollment, vendor polling or tariff calculation is introduced. */
internal object BillingEvidenceRepository{
    fun prepare(association:LocalBillingAssociation?):BillingInputResult{
        fun no(reason:BillingEvidenceIssue)=BillingInputResult.Unavailable(reason)
        if(!DeviceLinkRepository.member || !DeviceLinkRepository.mayRunAutonomous())
            return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        val proof=association ?:return no(BillingEvidenceIssue.ASSOCIATION_UNCONFIRMED)
        val session=DeviceLinkRepository.liveSession() ?:return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        val gen=DeviceLinkRepository.state.value.status?.generation
            ?:return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        val began=DeviceLinkRepository.monoClock()
        fun current()=session.current() && DeviceLinkRepository.mayRunAutonomous() &&
            DeviceLinkRepository.state.value.status?.generation==gen &&
            Store.loadGeneration()==proof.loadGeneration &&
            DeviceLinkRepository.monoClock()-began in 0..30_000
        if(!current())return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
        val result=session.link.billingEvidence(proof.streamId)
        val registry=result.value ?:return no(BillingEvidenceIssue.REGISTRY_UNAVAILABLE)
        if(!result.ok || !current())return no(BillingEvidenceIssue.AUTHORITY_UNCONFIRMED)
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
