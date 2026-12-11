package pk.nisar.solarmaster.core.finance

import pk.nisar.solarmaster.core.*

/** The only production adapter from owner-reviewed authoritative ledger
 * evidence to the independently tested tariff engine. No inferred class,
 * version, date, rate, fixed charge or allocation to the inactive meter.
 * This pure function must only be called by the current master after the
 * private proof, synchronized ledger and server fence have qualified. */
internal object AuthoritativeBillPricing{
    fun project(input:VerifiedBillingInput,
        catalog:TariffCatalog=IescoTariff2026.catalog):SharedFinanceProjection?{
        val terms=input.terms
        if(input.meter !in 0..1 || terms.meter!=input.meter ||
            terms.accountEpoch!=input.accountEpoch || terms.sourceEpoch!=input.sourceEpoch)return null
        val category=when(terms.assumedClass){
            BillingScenarioClass.LIFELINE->DomesticClass.LIFELINE
            BillingScenarioClass.PROTECTED->DomesticClass.PROTECTED
            BillingScenarioClass.UNPROTECTED->DomesticClass.UNPROTECTED
        }
        val request=MeterBillProjectionInput(
            meter=input.meter,activeMeter=input.meter,nowMs=input.generatedAt,
            observedAt=input.observedAt,selectedAt=input.selectedAt,sourceAndMeterIdentityConfirmed=true,
            billStart=terms.previousReading,billingUsage=input.billingUsage,outlook=input.outlook,
            outlookGeneratedAt=input.generatedAt,window=BillingWindow(terms.previousReading,terms.reading,true),
            supply=ResidentialSupply(true,terms.sanctionedLoadHundredthsKw,terms.singlePhase),
            assumedClass=category,confirmedTariffVersion=terms.tariffVersion)
        val result=MeterBillForecast.project(request,catalog) as? MeterBillProjectionResult.Available ?:return null
        val p=result.value
        if(p.meter!=input.meter || p.generatedAt!=input.generatedAt || p.observedAt!=input.observedAt ||
            listOf(p.low,p.typical,p.high).any{it.version!=terms.tariffVersion || it.assumedClass!=category ||
                it.window!=request.window})return null
        fun wire(s:BaseChargeScenario)=FinanceScenario(s.unitsHundredths,s.energyChargePaisa,
            s.fixedChargePaisa,s.minimumMonthlyPaisa,s.modelledBasePaisa)
        return SharedFinanceProjection(p.usedHundredths,p.qualifiedDays,wire(p.low),wire(p.typical),wire(p.high))
            .takeIf{BillingPublicationPolicy.matchesProjection(input,it)}
    }
}
