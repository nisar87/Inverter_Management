package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate
import java.time.YearMonth

class BillingInputPolicyTest{
    private val today=LocalDate.of(2026,12,9)
    private val now=MeterAccounting.startOf(today)+3600_000
    private val confirmed=MeterAccounting.startOf(today.minusDays(8))
    private val stream="a".repeat(32);private val account="b".repeat(32);private val source="c".repeat(32)
    private val association=LocalBillingAssociation(stream,0,account,source,1,confirmed,"d".repeat(64),"source-one")
    private val terms=BillingChange.Period(0,account,source,YearMonth.of(2026,12),today.minusDays(10),today.plusDays(20),1,
        200,true,BillingScenarioClass.PROTECTED,"catalog-test")
    private val bound=BillingBinding(account,source,confirmed,1)
    private val reg=BillingRegistryView(stream,2,listOf(BillingMeterEvidence(0,bound,ConfirmedBillingPeriod(terms,confirmed,2,true),emptyList()),
        BillingMeterEvidence(1,null,null,emptyList())))
    private val capture=BillingLedgerCapture(0,0,"sel-"+"e".repeat(32),now-60000,now-1000,
        association.counterFingerprint,association.loadGeneration,confirmed-60000,terms.previousReading,1,confirmed-1000,
        UsageAnchor(confirmed,terms.previousReading,10000),UsageAnchor(confirmed,today.withDayOfMonth(1),5000),
        MeterAllowance(WindowUsage(5000,0,true),WindowUsage(10000,0,true),terms.previousReading),
        (7L downTo 1L).map{DailyUse(today.minusDays(it),100)},now,false)
    private fun result(r:BillingRegistryView=reg,a:LocalBillingAssociation?=association,c:BillingLedgerCapture=capture)=
        BillingInputPolicy.prepare(r,a,c,now)
    private fun issue(x:BillingInputResult)=(x as BillingInputResult.Unavailable).reason

    @Test fun onlyTheConfirmedActiveMeterReceivesWholeHouseScenario(){
        val v=(result() as BillingInputResult.Available).input
        assertEquals(0,v.meter);assertEquals(10000L,v.billingUsage.assigned)
        assertEquals(terms.reading,v.outlook.billing!!.windowEnd)
        assertEquals(12000L,v.outlook.billing!!.typicalEnd)
        assertEquals(BillingEvidenceIssue.METER_NOT_CONFIRMED_ACTIVE,issue(result(c=capture.copy(activeMeter=1))))
        assertEquals(BillingEvidenceIssue.METER_NOT_CONFIRMED_ACTIVE,issue(result(c=capture.copy(activeMeter=null))))
    }
    @Test fun localAssociationAndSourceMustMatchTheCurrentAccount(){
        assertEquals(BillingEvidenceIssue.ASSOCIATION_UNCONFIRMED,issue(result(a=null)))
        assertEquals(BillingEvidenceIssue.ACCOUNT_OR_SOURCE_CHANGED,issue(result(a=association.copy(accountEpoch="f".repeat(32)))))
        assertEquals(BillingEvidenceIssue.ACCOUNT_OR_SOURCE_CHANGED,issue(result(c=capture.copy(loadGeneration="new-source"))))
        assertEquals(BillingEvidenceIssue.ACCOUNT_OR_SOURCE_CHANGED,issue(result(c=capture.copy(counterFingerprint="f".repeat(64)))))
    }
    @Test fun staleCounterAndUnusableWindowNeverQualify(){
        assertEquals(BillingEvidenceIssue.STALE_COUNTER,issue(result(c=capture.copy(observedAt=now-300_000))))
        val m=reg.meters[0]
        val bad=reg.copy(meters=listOf(m.copy(period=m.period!!.copy(usable=false)),reg.meters[1]))
        assertEquals(BillingEvidenceIssue.BILLING_WINDOW_UNCONFIRMED,issue(result(r=bad)))
        assertEquals(BillingEvidenceIssue.BILL_REFERENCE_CHANGED,issue(result(c=capture.copy(billRevision=2))))
    }
    @Test fun rebindingRequiresNewReconciliationAndUncertaintyBlocksPrices(){
        assertEquals(BillingEvidenceIssue.BASELINE_REVIEW_REQUIRED,issue(result(c=capture.copy(reviewPending=true))))
        assertEquals(BillingEvidenceIssue.BASELINE_REVIEW_REQUIRED,issue(result(c=capture.copy(billingAnchor=capture.billingAnchor!!.copy(atMs=confirmed-1)))))
        assertEquals(BillingEvidenceIssue.USAGE_UNCERTAIN,issue(result(c=capture.copy(allowance=capture.allowance.copy(billing=WindowUsage(10000,1,true))))))
        assertEquals(BillingEvidenceIssue.USAGE_UNCERTAIN,issue(result(c=capture.copy(allowance=capture.allowance.copy(billing=WindowUsage(10000,0,false))))))
    }
    @Test fun incompleteOrDuplicateDailyEvidenceDoesNotBecomeAProjection(){
        assertEquals(BillingEvidenceIssue.INSUFFICIENT_DAILY_EVIDENCE,issue(result(c=capture.copy(qualifiedDays=capture.qualifiedDays.dropLast(1)))))
        assertEquals(BillingEvidenceIssue.INSUFFICIENT_DAILY_EVIDENCE,issue(result(c=capture.copy(qualifiedDays=List(7){capture.qualifiedDays.first()}))))
    }
    private fun fence()=FinanceFence(0,capture.selectionId!!,capture.selectedAt!!,capture.observedAt!!,
        capture.sourceRecordedAt,terms.previousReading,1,capture.billSavedAt!!,capture.billingAnchor!!.atMs,
        capture.calendarAnchor!!.atMs,capture.calendarAnchor!!.periodStart,20,21,22,stream,reg.rev,account,source,
        bound.rev,reg.meters[0].period!!.rev,terms.reading,terms.billingMonth,terms.tariffVersion,
        terms.assumedClass,"f".repeat(32))

    @Test fun publicationNeedsMatchingIndependentEvidenceAndCompletedSync(){
        val f=fence();val i=(result() as BillingInputResult.Available).input
        val sync=BillingSyncEvidence(22,false,false)
        fun matches(fence:FinanceFence=f,r:BillingRegistryView=reg,a:LocalBillingAssociation=association,
            c:BillingLedgerCapture=capture,v:VerifiedBillingInput=i,s:BillingSyncEvidence=sync,at:Long=now)=
            BillingPublicationPolicy.matches(fence,r,a,c,v,s,at)
        assertTrue(matches())
        assertFalse(matches(s=sync.copy(committedCursor=21)))
        assertFalse(matches(s=sync.copy(pendingMeterOrBill=true)))
        assertFalse(matches(s=sync.copy(unresolvedConflict=true)))
        assertFalse(matches(fence=f.copy(registryRev=3)))
        assertFalse(matches(fence=f.copy(selectionId="sel-"+"a".repeat(32))))
        assertFalse(matches(fence=f.copy(observedAt=f.observedAt-1)))
        assertFalse(matches(fence=f.copy(sourceAt=f.sourceAt-1)))
        assertFalse(matches(fence=f.copy(billRevision=2)))
        assertFalse(matches(fence=f.copy(billingAnchorAt=f.billingAnchorAt-1)))
        assertFalse(matches(fence=f.copy(tariffVersion="different")))
        assertFalse(matches(fence=f.copy(assumedClass=BillingScenarioClass.UNPROTECTED)))
        assertFalse(matches(a=association.copy(loadGeneration="changed")))
        assertFalse(matches(c=capture.copy(reviewPending=true)))
        assertFalse(matches(v=i.copy(terms=i.terms.copy(singlePhase=false))))
        assertFalse(matches(at=now+30_001))
    }

    @Test fun tariffAdapterCannotReplaceTheVerifiedUsageRange(){
        val i=(result() as BillingInputResult.Available).input
        val w=i.outlook.billing!!
        fun cost(u:Long)=FinanceScenario(u,u*10,null,null,null)
        val p=SharedFinanceProjection(i.billingUsage.assigned,i.outlook.qualifiedDays,
            cost(w.lowEnd),cost(w.typicalEnd),cost(w.highEnd))
        assertTrue(BillingPublicationPolicy.matchesProjection(i,p))
        assertFalse(BillingPublicationPolicy.matchesProjection(i,p.copy(qualifiedDays=8)))
        assertFalse(BillingPublicationPolicy.matchesProjection(i,p.copy(usedHundredths=p.usedHundredths-1)))
        assertFalse(BillingPublicationPolicy.matchesProjection(i,p.copy(high=cost(w.highEnd+1))))
        assertFalse(BillingPublicationPolicy.matchesProjection(i,p.copy(low=p.low.copy(modelledBasePaisa=10))))
    }

    @Test fun dailyUseRejectsLongGapsResetAndPreAssociationMeasurements(){
        val day=today.minusDays(1);val start=MeterAccounting.startOf(day)
        val obs=(0..24).map{i->CounterObservation(start+i*3600000L,i*10L,0,1)}
        assertEquals(240L,BillingInputPolicy.completeDays(obs,today,start).single().hundredths)
        val gap=obs.filterIndexed{i,_->i !in 6..8}
        assertTrue(BillingInputPolicy.completeDays(gap,today,start).isEmpty())
        val reset=obs.mapIndexed{i,o->if(i==12)o.copy(raw=0)else o}
        assertTrue(BillingInputPolicy.completeDays(reset,today,start).isEmpty())
        assertTrue(BillingInputPolicy.completeDays(obs,today,start+1).isEmpty())
    }
}
