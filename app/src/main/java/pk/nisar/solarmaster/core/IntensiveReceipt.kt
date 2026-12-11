package pk.nisar.solarmaster.core

import org.json.JSONObject
import java.time.Instant

/** Recovery is archival only, never authorization to apply an AI suggestion. */
data class IntensiveReceipt(val ordinal:Long,val key:String,val trigger:String,val model:String?,val generatedAt:Long,
    val phase:String,val evidence:JSONObject,val response:JSONObject,val costMicroUsd:Long,val costEstimated:Boolean,
    val hold:String?,val eventType:String?,val eventAt:Long?,val reviewDay:Int?)

data class IntensiveReceiptPage(val campaignId:String,val after:Long,val upTo:Long,val total:Long,
    val more:Boolean,val receipts:List<IntensiveReceipt>){
    companion object {
        val campaignPattern=Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val phases=setOf("household_discovery","battery_and_charging","energy_and_finance","advanced_decisions","knowledge_consolidation")
        private fun long(j:JSONObject,k:String,min:Long,max:Long):Long{
            val n=j.get(k) as? Number ?: error("Invalid receipt number")
            val v=n.toLong();require(n.toDouble()==v.toDouble()&&v in min..max);return v
        }
        private fun text(j:JSONObject,k:String):String?=if(j.isNull(k))null else j.get(k) as? String ?: error("Invalid receipt text")
        fun parse(j:JSONObject,expectedCampaign:String,expectedAfter:Long):IntensiveReceiptPage{
            require(j.getString("status")=="ok"&&j.getInt("schema")==1)
            val campaign=j.getString("campaignId");require(campaignPattern.matches(campaign)&&campaign==expectedCampaign)
            val after=long(j,"after",0,1_000_000);require(after==expectedAfter)
            val total=long(j,"total",after,1_000_000)
            val upTo=long(j,"upTo",after,minOf(total,after+4))
            val more=j.get("more") as? Boolean ?: error("Invalid receipt cursor")
            require(more==(upTo<total))
            val list=j.getJSONArray("receipts");require(list.length().toLong()==upTo-after)
            val keys=HashSet<String>()
            val receipts=(0 until list.length()).map{i->
                val r=list.getJSONObject(i);val ordinal=long(r,"ordinal",1,1_000_000)
                require(ordinal==after+i+1)
                val key=r.getString("key");require(key.matches(Regex("il:[a-f0-9]{56}"))&&keys.add(key))
                val c=r.getJSONObject("consultation")
                require(c.getString("campaignId")==campaign&&c.getString("kind")=="consultation"&&c.getString("provider")=="anthropic")
                val trigger=c.getString("trigger");require(trigger.matches(Regex("[A-Z_]{1,64}")))
                val phase=c.getString("phase");require(phase in phases)
                val stamp=Instant.parse(c.getString("generatedAt")).toEpochMilli();require(stamp in 1L..4_000_000_000_000L)
                val hold=text(c,"validationHold");require(hold==null||hold in setOf("authority_or_equipment_changed","usage_unreconciled"))
                val model=text(c,"model");require(model?.matches(Regex("claude-[a-z0-9-]{1,100}"))==true || (model==null&&hold!=null))
                val response=c.getJSONObject("response");require(ConsultCodec.parse(response,ConsultCodec.SCHEMA2)!=null)
                val evidence=c.getJSONObject("evidence");require(evidence.toString().length<=16_384)
                val cost=long(c,"costMicroUsd",0,1_000_000_000)
                val estimated=c.get("costEstimated") as? Boolean ?: error("Invalid accounting flag")
                val eventType=text(c,"eventType")
                val eventAt=if(c.isNull("eventAt"))null else long(c,"eventAt",1,stamp)
                val reviewDay=if(c.isNull("reviewDay"))null else long(c,"reviewDay",1,25).toInt()
                if(trigger=="CAMPAIGN_EVENT"){
                    require(eventType in setOf("GRID_RETURN","GRID_LOSS","LOAD_STEP_UP","BATTERY_VOLTAGE_DECLINE","PV_DROP")&&eventAt!=null&&reviewDay==null)
                }else require(eventType==null&&eventAt==null)
                require((trigger=="CAMPAIGN_DAILY_REVIEW")== (reviewDay!=null))
                IntensiveReceipt(ordinal,key,trigger,model,stamp,phase,evidence,response,cost,estimated,hold,eventType,eventAt,reviewDay)
            }
            return IntensiveReceiptPage(campaign,after,upTo,total,more,receipts)
        }
    }
}
