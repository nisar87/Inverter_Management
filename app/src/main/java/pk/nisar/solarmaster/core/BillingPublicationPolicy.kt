package pk.nisar.solarmaster.core

/** Local sync qualification. A cursor alone is insufficient: refused or
 * deferred rows and unresolved local disagreements must not be priced. */
internal data class BillingSyncEvidence(
    val committedCursor:Long,val pendingMeterOrBill:Boolean,val unresolvedConflict:Boolean
){
    fun covers(f:FinanceFence)=committedCursor>=f.requiredCursor &&
        !pendingMeterOrBill && !unresolvedConflict
}

/** Compare independent server and local evidence. Do not construct local
 * proof, ledger capture, billing terms or sync progress from the fence. */
internal object BillingPublicationPolicy{
    fun matches(f:FinanceFence,r:BillingRegistryView,a:LocalBillingAssociation,
        c:BillingLedgerCapture,i:VerifiedBillingInput,sync:BillingSyncEvidence,now:Long):Boolean{
        if(!sync.covers(f) || c.reviewPending || f.meter !in 0..1 ||
            now-i.generatedAt !in 0..30_000L || !MeterAccounting.isRecent(f.observedAt,now))return false
        val slot=r.meters.getOrNull(f.meter) ?:return false
        val binding=slot.binding ?:return false
        val period=slot.period ?:return false
        val terms=period.change
        if(!period.usable || slot.meter!=f.meter || terms!=i.terms ||
            r.streamId!=f.streamId || r.rev!=f.registryRev ||
            binding.accountEpoch!=f.accountEpoch || binding.sourceEpoch!=f.sourceEpoch ||
            binding.rev!=f.bindingRev || period.rev!=f.periodRev ||
            terms.previousReading!=f.billReading || terms.reading!=f.reading ||
            terms.billingMonth!=f.billingMonth || terms.startBillRevision!=f.billRevision ||
            terms.assumedClass!=f.assumedClass || terms.tariffVersion!=f.tariffVersion)return false
        if(a.streamId!=f.streamId || a.meter!=f.meter || a.accountEpoch!=f.accountEpoch ||
            a.sourceEpoch!=f.sourceEpoch || a.bindingRev!=f.bindingRev ||
            a.counterFingerprint!=c.counterFingerprint || a.loadGeneration!=c.loadGeneration ||
            a.confirmedAt<binding.confirmedAt)return false
        if(i.streamId!=f.streamId || i.registryRev!=f.registryRev ||
            i.accountEpoch!=f.accountEpoch || i.sourceEpoch!=f.sourceEpoch ||
            i.meter!=f.meter || i.selectionId!=f.selectionId || i.selectedAt!=f.selectedAt ||
            i.observedAt!=f.observedAt || i.billingUsage!=c.allowance.billing)return false
        if(c.meter!=f.meter || c.activeMeter!=f.meter || c.selectionId!=f.selectionId ||
            c.selectedAt!=f.selectedAt || c.observedAt!=f.observedAt || c.sourceRecordedAt!=f.sourceAt ||
            c.billReading!=f.billReading || c.billRevision!=f.billRevision || c.billSavedAt!=f.billSavedAt ||
            c.billingAnchor?.atMs!=f.billingAnchorAt || c.billingAnchor?.periodStart!=f.billReading ||
            c.calendarAnchor?.atMs!=f.calendarAnchorAt || c.calendarAnchor?.periodStart!=f.calendarStart)return false
        val today=MeterAccounting.date(now)
        return f.calendarStart==today.withDayOfMonth(1) && today>=f.billReading && today<f.reading
    }

    /** The quality engine computes amounts. The adapter must carry the exact
     * already-verified conditional usage range, without repricing a different
     * meter or inventing narrower scenarios. Wire validation is separate. */
    fun matchesProjection(i:VerifiedBillingInput,p:SharedFinanceProjection):Boolean{
        val w=i.outlook.billing ?:return false
        return p.usedHundredths==i.billingUsage.assigned && p.qualifiedDays==i.outlook.qualifiedDays &&
            p.low.unitsHundredths==w.lowEnd && p.typical.unitsHundredths==w.typicalEnd &&
            p.high.unitsHundredths==w.highEnd &&
            runCatching{SharedFinanceCodec.encodeProjection(p);true}.getOrDefault(false)
    }
}
