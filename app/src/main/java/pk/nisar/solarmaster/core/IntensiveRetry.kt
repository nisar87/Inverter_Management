package pk.nisar.solarmaster.core

import org.json.JSONObject

/** An explicitly refused, pre-reservation request is different from a lost answer.
 * Keep every attempt's original audit row; never reopen a PENDING or terminal
 * paid/unknown row. Three total attempts within the same opportunity, separated
 * by at least 90 seconds. The server still owns admission and deduplication. */
object IntensiveRetry {
    const val DELAY_MS=90_000L
    const val MAX_ATTEMPTS=3
    private val allowed=setOf("rate_limited","routine_cooldown","event_cooldown",
        "stale_observation","no_qualified_observation")
    data class Attempt(val validation:String,val answeredAt:Long?)
    fun safe(status:String,body:JSONObject?):Boolean =
        status in allowed && body?.opt("retrySafe")==true && body.opt("status")==status &&
            body.isNull("consultation") && body.isNull("key") && body.isNull("costMicroUsd")
    fun nextKey(base:String,now:Long,lookup:(String)->Attempt?):String? {
        val keys=(0 until MAX_ATTEMPTS).map{if(it==0)base else base+"|retry|"+it}
        val rows=keys.map(lookup)
        val last=rows.indexOfLast{it!=null}
        if(last<0)return base
        // A partial replication or archive restore must not create another
        // attempt by skipping an absent predecessor.
        if(last==MAX_ATTEMPTS-1||rows.take(last+1).any{it==null})return null
        if(rows.take(last+1).any{it?.validation!="DEFERRED"||it.answeredAt==null})return null
        val ended=rows[last]?.answeredAt ?:return null
        if(now<ended||now-ended<DELAY_MS)return null
        return keys[last+1]
    }
}
