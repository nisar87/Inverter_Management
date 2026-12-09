package pk.nisar.solarmaster.core

import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

/** Opaque server evidence, not a local proof or a physical-control grant.
 * All values must be compared with separately captured local evidence before
 * publication. No account identifiers, source fingerprint or credentials. */
internal data class FinanceFence(
    val meter:Int,val selectionId:String,val selectedAt:Long,val observedAt:Long,
    val sourceAt:Long,val billReading:LocalDate,val billRevision:Int,val billSavedAt:Long,
    val billingAnchorAt:Long,val calendarAnchorAt:Long,val calendarStart:LocalDate,
    val meterRev:Long,val selectionRev:Long,val billRev:Long,val streamId:String,
    val registryRev:Long,val accountEpoch:String,val sourceEpoch:String,val bindingRev:Long,
    val periodRev:Long,val reading:LocalDate,val billingMonth:YearMonth,
    val tariffVersion:String,val assumedClass:BillingScenarioClass,val authorityEpoch:String
){
    val requiredCursor:Long get()=maxOf(meterRev,selectionRev,billRev)
}
internal data class FinanceFenceRead(val generation:Long,val fence:FinanceFence?)
internal data class FinanceScenario(
    val unitsHundredths:Long,val energyChargePaisa:Long,val fixedChargePaisa:Long?,
    val minimumMonthlyPaisa:Long?,val modelledBasePaisa:Long?
)
internal data class SharedFinanceProjection(
    val usedHundredths:Long,val qualifiedDays:Int,val low:FinanceScenario,
    val typical:FinanceScenario,val high:FinanceScenario
)
internal data class SharedFinanceEnvelope(
    val generation:Long,val issuedAt:Long,val ageMs:Long,
    val fence:FinanceFence,val projection:SharedFinanceProjection
)
internal data class SharedFinanceRead(val snapshot:SharedFinanceEnvelope?)
internal data class FinancePublishAck(val duplicate:Boolean)

/** Strict symmetric wire shape. This layer has no rates, rounding policy,
 * category inference, total payable, command parameters or vendor access. */
internal object SharedFinanceCodec{
    const val HOLD_MS=120_000L
    const val MAX_COUNTER_AGE_MS=180_000L
    private const val MAX_SAFE=9_007_199_254_740_991L
    private const val MAX_PAISA=100_000_000_000L
    private const val MIN_TIME=1_000_000_000_000L
    private const val MAX_TIME=4_000_000_000_000L
    private const val MAX_UNITS=BillingEvidenceCodec.MAX_UNITS
    private val fenceKeys=setOf("meter","selectionId","selectedAt","observedAt","sourceAt","billReading",
        "billRevision","billSavedAt","billingAnchorAt","calendarAnchorAt","calendarStart","meterRev",
        "selectionRev","billRev","streamId","registryRev","accountEpoch","sourceEpoch","bindingRev",
        "periodRev","reading","billingMonth","tariffVersion","assumedClass","authorityEpoch")
    private fun exact(j:JSONObject,keys:Set<String>){require(j.keys().asSequence().toSet()==keys)}
    private fun number(j:JSONObject,k:String,lo:Long,hi:Long):Long{
        val v=j.get(k);require(v is Number && v.toDouble().isFinite() && v.toDouble()==v.toLong().toDouble())
        return v.toLong().also{require(it in lo..hi)}
    }
    private fun str(j:JSONObject,k:String)=j.get(k) as? String ?:error("Invalid finance text")
    private fun epoch(j:JSONObject,k:String)=str(j,k).also{require(BillingEvidenceCodec.validEpoch(it))}
    private fun time(j:JSONObject,k:String)=number(j,k,MIN_TIME,MAX_TIME)
    private fun date(j:JSONObject,k:String)=LocalDate.parse(str(j,k)).also{
        require(it.year in 2000..2100 && it.toString()==str(j,k))
    }
    private fun month(j:JSONObject,k:String)=YearMonth.parse(str(j,k)).also{
        require(it.year in 2000..2100 && it.toString()==str(j,k))
    }
    fun decodeFence(j:JSONObject):FinanceFence{
        exact(j,fenceKeys)
        val f=FinanceFence(number(j,"meter",0,1).toInt(),
            str(j,"selectionId").also{require(SelectionIdentity.valid(it))},
            time(j,"selectedAt"),time(j,"observedAt"),time(j,"sourceAt"),date(j,"billReading"),
            number(j,"billRevision",1,100_000).toInt(),time(j,"billSavedAt"),time(j,"billingAnchorAt"),
            time(j,"calendarAnchorAt"),date(j,"calendarStart"),number(j,"meterRev",1,MAX_SAFE),
            number(j,"selectionRev",1,MAX_SAFE),number(j,"billRev",1,MAX_SAFE),epoch(j,"streamId"),
            number(j,"registryRev",1,BillingEvidenceCodec.MAX_REV),epoch(j,"accountEpoch"),epoch(j,"sourceEpoch"),
            number(j,"bindingRev",1,BillingEvidenceCodec.MAX_REV),number(j,"periodRev",1,BillingEvidenceCodec.MAX_REV),
            date(j,"reading"),month(j,"billingMonth"),
            str(j,"tariffVersion").also{require(it.matches(Regex("[A-Za-z0-9_.-]{1,64}")))},
            BillingScenarioClass.valueOf(str(j,"assumedClass")),epoch(j,"authorityEpoch"))
        require(f.bindingRev<f.periodRev && f.periodRev<=f.registryRev)
        require(ChronoUnit.DAYS.between(f.billReading,f.reading) in 28L..31L)
        require(f.calendarStart.dayOfMonth==1)
        require(maxOf(f.sourceAt,f.billSavedAt)<=minOf(f.billingAnchorAt,f.calendarAnchorAt))
        require(maxOf(f.selectedAt,f.billingAnchorAt,f.calendarAnchorAt)<=f.observedAt)
        return f
    }
    fun encodeFence(f:FinanceFence):JSONObject=JSONObject()
        .put("meter",f.meter).put("selectionId",f.selectionId).put("selectedAt",f.selectedAt)
        .put("observedAt",f.observedAt).put("sourceAt",f.sourceAt).put("billReading",f.billReading.toString())
        .put("billRevision",f.billRevision).put("billSavedAt",f.billSavedAt)
        .put("billingAnchorAt",f.billingAnchorAt).put("calendarAnchorAt",f.calendarAnchorAt)
        .put("calendarStart",f.calendarStart.toString()).put("meterRev",f.meterRev)
        .put("selectionRev",f.selectionRev).put("billRev",f.billRev).put("streamId",f.streamId)
        .put("registryRev",f.registryRev).put("accountEpoch",f.accountEpoch).put("sourceEpoch",f.sourceEpoch)
        .put("bindingRev",f.bindingRev).put("periodRev",f.periodRev).put("reading",f.reading.toString())
        .put("billingMonth",f.billingMonth.toString()).put("tariffVersion",f.tariffVersion)
        .put("assumedClass",f.assumedClass.name).put("authorityEpoch",f.authorityEpoch)
        .also{require(decodeFence(it)==f)}
    fun fenceRead(j:JSONObject):FinanceFenceRead{
        exact(j,setOf("ok","generation","fence"));require(j.get("ok")==true)
        return FinanceFenceRead(number(j,"generation",1,MAX_SAFE),
            if(j.isNull("fence"))null else decodeFence(j.getJSONObject("fence")))
    }
    private fun money(j:JSONObject,k:String):Long?=if(j.isNull(k))null else number(j,k,0,MAX_PAISA)
    private fun scenario(j:JSONObject):FinanceScenario{
        exact(j,setOf("unitsHundredths","energyChargePaisa","fixedChargePaisa","minimumMonthlyPaisa","modelledBasePaisa"))
        val s=FinanceScenario(number(j,"unitsHundredths",0,MAX_UNITS),number(j,"energyChargePaisa",0,MAX_PAISA),
            money(j,"fixedChargePaisa"),money(j,"minimumMonthlyPaisa"),money(j,"modelledBasePaisa"))
        require(s.unitsHundredths!=0L || s.energyChargePaisa==0L)
        require(s.modelledBasePaisa==s.fixedChargePaisa?.let{maxOf(s.energyChargePaisa+it,s.minimumMonthlyPaisa ?:0L)})
        return s
    }
    fun decodeProjection(j:JSONObject):SharedFinanceProjection{
        exact(j,setOf("usedHundredths","qualifiedDays","low","typical","high"))
        val p=SharedFinanceProjection(number(j,"usedHundredths",0,MAX_UNITS),
            number(j,"qualifiedDays",MeterOutlook.MIN_RELIABLE_DAYS.toLong(),MeterOutlook.LOOKBACK_DAYS.toLong()).toInt(),
            scenario(j.getJSONObject("low")),scenario(j.getJSONObject("typical")),scenario(j.getJSONObject("high")))
        val a=listOf(p.low,p.typical,p.high)
        require(p.usedHundredths<=p.low.unitsHundredths && a.all{it.minimumMonthlyPaisa==p.low.minimumMonthlyPaisa})
        require(a.zipWithNext().all{(x,y)->x.unitsHundredths<=y.unitsHundredths &&
            x.energyChargePaisa<=y.energyChargePaisa && (x.modelledBasePaisa==null ||
                y.modelledBasePaisa==null || x.modelledBasePaisa<=y.modelledBasePaisa)})
        return p
    }
    fun encodeProjection(p:SharedFinanceProjection):JSONObject{
        fun json(s:FinanceScenario)=JSONObject().put("unitsHundredths",s.unitsHundredths)
            .put("energyChargePaisa",s.energyChargePaisa).put("fixedChargePaisa",s.fixedChargePaisa ?:JSONObject.NULL)
            .put("minimumMonthlyPaisa",s.minimumMonthlyPaisa ?:JSONObject.NULL)
            .put("modelledBasePaisa",s.modelledBasePaisa ?:JSONObject.NULL)
        return JSONObject().put("usedHundredths",p.usedHundredths).put("qualifiedDays",p.qualifiedDays)
            .put("low",json(p.low)).put("typical",json(p.typical)).put("high",json(p.high))
            .also{require(decodeProjection(it)==p)}
    }
    private fun validTime(f:FinanceFence,issuedAt:Long,ageMs:Long):Boolean{
        if(issuedAt !in MIN_TIME..MAX_TIME || ageMs !in 0 until HOLD_MS ||
            issuedAt-f.observedAt !in 0..MAX_COUNTER_AGE_MS ||
            issuedAt-f.observedAt+ageMs>MAX_COUNTER_AGE_MS)return false
        val today=MeterAccounting.date(issuedAt+ageMs)
        return today>=f.billReading && today<f.reading && today.withDayOfMonth(1)==f.calendarStart
    }
    fun request(generation:Long,issuedAt:Long,fence:FinanceFence?,projection:SharedFinanceProjection?):JSONObject{
        require(generation in 1..MAX_SAFE && issuedAt in MIN_TIME..MAX_TIME &&
            (fence==null)==(projection==null) && (fence==null || validTime(fence,issuedAt,0)))
        return JSONObject().put("generation",generation).put("issuedAt",issuedAt)
            .put("fence",fence?.let(::encodeFence) ?:JSONObject.NULL)
            .put("projection",projection?.let(::encodeProjection) ?:JSONObject.NULL)
    }
    fun ack(j:JSONObject):FinancePublishAck{
        exact(j,setOf("ok","duplicate"));require(j.get("ok")==true)
        return FinancePublishAck(j.get("duplicate") as? Boolean ?:error("Invalid acknowledgement"))
    }
    fun read(j:JSONObject):SharedFinanceRead{
        exact(j,setOf("ok","snapshot"));require(j.get("ok")==true)
        if(j.isNull("snapshot"))return SharedFinanceRead(null)
        val s=j.getJSONObject("snapshot")
        exact(s,setOf("schema","generation","issuedAt","ageMs","model","currency","fence","projection"))
        require(number(s,"schema",1,1)==1L && s.get("model")=="CONDITIONAL_BASE_ONLY" && s.get("currency")=="PKR")
        val f=decodeFence(s.getJSONObject("fence"));val issued=time(s,"issuedAt")
        val age=number(s,"ageMs",0,HOLD_MS-1);require(validTime(f,issued,age))
        return SharedFinanceRead(SharedFinanceEnvelope(number(s,"generation",1,MAX_SAFE),issued,age,
            f,decodeProjection(s.getJSONObject("projection"))))
    }
    /** Include transport time conservatively; no cached wall-clock extension. */
    fun current(s:SharedFinanceEnvelope,a:AuthorityState?,elapsed:Long,now:Long):Boolean{
        if(a==null || !a.controllerHealthy || a.state!="active" || a.controllerId.isNullOrBlank() ||
            a.generation!=s.generation || elapsed !in 0 until HOLD_MS || now !in MIN_TIME..MAX_TIME ||
            s.ageMs !in 0 until HOLD_MS)return false
        val age=s.ageMs+elapsed
        return validTime(s.fence,s.issuedAt,age) &&
            MeterAccounting.date(now)==MeterAccounting.date(s.issuedAt+age)
    }
}
