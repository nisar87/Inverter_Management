package pk.nisar.solarmaster.core

import java.time.LocalDate

/** Private, locally owner-reviewed correspondence between the enrolled account,
 * physical slot, and the actual counter. The product's identity review flow must
 * supply this; never manufacture it from a server binding, token, bill date or
 * currently selected slot. It is NOT transmitted or logged. */
internal data class LocalBillingAssociation(
    val streamId:String,val meter:Int,val accountEpoch:String,val sourceEpoch:String,val bindingRev:Long,
    val confirmedAt:Long,val counterFingerprint:String,val loadGeneration:String
)

/** Transactionally captured existing ledger evidence. No tariffs or invoice
 * arithmetic. The selection row identity is checked before constructing this. */
internal data class BillingLedgerCapture(
    val meter:Int,val activeMeter:Int?,val selectionId:String?,val selectedAt:Long?,val observedAt:Long?,
    val counterFingerprint:String,val loadGeneration:String,val sourceRecordedAt:Long,
    val billReading:LocalDate?,val billRevision:Int?,val billSavedAt:Long?,
    val billingAnchor:UsageAnchor?,val calendarAnchor:UsageAnchor?,val allowance:MeterAllowance,
    val qualifiedDays:List<DailyUse>,val capturedAt:Long,val reviewPending:Boolean
)
internal enum class BillingEvidenceIssue{
    AUTHORITY_UNCONFIRMED,REGISTRY_UNAVAILABLE,ASSOCIATION_UNCONFIRMED,ACCOUNT_OR_SOURCE_CHANGED,
    METER_NOT_CONFIRMED_ACTIVE,STALE_COUNTER,BILLING_WINDOW_UNCONFIRMED,BILL_REFERENCE_CHANGED,
    BASELINE_REVIEW_REQUIRED,USAGE_UNCERTAIN,INSUFFICIENT_DAILY_EVIDENCE,FORECAST_UNAVAILABLE
}

/** The lead-to-quality adapter contract, not a cost projection. Exactly one
 * physical slot can qualify for the current whole-house forecast. The finance
 * engine must still validate the actual catalog/version and all scenarios. */
internal data class VerifiedBillingInput(
    val streamId:String,val registryRev:Long,val accountEpoch:String,val sourceEpoch:String,
    val meter:Int,val selectionId:String,val observedAt:Long,val selectedAt:Long,val generatedAt:Long,
    val terms:BillingChange.Period,val billingUsage:WindowUsage,val outlook:Outlook
)
internal sealed class BillingInputResult{
    data class Available(val input:VerifiedBillingInput):BillingInputResult()
    data class Unavailable(val reason:BillingEvidenceIssue):BillingInputResult()
}

internal object BillingInputPolicy{
    /** Strictly qualify whole-house days from one reviewed source interval.
     * Use the existing meter model's daily-use calculation; add only the
     * coverage checks needed for authoritative finance. The new product grid
     * model is to be used at combined integration, rather than forked here. */
    fun completeDays(observations:List<CounterObservation>,today:LocalDate,notBefore:Long):List<DailyUse>{
        val obs=observations.filter{it.atMs>=notBefore}.sortedBy{it.atMs}
        val daily=MeterOutlook.dailyUse(obs,today)
        return daily.filter{d->
            val from=MeterAccounting.startOf(d.date);val to=MeterAccounting.startOf(d.date.plusDays(1))
            val a=obs.indexOfLast{it.atMs<=from};val b=obs.indexOfFirst{it.atMs>=to}
            a>=0 && b>a && from>=notBefore && from-obs[a].atMs<=MeterOutlook.MAX_BOUNDARY_GAP_MS &&
                obs[b].atMs-to<=MeterOutlook.MAX_BOUNDARY_GAP_MS &&
                (a+1..b).all{i->obs[i].atMs-obs[i-1].atMs in 1..7_200_000L &&
                    obs[i-1].raw>=0 && obs[i].raw>=obs[i-1].raw}
        }
    }
    fun prepare(registry:BillingRegistryView,association:LocalBillingAssociation?,capture:BillingLedgerCapture,
        now:Long):BillingInputResult{
        fun no(issue:BillingEvidenceIssue)=BillingInputResult.Unavailable(issue)
        val a=association ?:return no(BillingEvidenceIssue.ASSOCIATION_UNCONFIRMED)
        if(a.meter !in 0..1 || capture.meter!=a.meter || !BillingEvidenceCodec.validEpoch(a.streamId) ||
            !BillingEvidenceCodec.validEpoch(a.accountEpoch) || !BillingEvidenceCodec.validEpoch(a.sourceEpoch) ||
            a.confirmedAt !in 1..now || a.loadGeneration.isBlank() ||
            !a.counterFingerprint.matches(Regex("[0-9a-f]{64}")))
            return no(BillingEvidenceIssue.ASSOCIATION_UNCONFIRMED)
        val m=registry.meters.getOrNull(a.meter) ?:return no(BillingEvidenceIssue.ACCOUNT_OR_SOURCE_CHANGED)
        val binding=m.binding
        if(registry.streamId!=a.streamId || m.meter!=a.meter || binding==null ||
            binding.accountEpoch!=a.accountEpoch || binding.sourceEpoch!=a.sourceEpoch ||
            binding.rev!=a.bindingRev || a.confirmedAt<binding.confirmedAt ||
            capture.counterFingerprint!=a.counterFingerprint || capture.loadGeneration!=a.loadGeneration)
            return no(BillingEvidenceIssue.ACCOUNT_OR_SOURCE_CHANGED)
        if(capture.reviewPending)return no(BillingEvidenceIssue.BASELINE_REVIEW_REQUIRED)
        if(capture.activeMeter!=a.meter || !SelectionIdentity.valid(capture.selectionId))
            return no(BillingEvidenceIssue.METER_NOT_CONFIRMED_ACTIVE)
        val selected=capture.selectedAt ?:return no(BillingEvidenceIssue.STALE_COUNTER)
        val observed=capture.observedAt ?:return no(BillingEvidenceIssue.STALE_COUNTER)
        if(capture.capturedAt !in observed..now || now-capture.capturedAt>30_000 ||
            selected<=0 || observed<selected || observed<a.confirmedAt ||
            !MeterAccounting.isRecent(observed,now) || capture.sourceRecordedAt !in 1..observed)
            return no(BillingEvidenceIssue.STALE_COUNTER)
        val confirmed=m.period
        val t=confirmed?.change
        val today=MeterAccounting.date(now)
        if(confirmed==null || !confirmed.usable || t==null || t.meter!=a.meter ||
            t.accountEpoch!=a.accountEpoch || t.sourceEpoch!=a.sourceEpoch ||
            today<t.previousReading || today>=t.reading)
            return no(BillingEvidenceIssue.BILLING_WINDOW_UNCONFIRMED)
        val billSaved=capture.billSavedAt
        if(capture.billReading!=t.previousReading || capture.billRevision!=t.startBillRevision ||
            billSaved==null || billSaved !in 1..observed)
            return no(BillingEvidenceIssue.BILL_REFERENCE_CHANGED)
        // An account replacement or a new local association must be followed
        // by explicit new baselines. Old account usage cannot carry over.
        val anchor=capture.billingAnchor
        val plan=capture.calendarAnchor
        val earliest=maxOf(a.confirmedAt,binding.confirmedAt,capture.sourceRecordedAt,billSaved)
        if(anchor==null || plan==null || anchor.periodStart!=t.previousReading ||
            plan.periodStart!=today.withDayOfMonth(1) ||
            anchor.atMs !in earliest..observed || plan.atMs !in earliest..observed)
            return no(BillingEvidenceIssue.BASELINE_REVIEW_REQUIRED)
        val used=capture.allowance.billing
        val cal=capture.allowance.calendar
        if(capture.allowance.billStart!=t.previousReading || used==null || cal==null ||
            !used.complete || used.uncertain!=0L || !cal.complete ||
            cal.uncertain!=0L || used.assigned !in 0..BillingEvidenceCodec.MAX_UNITS ||
            cal.assigned !in 0..BillingEvidenceCodec.MAX_UNITS)
            return no(BillingEvidenceIssue.USAGE_UNCERTAIN)
        val daily=capture.qualifiedDays
        val first=MeterAccounting.date(a.confirmedAt).plusDays(1)
        if(daily.size !in MeterOutlook.MIN_RELIABLE_DAYS..MeterOutlook.LOOKBACK_DAYS ||
            daily.map{it.date}.distinct().size!=daily.size ||
            daily.any{it.date !in maxOf(first,today.minusDays(MeterOutlook.LOOKBACK_DAYS.toLong()))..today.minusDays(1) ||
                it.hundredths !in 0..BillingEvidenceCodec.MAX_UNITS})
            return no(BillingEvidenceIssue.INSUFFICIENT_DAILY_EVIDENCE)
        // Scenario: this confirmed active meter remains selected. The same
        // whole-house demand must not also be projected onto the other slot.
        val outlook=MeterOutlook.evaluate(OutlookInput(today,daily,cal.assigned,used.assigned,t.reading,null,now,observed))
        val w=outlook.billing
        if(outlook.quality!=DataQuality.GOOD || outlook.scope!=OutlookScope.CALENDAR_AND_BILLING ||
            w==null || w.windowEnd!=t.reading || w.usedUpper!=used.assigned ||
            w.lowEnd<used.assigned || w.typicalEnd<w.lowEnd || w.highEnd<w.typicalEnd ||
            w.highEnd>BillingEvidenceCodec.MAX_UNITS)
            return no(BillingEvidenceIssue.FORECAST_UNAVAILABLE)
        return BillingInputResult.Available(VerifiedBillingInput(registry.streamId,registry.rev,a.accountEpoch,a.sourceEpoch,
            a.meter,capture.selectionId!!,observed,selected,now,t,used,outlook))
    }
}
