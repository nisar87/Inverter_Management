package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.core.finance.IescoTariff2026
import java.time.LocalDate
import java.time.YearMonth

class BillingSetupPolicyTest{
    private val today=LocalDate.of(2026,12,9)
    private val now=MeterAccounting.startOf(today)+3600_000L
    private val stream="a".repeat(32)
    private val account="b".repeat(32)
    private val source="c".repeat(32)
    private val nextAccount="d".repeat(32)
    private val nextSource="e".repeat(32)
    private val digest="1".repeat(64)
    private val counter="2".repeat(64)
    private val scope="3".repeat(64)
    private val load="load-one"
    private val binding=BillingBinding(account,source,now-60_000,1)
    private val empty=BillingRegistryView(stream,0,listOf(
        BillingMeterEvidence(0,null,null,emptyList()),BillingMeterEvidence(1,null,null,emptyList())))
    private val bound=empty.copy(rev=1,meters=listOf(empty.meters[0].copy(binding=binding),empty.meters[1]))
    private val proof=BillingPrivateProof(BillingReviewContext(stream,1,0,account,source,1,binding.confirmedAt,
        digest,scope,counter,load,"sel-"+"f".repeat(32)),now-1000)
    private fun bind(r:BillingRegistryView=bound,meter:Int=1,p:BillingPrivateProof?=proof,
        otherIdentity:String?=digest,fp:String=counter,localScope:String=scope,localLoad:String=load)=
        BillingSetupPolicy.bindingChange(r,meter,fp,localLoad,p,otherIdentity,localScope,now,nextAccount,nextSource)

    @Test fun firstAccountCreatesFreshEpochAndExistingBindingIsNeverReplaced(){
        assertEquals(BillingChange.Bind(0,nextAccount,nextSource),bind(empty,0,null,null))
        assertNull(bind(bound,0))
        assertNull(bind(empty,2))
    }
    @Test fun secondAccountUsesOnlyTheSameIndependentlyReviewedCounter(){
        assertEquals(BillingChange.Bind(1,nextAccount,source),bind())
        assertNull(bind(p=null));assertNull(bind(otherIdentity=null))
        assertNull(bind(fp="4".repeat(64)))
        assertNull(bind(localScope="5".repeat(64)))
        assertNull(bind(localLoad="different"))
        assertNull(bind(p=proof.copy(review=proof.review.copy(meter=1))))
    }
    @Test fun privateRecoveryMustNotAdoptChangedAccountOrEquipment(){
        fun compatible(p:BillingPrivateProof?=proof,r:BillingRegistryView=bound,id:String=digest,fp:String=counter,l:String=load)=
            BillingSetupPolicy.compatiblePrior(p,r,0,id,fp,l)
        assertTrue(compatible())
        assertTrue(compatible(p=proof.copy(review=proof.review.copy(linkScope="6".repeat(64)))))
        assertFalse(compatible(r=empty))
        assertFalse(compatible(r=bound.copy(streamId=nextSource)))
        assertFalse(compatible(id="7".repeat(64)))
        assertFalse(compatible(fp="8".repeat(64)))
        assertFalse(compatible(l="changed"))
        assertFalse(compatible(r=bound.copy(rev=2,meters=listOf(bound.meters[0].copy(
            binding=binding.copy(accountEpoch=nextAccount,rev=2)),bound.meters[1]))))
    }
    private fun terms(r:BillingRegistryView=bound,month:YearMonth?=YearMonth.of(2026,12),
        start:LocalDate=today.minusDays(10),end:LocalDate?=today.plusDays(20),rev:Int=2,
        category:BillingScenarioClass?=BillingScenarioClass.PROTECTED,
        loadHundredths:Long?=null,single:Boolean?=null,ordinary:Boolean=true,
        residential:Boolean=true,tariff:Boolean=true)=BillingSetupPolicy.period(r,0,start,rev,month,end,
            category,loadHundredths,single,ordinary,residential,tariff,now)

    @Test fun ordinaryPeriodUsesExactReviewedBillAndSupportedVersionWithoutGuessing(){
        val p=terms()!!
        assertEquals(2,p.startBillRevision)
        assertEquals(today.minusDays(10),p.previousReading)
        assertEquals(today.plusDays(20),p.reading)
        assertEquals(YearMonth.of(2026,12),p.billingMonth)
        assertEquals(account,p.accountEpoch);assertEquals(source,p.sourceEpoch)
        assertEquals(IescoTariff2026.VERSION,p.tariffVersion)
        assertNull(p.sanctionedLoadHundredthsKw);assertNull(p.singlePhase)
        assertEquals(p,BillingEvidenceCodec.decodeChange(BillingEvidenceCodec.encodeChange(p)))
        assertNull(terms(month=null));assertNull(terms(end=null));assertNull(terms(category=null))
        assertNull(terms(ordinary=false));assertNull(terms(residential=false));assertNull(terms(tariff=false))
        assertNull(terms(r=empty));assertNull(terms(rev=0))
    }
    @Test fun unsupportedDatesAndLifelineAssumptionsFailClosed(){
        assertNull(terms(end=today.plusDays(22)))
        assertNull(terms(start=today.minusDays(30),end=today))
        assertNull(terms(start=LocalDate.of(2026,12,2),end=LocalDate.of(2027,1,1)))
        assertNull(terms(loadHundredths=500))
        assertNull(terms(category=BillingScenarioClass.LIFELINE))
        assertNull(terms(category=BillingScenarioClass.LIFELINE,loadHundredths=101,single=true))
        assertNotNull(terms(category=BillingScenarioClass.LIFELINE,loadHundredths=100,single=true))
    }
    @Test fun setupTicketIsOneUseAndFailsOnTransferExpiryOrRollback(){
        val gate=SetupReviewGate<String>()
        val a=gate.issue("account",7,10)!!
        assertFalse(gate.consume(a,7,11,false))
        assertFalse(gate.consume(a,7,12,true))
        val b=gate.issue("account",7,10)!!
        val c=gate.issue("period",7,11)!!
        assertFalse(gate.consume(b,7,12,true))
        assertTrue(gate.consume(c,7,12,true))
        assertFalse(gate.consume(c,7,13,true))
        assertFalse(gate.consume(gate.issue("period",7,10)!!,8,11,true))
        assertFalse(gate.consume(gate.issue("period",7,10)!!,7,9,true))
        assertFalse(gate.consume(gate.issue("period",7,10)!!,7,120011,true))
        val d=gate.issue("period",7,10)!!
        gate.cancel(d);assertFalse(gate.consume(d,7,11,true))
    }
}
