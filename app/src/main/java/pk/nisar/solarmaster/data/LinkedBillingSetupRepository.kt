package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.BillIdentityRepository
import pk.nisar.solarmaster.data.db.BillRecord
import pk.nisar.solarmaster.data.db.MeterRepository
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/** Explicit owner setup. Uses the current master, a fresh physical selection
 * and counter, actual confirmed local bill, and compare-and-set server registry.
 * Never changes meter selection, creates a baseline, polls a vendor, or acts on
 * electrical equipment. No account IDs, hashes or proof are uploaded. */
internal object LinkedBillingSetupRepository{
    internal data class ReviewContext(val meter:Int,val registry:BillingRegistryView,
        val source:MeterRepository.ReviewSource,val scope:String,val load:String)
    internal data class AccountReview(val context:ReviewContext,
        val candidate:BillIdentityRepository.AccountCandidate,val privateIdentity:String,
        val priorProof:String?,val binding:BillingChange?)
    internal data class PeriodReview(val context:ReviewContext,val bill:BillRecord,
        val privateIdentity:String,val privateProof:String,val terms:BillingChange.Period)
    private val accounts=SetupReviewGate<AccountReview>()
    private val periods=SetupReviewGate<PeriodReview>()

    private class Session(val link:DeviceLinkRepository.LiveSession,val generation:Long,
        val scope:String,val load:String,val began:Long){
        fun current()=link.current() && DeviceLinkRepository.member &&
            DeviceLinkRepository.mayRunAutonomous() &&
            DeviceLinkRepository.state.value.status?.generation==generation &&
            DeviceLinkRepository.billingProofScope()==scope && Store.loadGeneration()==load &&
            DeviceLinkRepository.monoClock()-began in 0..30_000L
    }
    private fun session():Session?{
        if(!DeviceLinkRepository.member || !DeviceLinkRepository.mayRunAutonomous())return null
        val generation=DeviceLinkRepository.state.value.status?.generation ?:return null
        val scope=DeviceLinkRepository.billingProofScope() ?:return null
        val link=DeviceLinkRepository.liveSession() ?:return null
        return Session(link,generation,scope,Store.loadGeneration(),DeviceLinkRepository.monoClock()).takeIf{it.current()}
    }
    private fun ledgerReady():Boolean{
        val sync=DeviceLinkRepository.financeSyncEvidence() ?:return false
        return !sync.pendingMeterOrBill && !sync.unresolvedConflict
    }
    // A locally empty outbox is not proof that all remote bills and meter
    // events have arrived. This is a read-only check, never advances a cursor.
    private fun remoteLedgerReady(s:Session):Boolean{
        val sync=DeviceLinkRepository.financeSyncEvidence() ?:return false
        if(sync.pendingMeterOrBill || sync.unresolvedConflict || !s.current())return false
        val page=s.link.link.sharedState(sync.committedCursor,
            listOf("meter.row","meter.select","meter.observation","bill.record"))
        val p=page.value ?:return false
        return page.ok && p.rev>=sync.committedCursor && p.events.isEmpty() && !p.more &&
            p.floors.values.all{it<=sync.committedCursor} && s.current() &&
            DeviceLinkRepository.financeSyncEvidence()==sync
    }
    private fun context(s:Session,meter:Int):ReviewContext?{
        if(meter !in 0..1 || !s.current() || !ledgerReady())return null
        val response=s.link.link.billingEvidence()
        val registry=response.value ?:return null
        if(!response.ok || !s.current())return null
        val source=MeterRepository.billingReviewSource(meter,System.currentTimeMillis()) ?:return null
        if(!s.current() || !remoteLedgerReady(s))return null
        return ReviewContext(meter,registry,source,s.scope,s.load)
    }
    private fun sourceCurrent(s:Session,c:ReviewContext):Boolean=
        s.current() && c.scope==s.scope && c.load==s.load &&
            MeterRepository.billingReviewSource(c.meter,System.currentTimeMillis())==c.source && s.current()
    private fun identity(meter:Int)=LinkedFinanceCoordinator.identity(meter)

    private fun captureAccount(s:Session,meter:Int,key:BillIdentityKey,bill:BillRecord,
        newAccount:String,newSource:String,replace:Boolean=false):AccountReview?{
        val c=context(s,meter) ?:return null
        // CP1-07: the account's authoritative identity on the server. A bound slot only ever accepts its own account.
        val accountDigest=BillAccountDigest.of(c.registry.streamId,key) ?:return null
        val bound=c.registry.meters[meter].binding
        if(c.registry.meters.getOrNull(1-meter)?.binding?.accountDigest==accountDigest)return null
        val candidate=(if(replace)BillIdentityRepository.replacementCandidate(meter,key,bill)
            else BillIdentityRepository.linkedCandidate(meter,key,bill)) ?:return null
        val proposed=candidate.registered.map{it.model()}.let{rows->
            if(candidate.route.status==BillRouteStatus.REGISTER)rows+RegisteredBillMeter(meter,key) else rows
        }
        val digest=BillRouting.reviewedDigest(meter,proposed) ?:return null
        val prior=Store.billingProof(meter)
        val proof=prior?.let(BillingProofPolicy::decode)
        if(prior!=null && proof==null)return null
        if(!BillingSetupPolicy.compatiblePrior(proof,c.registry,meter,digest,c.source.fingerprint,c.load))return null
        val b=bound
        val change:BillingChange?=when{
            replace->{
                // An explicit replacement of the exact binding in force, with a new account epoch. Never inferred.
                if(b==null || b.accountDigest==accountDigest)return null
                BillingChange.Replace(meter,newAccount,b.accountEpoch,b.sourceEpoch,accountDigest)
            }
            b==null->BillingSetupPolicy.bindingChange(c.registry,meter,c.source.fingerprint,c.load,
                Store.billingProof(1-meter)?.let(BillingProofPolicy::decode),identity(1-meter),
                c.scope,System.currentTimeMillis(),newAccount,newSource)?.copy(accountDigest=accountDigest) ?:return null
            b.accountDigest!=null->if(b.accountDigest==accountDigest)null else return null
            // A binding recorded before digests: only the phone that already holds this account for the slot may identify it.
            candidate.route.status==BillRouteStatus.MATCHED->BillingChange.Identify(meter,b.accountEpoch,accountDigest)
            else->return null
        }
        return AccountReview(c,candidate,digest,prior,change).takeIf{sourceCurrent(s,c)}
    }

    @Synchronized fun beginAccount(meter:Int,key:BillIdentityKey,bill:BillRecord,replace:Boolean=false):SetupTicket<AccountReview>?{
        accounts.invalidate();periods.invalidate()
        val s=session() ?:return null
        val r=captureAccount(s,meter,key,bill,BillingEvidenceCodec.newEpoch(),BillingEvidenceCodec.newEpoch(),replace) ?:return null
        return accounts.issue(r,s.generation,DeviceLinkRepository.monoClock())
    }
    @Synchronized fun cancelAccount(ticket:SetupTicket<AccountReview>)=accounts.cancel(ticket)

    /** No automatic retries with a new epoch. An uncertain/partial outcome
     * requires explicit rereview of the existing binding and exact bill.
     * The private identity is stored only after server acknowledgement/readback. */
    @Synchronized fun confirmAccount(ticket:SetupTicket<AccountReview>,physicallyReviewed:Boolean):Boolean{
        val s=session() ?:run{accounts.cancel(ticket);return false}
        if(!accounts.consume(ticket,s.generation,DeviceLinkRepository.monoClock(),physicallyReviewed))return false
        val expected=ticket.review
        val c=expected.context
        val change=expected.binding
        fun current()=s.current() && ticket.fresh(s.generation,DeviceLinkRepository.monoClock()) &&
            Store.billingProof(c.meter)==expected.priorProof
        val replace=change is BillingChange.Replace
        val reread=captureAccount(s,c.meter,expected.candidate.key,expected.candidate.bill,
            when(change){is BillingChange.Bind->change.accountEpoch;is BillingChange.Replace->change.accountEpoch;else->BillingEvidenceCodec.newEpoch()},
            (change as? BillingChange.Bind)?.sourceEpoch ?:BillingEvidenceCodec.newEpoch(),replace)
        if(reread!=expected || !current() || !sourceCurrent(s,c))return false
        if(change!=null){
            val result=s.link.link.confirmBillingEvidence(c.registry.streamId,s.generation,c.registry.rev,
                UUID.randomUUID().toString(),change)
            if(!result.ok || !current())return false
        }
        val result=s.link.link.billingEvidence(c.registry.streamId)
        val registry=result.value ?:return false
        val b=registry.meters[c.meter].binding ?:return false
        if(!result.ok || !current() || !sourceCurrent(s,c))return false
        when(change){
            null->if(registry!=c.registry)return false
            is BillingChange.Identify->if(registry.rev!=c.registry.rev+1 || b.accountEpoch!=change.accountEpoch ||
                b.accountDigest!=change.accountDigest || registry.meters[1-c.meter]!=c.registry.meters[1-c.meter])return false
            is BillingChange.Bind,is BillingChange.Replace->{
                val source=if(change is BillingChange.Bind)change.sourceEpoch else (change as BillingChange.Replace).sourceEpoch
                val digest=if(change is BillingChange.Bind)change.accountDigest else (change as BillingChange.Replace).accountDigest
                if(registry.rev!=c.registry.rev+1 || b.rev!=registry.rev ||
                    b.accountEpoch!=change.accountEpoch || b.sourceEpoch!=source || b.accountDigest!=digest ||
                    registry.meters[1-c.meter]!=c.registry.meters[1-c.meter] ||
                    registry.meters[c.meter].period!=null || registry.meters[c.meter].months.isNotEmpty())return false
            }
            else->return false
        }
        // Repeated review of a still-valid proof must not reset its original
        // timestamp, invalidate good baselines, or restart the learning window.
        val prior=expected.priorProof?.let(BillingProofPolicy::decode)
        val now=System.currentTimeMillis()
        if(prior!=null && expected.candidate.route.status==BillRouteStatus.MATCHED &&
            BillingProofPolicy.matches(prior,registry,expected.privateIdentity,s.scope,s.load,now) &&
            prior.review.counterFingerprint==c.source.fingerprint && identity(c.meter)==expected.privateIdentity)
            return current() && sourceCurrent(s,c)
        if(!(if(replace)BillIdentityRepository.replaceReviewedLinked(expected.candidate,{current()},now)
            else BillIdentityRepository.registerReviewedLinked(expected.candidate,{current()},now)))return false
        if(!current() || !sourceCurrent(s,c) || identity(c.meter)!=expected.privateIdentity)return false
        val review=BillingReviewContext(registry.streamId,registry.rev,c.meter,b.accountEpoch,b.sourceEpoch,
            b.rev,b.confirmedAt,expected.privateIdentity,s.scope,c.source.fingerprint,s.load,c.source.selectionId)
        val check=s.link.link.billingEvidence(registry.streamId)
        if(!check.ok || check.value!=registry || !current() || !sourceCurrent(s,c) ||
            identity(c.meter)!=expected.privateIdentity)return false
        val proof=BillingProofPolicy.confirm(review,review,true,System.currentTimeMillis()) ?:return false
        if(!current())return false
        return Store.writeBillingProof(c.meter,BillingProofPolicy.encode(proof),s.load,s.scope)
    }

    private fun capturePeriod(s:Session,meter:Int,bill:BillRecord,month:YearMonth?,next:LocalDate?,
        category:BillingScenarioClass?,load:Long?,singlePhase:Boolean?,normal:Boolean,
        residential:Boolean,tariffReviewed:Boolean):PeriodReview?{
        val c=context(s,meter) ?:return null
        val raw=Store.billingProof(meter) ?:return null
        val proof=BillingProofPolicy.decode(raw) ?:return null
        val digest=identity(meter) ?:return null
        val now=System.currentTimeMillis()
        if(proof.review.meter!=meter || proof.review.counterFingerprint!=c.source.fingerprint ||
            !BillingProofPolicy.matches(proof,c.registry,digest,c.scope,c.load,now) ||
            BillIdentityRepository.latestReviewedBill(meter)!=bill)return null
        val date=runCatching{LocalDate.parse(bill.details.readingDate)}.getOrNull() ?:return null
        val terms=BillingSetupPolicy.period(c.registry,meter,date,bill.revision,month,next,category,
            load,singlePhase,normal,residential,tariffReviewed,now) ?:return null
        return PeriodReview(c,bill,digest,raw,terms).takeIf{sourceCurrent(s,c)}
    }

    @Synchronized fun beginPeriod(meter:Int,bill:BillRecord,month:YearMonth?,next:LocalDate?,
        category:BillingScenarioClass?,load:Long?,singlePhase:Boolean?,normal:Boolean,
        residential:Boolean,tariffReviewed:Boolean):SetupTicket<PeriodReview>?{
        accounts.invalidate();periods.invalidate()
        val s=session() ?:return null
        val r=capturePeriod(s,meter,bill,month,next,category,load,singlePhase,normal,residential,tariffReviewed)
            ?:return null
        return periods.issue(r,s.generation,DeviceLinkRepository.monoClock())
    }
    @Synchronized fun cancelPeriod(ticket:SetupTicket<PeriodReview>)=periods.cancel(ticket)
    @Synchronized fun confirmPeriod(ticket:SetupTicket<PeriodReview>,reviewed:Boolean):Boolean{
        val s=session() ?:run{periods.cancel(ticket);return false}
        if(!periods.consume(ticket,s.generation,DeviceLinkRepository.monoClock(),reviewed))return false
        val r=ticket.review
        val c=r.context;val t=r.terms
        fun current()=s.current() && ticket.fresh(s.generation,DeviceLinkRepository.monoClock()) &&
            Store.billingProof(c.meter)==r.privateProof && identity(c.meter)==r.privateIdentity &&
            BillIdentityRepository.latestReviewedBill(c.meter)==r.bill
        val check=capturePeriod(s,c.meter,r.bill,t.billingMonth,t.reading,t.assumedClass,t.sanctionedLoadHundredthsKw,
            t.singlePhase,true,true,true)
        if(check!=r || !current() || !sourceCurrent(s,c))return false
        val prior=c.registry.meters[c.meter].period
        if(prior?.change==t && prior.usable)return true
        val result=s.link.link.confirmBillingEvidence(c.registry.streamId,s.generation,c.registry.rev,
            UUID.randomUUID().toString(),t)
        if(!result.ok || !current())return false
        val read=s.link.link.billingEvidence(c.registry.streamId)
        val view=read.value ?:return false
        val confirmed=view.meters[c.meter].period ?:return false
        return read.ok && view.rev==c.registry.rev+1 && confirmed.rev==view.rev && confirmed.usable &&
            confirmed.change==t && view.meters[c.meter].binding==c.registry.meters[c.meter].binding &&
            current() && sourceCurrent(s,c)
    }
}
