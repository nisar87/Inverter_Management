package pk.nisar.solarmaster.core

import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Owner attestations, not a claim of utility verification or actual tariff
 * classification. No account number, bill image, vendor id or secret here. */
enum class BillingScenarioClass { LIFELINE, PROTECTED, UNPROTECTED }

sealed class BillingChange {
    abstract val meter:Int
    abstract val accountEpoch:String
    /** [accountDigest]: see [BillAccountDigest] (CP1-07); null only for bindings recorded before digests existed. */
    data class Bind(override val meter:Int,override val accountEpoch:String,val sourceEpoch:String,val accountDigest:String?=null):BillingChange()
    /** Attaches the account digest to an older binding; only a phone holding that account's identity can produce it. */
    data class Identify(override val meter:Int,override val accountEpoch:String,val accountDigest:String):BillingChange()
    /** An explicit account or meter replacement ending the exact [predecessorEpoch] binding. */
    data class Replace(override val meter:Int,override val accountEpoch:String,val predecessorEpoch:String,val sourceEpoch:String,
        val accountDigest:String):BillingChange()
    data class Unbind(override val meter:Int,override val accountEpoch:String):BillingChange()
    data class ClearPeriod(override val meter:Int,override val accountEpoch:String):BillingChange()
    data class Period(override val meter:Int,override val accountEpoch:String,val sourceEpoch:String,
        val billingMonth:YearMonth,val previousReading:LocalDate,val reading:LocalDate,val startBillRevision:Int,
        val sanctionedLoadHundredthsKw:Long?,val singlePhase:Boolean?,val assumedClass:BillingScenarioClass,
        val tariffVersion:String):BillingChange()
    data class Month(override val meter:Int,override val accountEpoch:String,val sourceEpoch:String,
        val billingMonth:YearMonth,val previousReading:LocalDate,val reading:LocalDate,
        val startBillRevision:Int,val billRevision:Int):BillingChange()
}
data class BillingBinding(val accountEpoch:String,val sourceEpoch:String,val confirmedAt:Long,val rev:Long,val accountDigest:String?=null)
data class ConfirmedBillingPeriod(val change:BillingChange.Period,val confirmedAt:Long,val rev:Long,val usable:Boolean)
data class ConfirmedBilledMonth(val change:BillingChange.Month,val confirmedAt:Long,val rev:Long,val units:Long?)
data class BillingMeterEvidence(val meter:Int,val binding:BillingBinding?,val period:ConfirmedBillingPeriod?,val months:List<ConfirmedBilledMonth>)
data class BillingRegistryView(val streamId:String,val rev:Long,val meters:List<BillingMeterEvidence>)
data class BillingWriteAck(val rev:Long,val duplicate:Boolean)

object BillingEvidenceCodec{
    const val MAX_REV=4096L
    const val MAX_UNITS=10_000_000L
    private val epochPattern=Regex("[0-9a-f]{32}")
    private val operationPattern=Regex("[A-Za-z0-9_-]{8,64}")
    fun newEpoch()=UUID.randomUUID().toString().replace("-","")
    fun validEpoch(v:String)=epochPattern.matches(v)
    private fun exact(j:JSONObject,keys:Set<String>){require(j.keys().asSequence().toSet()==keys)}
    private fun string(j:JSONObject,k:String)=j.get(k) as? String ?:error("Invalid text")
    private fun epoch(j:JSONObject,k:String)=string(j,k).also{require(validEpoch(it))}
    private fun number(j:JSONObject,k:String,lo:Long,hi:Long):Long{
        val v=j.get(k);require(v is Number && v.toDouble().isFinite() && v.toDouble()==v.toLong().toDouble())
        return v.toLong().also{require(it in lo..hi)}
    }
    private fun stamp(j:JSONObject,k:String)=number(j,k,1_000_000_000_000L,4_000_000_000_000L)
    private fun bool(j:JSONObject,k:String)=j.get(k) as? Boolean ?:error("Invalid flag")
    private fun date(j:JSONObject,k:String)=LocalDate.parse(string(j,k)).also{
        require(it.year in 2000..2100 && it.toString()==string(j,k))
    }
    private fun month(j:JSONObject)=YearMonth.parse(string(j,"billingMonth")).also{
        require(it.year in 2000..2100 && it.toString()==string(j,"billingMonth"))
    }
    private fun accountDigest(j:JSONObject):String=j.getString("accountDigest").also{require(BillAccountDigest.valid(it))}
    private fun revision(j:JSONObject,k:String)=number(j,k,1,100_000).toInt()
    private val base=setOf("kind","meter","accountEpoch")
    private val window=base+setOf("sourceEpoch","billingMonth","previousReading","reading","startBillRevision","normalMonthlyTreatmentConfirmed")
    fun decodeChange(j:JSONObject):BillingChange{
        val meter=number(j,"meter",0,1).toInt();val account=epoch(j,"accountEpoch")
        return when(string(j,"kind")){
            "bind"->{
                val digest=if(j.has("accountDigest")){exact(j,base+setOf("sourceEpoch","physicalAssociationConfirmed","accountDigest"));accountDigest(j)}
                    else{exact(j,base+setOf("sourceEpoch","physicalAssociationConfirmed"));null}
                require(bool(j,"physicalAssociationConfirmed"));BillingChange.Bind(meter,account,epoch(j,"sourceEpoch"),digest)}
            "identify"->{exact(j,base+setOf("accountDigest"));BillingChange.Identify(meter,account,accountDigest(j))}
            "replace"->{exact(j,base+setOf("predecessorEpoch","sourceEpoch","accountDigest","physicalAssociationConfirmed"))
                require(bool(j,"physicalAssociationConfirmed"))
                BillingChange.Replace(meter,account,epoch(j,"predecessorEpoch"),epoch(j,"sourceEpoch"),accountDigest(j))}
            "unbind"->{exact(j,base);BillingChange.Unbind(meter,account)}
            "clear-period"->{exact(j,base);BillingChange.ClearPeriod(meter,account)}
            "period","month"->{
                val previous=date(j,"previousReading");val reading=date(j,"reading")
                require(ChronoUnit.DAYS.between(previous,reading) in 28L..31L && bool(j,"normalMonthlyTreatmentConfirmed"))
                val source=epoch(j,"sourceEpoch");val billed=month(j);val start=revision(j,"startBillRevision")
                if(string(j,"kind")=="period"){
                    exact(j,window+setOf("a1NonTouPostpaidConfirmed","sanctionedLoadHundredthsKw","singlePhase","assumedClass","tariffVersion"))
                    require(bool(j,"a1NonTouPostpaidConfirmed"))
                    val version=string(j,"tariffVersion").also{require(it.matches(Regex("[A-Za-z0-9_.-]{1,64}")))}
                    BillingChange.Period(meter,account,source,billed,previous,reading,start,
                        if(j.isNull("sanctionedLoadHundredthsKw"))null else number(j,"sanctionedLoadHundredthsKw",1,499),
                        if(j.isNull("singlePhase"))null else bool(j,"singlePhase"),
                        BillingScenarioClass.valueOf(string(j,"assumedClass")),version)
                }else{
                    exact(j,window+setOf("billRevision"))
                    BillingChange.Month(meter,account,source,billed,previous,reading,start,revision(j,"billRevision"))
                }
            }
            else->error("Unknown billing evidence kind")
        }
    }
    fun encodeChange(c:BillingChange):JSONObject{
        val j=JSONObject().put("meter",c.meter).put("accountEpoch",c.accountEpoch)
        fun addWindow(source:String,billed:YearMonth,previous:LocalDate,reading:LocalDate,start:Int){
            j.put("sourceEpoch",source).put("billingMonth",billed.toString()).put("previousReading",previous.toString())
                .put("reading",reading.toString()).put("startBillRevision",start).put("normalMonthlyTreatmentConfirmed",true)
        }
        when(c){
            is BillingChange.Bind->{j.put("kind","bind").put("sourceEpoch",c.sourceEpoch).put("physicalAssociationConfirmed",true)
                c.accountDigest?.let{require(BillAccountDigest.valid(it));j.put("accountDigest",it)}}
            is BillingChange.Identify->{require(BillAccountDigest.valid(c.accountDigest));j.put("kind","identify").put("accountDigest",c.accountDigest)}
            is BillingChange.Replace->{require(BillAccountDigest.valid(c.accountDigest))
                j.put("kind","replace").put("predecessorEpoch",c.predecessorEpoch).put("sourceEpoch",c.sourceEpoch)
                    .put("accountDigest",c.accountDigest).put("physicalAssociationConfirmed",true)}
            is BillingChange.Unbind->j.put("kind","unbind")
            is BillingChange.ClearPeriod->j.put("kind","clear-period")
            is BillingChange.Period->{
                addWindow(c.sourceEpoch,c.billingMonth,c.previousReading,c.reading,c.startBillRevision)
                j.put("kind","period").put("a1NonTouPostpaidConfirmed",true)
                    .put("sanctionedLoadHundredthsKw",c.sanctionedLoadHundredthsKw ?:JSONObject.NULL)
                    .put("singlePhase",c.singlePhase ?:JSONObject.NULL).put("assumedClass",c.assumedClass.name)
                    .put("tariffVersion",c.tariffVersion)
            }
            is BillingChange.Month->{
                addWindow(c.sourceEpoch,c.billingMonth,c.previousReading,c.reading,c.startBillRevision)
                j.put("kind","month").put("billRevision",c.billRevision)
            }
        }
        require(decodeChange(j)==c)
        return j
    }
    fun request(streamId:String,generation:Long,expectedRev:Long,opId:String,change:BillingChange):JSONObject{
        require(validEpoch(streamId) && generation in 1..9_007_199_254_740_991L &&
            expectedRev in 0..MAX_REV && operationPattern.matches(opId))
        return JSONObject().put("streamId",streamId).put("generation",generation).put("expectedRev",expectedRev)
            .put("opId",opId).put("change",encodeChange(change))
    }
    fun ack(j:JSONObject,expectedRev:Long):BillingWriteAck{
        exact(j,setOf("ok","rev","duplicate"));require(bool(j,"ok"))
        return BillingWriteAck(number(j,"rev",expectedRev+1,expectedRev+1),bool(j,"duplicate"))
    }
    fun read(j:JSONObject,expectedStream:String?=null):BillingRegistryView{
        exact(j,setOf("ok","schema","streamId","rev","meters"))
        require(bool(j,"ok") && number(j,"schema",1,1)==1L)
        val stream=epoch(j,"streamId");require(expectedStream==null || stream==expectedStream)
        val rev=number(j,"rev",0,MAX_REV)
        val a=j.getJSONArray("meters");require(a.length()==2)
        val meters=(0..1).map{m->
            val item=a.getJSONObject(m);exact(item,setOf("meter","binding","period","months"))
            require(number(item,"meter",m.toLong(),m.toLong())==m.toLong())
            val b=if(item.isNull("binding"))null else item.getJSONObject("binding").let{
                val digest=if(it.has("accountDigest")){exact(it,setOf("accountEpoch","sourceEpoch","confirmedAt","rev","accountDigest"));accountDigest(it)}
                    else{exact(it,setOf("accountEpoch","sourceEpoch","confirmedAt","rev"));null}
                BillingBinding(epoch(it,"accountEpoch"),epoch(it,"sourceEpoch"),stamp(it,"confirmedAt"),number(it,"rev",1,rev),digest)
            }
            val period=if(item.isNull("period"))null else item.getJSONObject("period").let{
                require(b!=null)
                exact(it,setOf("change","confirmedAt","rev","usable"))
                val c=decodeChange(it.getJSONObject("change")) as? BillingChange.Period ?:error("Wrong evidence kind")
                require(c.meter==m && c.accountEpoch==b.accountEpoch && c.sourceEpoch==b.sourceEpoch)
                val at=stamp(it,"confirmedAt");require(at>=b.confirmedAt)
                ConfirmedBillingPeriod(c,at,number(it,"rev",b.rev+1,rev),bool(it,"usable"))
            }
            val monthsArray=item.getJSONArray("months");require(monthsArray.length()<=36)
            val months=(0 until monthsArray.length()).map{i->
                require(b!=null)
                val it=monthsArray.getJSONObject(i)
                exact(it,setOf("change","confirmedAt","rev","units"))
                val c=decodeChange(it.getJSONObject("change")) as? BillingChange.Month ?:error("Wrong evidence kind")
                require(c.meter==m && c.accountEpoch==b.accountEpoch && c.sourceEpoch==b.sourceEpoch)
                val at=stamp(it,"confirmedAt");require(at>=b.confirmedAt)
                ConfirmedBilledMonth(c,at,number(it,"rev",b.rev+1,rev),if(it.isNull("units"))null else number(it,"units",0,MAX_UNITS))
            }
            require(months.map{it.change.billingMonth}.distinct().size==months.size)
            require(months.map{it.change.reading}.distinct().size==months.size)
            require(months.zipWithNext().all{(x,y)->x.change.billingMonth>y.change.billingMonth})
            BillingMeterEvidence(m,b,period,months)
        }
        val bindings=meters.mapNotNull{it.binding}
        require(bindings.map{it.accountEpoch}.distinct().size==bindings.size && bindings.map{it.sourceEpoch}.distinct().size<=1)
        val revisions=meters.flatMap{m->listOfNotNull(m.binding?.rev,m.period?.rev)+m.months.map{it.rev}}
        require(revisions.distinct().size==revisions.size)
        return BillingRegistryView(stream,rev,meters)
    }
}
