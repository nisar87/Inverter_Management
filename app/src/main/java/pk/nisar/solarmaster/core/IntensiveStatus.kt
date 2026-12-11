package pk.nisar.solarmaster.core

import org.json.JSONObject

/** Server-owned campaign status. Only a valid, fresh active status may increase consultation cadence.
 * Old servers omit the campaign object. A malformed present object is an error, not permission to spend. */
data class IntensiveStatus(
    val state:String, val provider:String, val campaignId:String?, val startedAt:Long?,
    val plannedEndAt:Long?, val creditExpiresAt:Long?, val day:Int, val phase:String?,
    val observedSlots:Int, val possibleSlots:Int, val allowanceMicroUsd:Long,
    val consumedMicroUsd:Long, val reservedMicroUsd:Long, val remainingMicroUsd:Long,
    val usableResponses:Int, val heldResponses:Int, val normalAllowed:Boolean, val model:String?,
    val completionReason:String?, val eventOpportunity: IntensiveEvent? = null,
    val transitionBlockReason:String?=null,
    val reviewOpportunityDay:Int?=null
) {
    fun slot(now:Long):Long? {
        if(state!="active" || provider!="anthropic" || campaignId==null || startedAt==null || plannedEndAt==null || creditExpiresAt==null)return null
        if(now<startedAt || now>=minOf(plannedEndAt,creditExpiresAt))return null
        return ((now-startedAt)/1_800_000L).takeIf { it in 0L..1199L }
    }
    fun attemptKey(installation:String, now:Long):String? = slot(now)?.let { installation+"|il|"+campaignId+"|"+it }
    /** Absent on older servers; zero explicitly means no qualified review. */
    fun reviewDay(now:Long):Int?{
        val elapsedDay=slot(now)?.let{(it/48).toInt()}?.takeIf{it>=1}?:return null
        return elapsedDay.takeIf{reviewOpportunityDay==null||reviewOpportunityDay==it}
    }
    companion object {
        private val id=Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val states=setOf("not_authorized","awaiting_observation","active","finishing","complete","suspended","reconciliation_required")
        private val phases=setOf("household_discovery","battery_and_charging","energy_and_finance","advanced_decisions","knowledge_consolidation")
        fun parse(j:JSONObject):IntensiveStatus {
            fun text(k:String):String?=if(j.isNull(k))null else (j.get(k) as? String ?: error("Invalid campaign text"))
            fun num(k:String,max:Long,required:Boolean=false):Long? {
                if(j.isNull(k)){ require(!required);return null }
                val n=j.get(k) as? Number ?: error("Invalid campaign number")
                val v=n.toLong(); require(n.toDouble()==v.toDouble() && v in 0..max);return v
            }
            val state=text("state")?.also{require(it in states)} ?: error("Missing campaign state")
            val provider=text("provider")?.also{require(it in setOf("local","openai","anthropic"))} ?: error("Missing campaign provider")
            val normal=j.get("normalAllowed") as? Boolean ?: error("Invalid provider permission")
            require(normal==(provider=="openai"))
            val active=state=="active"
            require(!active || provider=="anthropic")
            require(provider!="anthropic" || active)
            val campaign=text("campaignId")?.also{require(id.matches(it))}
            val start=num("startedAt",4_000_000_000_000L,active)
            val end=num("plannedEndAt",4_000_000_000_000L,active)
            val credit=num("creditExpiresAt",4_000_000_000_000L,active)
            val day=num("day",25,active)?.toInt()?:0
            val phase=text("phase")?.also{require(it in phases)}
            val model=text("model")?.also{require(it.matches(Regex("claude-[a-z0-9-]{1,100}")))}
            if(active)require(campaign!=null && start!=null && end==start+25*86_400_000L && credit!=null && credit>start && day in 1..25 && phase!=null && model!=null)
            val observed=num("observedSlots",1200,active)?.toInt()?:0
            val possible=num("possibleSlots",1200,active)?.toInt()?:0
            require(observed<=possible)
            val transition=text("transitionBlockReason")?.also{require(it in setOf("unreconciled_spending","completion_report_pending","normal_provider_unavailable"))}
            if(transition!=null)require(state=="complete"&&!normal&&provider=="local")
            val reviewDay=num("reviewOpportunityDay",24)?.toInt()
            if(reviewDay!=null&&reviewDay>0)require(active&&reviewDay==day-1)
            return IntensiveStatus(state,provider,campaign,start,end,credit,day,phase,observed,possible,
                num("allowanceMicroUsd",100_000_000,active)?:0,num("consumedMicroUsd",Long.MAX_VALUE,active)?:0,
                num("reservedMicroUsd",Long.MAX_VALUE,active)?:0,num("remainingMicroUsd",100_000_000,active)?:0,
                num("usableResponses",1_000_000)?.toInt()?:0,num("heldResponses",1_000_000)?.toInt()?:0,
                normal,model,text("completionReason")?.take(80),
                if(active && !j.isNull("eventOpportunity"))IntensiveEvent.parse(j.getJSONObject("eventOpportunity")) else null,transition,reviewDay)
        }
    }
}


/** A server-qualified, expiring advisory event. Its key identifies an observation, not an actuation permission. */
data class IntensiveEvent(val key:String,val type:String,val atMs:Long){
    fun fresh(now:Long)=now-atMs in 0L..(when{type in outcomeTypes->10_800_000L;type==recoveryType->1_800_000L;else->300_000L})
    companion object{
        internal val outcomeTypes=setOf("NIGHT_DEMAND_OVERRUN","SOLAR_FORECAST_SHORTFALL")
        internal const val recoveryType="GRID_RETURN_CONTINUED_DISCHARGE"
        internal val types=setOf("GRID_RETURN","GRID_LOSS","LOAD_STEP_UP","BATTERY_VOLTAGE_DECLINE","PV_DROP",recoveryType)+outcomeTypes
        fun parse(j:JSONObject):IntensiveEvent {
            val key=j.getString("key");require(key.matches(Regex("il:[a-f0-9]{56}")))
            val type=j.getString("type");require(type in types)
            val at=j.getLong("atMs");require(at in 1L..4_000_000_000_000L)
            return IntensiveEvent(key,type,at)
        }
    }
}
