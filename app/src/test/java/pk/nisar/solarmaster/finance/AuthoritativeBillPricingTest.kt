package pk.nisar.solarmaster.finance

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.core.finance.*
import java.time.LocalDate
import java.time.YearMonth

class AuthoritativeBillPricingTest{
    private val today=LocalDate.of(2026,12,9)
    private val now=MeterAccounting.startOf(today)+3600_000
    private val start=today.minusDays(10)
    private val end=today.plusDays(20)
    private val account="a".repeat(32)
    private val source="b".repeat(32)
    private val terms=BillingChange.Period(0,account,source,YearMonth.from(end),start,end,1,200,true,
        BillingScenarioClass.PROTECTED,IescoTariff2026.VERSION)
    private val outlook=MeterOutlook.evaluate(OutlookInput(today,(7L downTo 1L).map{DailyUse(today.minusDays(it),100)},
        5000,10000,end,null,now,now-1000))
    private val input=VerifiedBillingInput("c".repeat(32),2,account,source,0,"sel-"+"d".repeat(32),
        now-1000,now-60000,now,terms,WindowUsage(10000,0,true),outlook)

    @Test fun exactVerifiedRangeUsesQualityTariffEngine(){
        val result=AuthoritativeBillPricing.project(input)!!
        assertTrue(BillingPublicationPolicy.matchesProjection(input,result))
        assertEquals(12000L,result.typical.unitsHundredths)
        assertEquals(131420L,result.typical.energyChargePaisa)
        assertEquals(60000L,result.typical.fixedChargePaisa)
        assertEquals(191420L,result.typical.modelledBasePaisa)
        assertEquals(result,SharedFinanceCodec.decodeProjection(SharedFinanceCodec.encodeProjection(result)))
    }
    @Test fun noDefaultTariffOrCategoryAndNoInventedFixedCharge(){
        val unknown=AuthoritativeBillPricing.project(input.copy(terms=terms.copy(sanctionedLoadHundredthsKw=null)))!!
        assertNull(unknown.typical.fixedChargePaisa)
        assertNull(unknown.typical.modelledBasePaisa)
        assertEquals(131420L,unknown.typical.energyChargePaisa)
        assertNull(AuthoritativeBillPricing.project(input.copy(terms=terms.copy(tariffVersion="unsupported"))))
        assertNull(AuthoritativeBillPricing.project(input.copy(terms=terms.copy(assumedClass=BillingScenarioClass.LIFELINE))))
        assertNull(AuthoritativeBillPricing.project(input.copy(terms=terms.copy(accountEpoch="f".repeat(32)))))
        assertNull(AuthoritativeBillPricing.project(input.copy(meter=1)))
    }
    @Test fun staleOrUncertainOrUnsupportedRangeIsWithheld(){
        assertNull(AuthoritativeBillPricing.project(input.copy(observedAt=now-180001)))
        assertNull(AuthoritativeBillPricing.project(input.copy(billingUsage=WindowUsage(10000,1,true))))
        val w=outlook.billing!!
        assertNull(AuthoritativeBillPricing.project(input.copy(outlook=outlook.copy(billing=w.copy(highEnd=20001)))))
        val nextYear=input.copy(terms=terms.copy(reading=LocalDate.of(2027,1,1),
            previousReading=LocalDate.of(2026,12,2)),
            outlook=outlook.copy(billing=w.copy(windowEnd=LocalDate.of(2027,1,1),daysLeft=23)))
        assertNull(AuthoritativeBillPricing.project(nextYear))
    }
}
