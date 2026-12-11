package pk.nisar.solarmaster.core

import org.json.JSONObject
import org.json.JSONArray

private fun JSONObject.count(k:String,max:Long=1_000_000L):Long {
    val n=get(k) as? Number ?: error("Invalid report count")
    val v=n.toLong();require(n.toDouble()==v.toDouble()&&v in 0L..max);return v
}
private fun JSONObject.sample(k:String,max:Double):Double? {
    if(isNull(k))return null
    val v=(get(k) as? Number)?.toDouble() ?: error("Invalid sample value")
    require(v.isFinite()&&v in 0.0..max);return v
}
private fun strings(a:JSONArray,max:Int,length:Int):List<String>{
    require(a.length()<=max)
    return (0 until a.length()).map{i->(a.get(i) as? String ?: error("Invalid review text")).also{require(it.length<=length)}}
}
data class IntensiveCoverage(val expected:Long,val paired:Long,val loadMinutes:Long,val pvMinutes:Long,val batteryMinutes:Long,
    val loadKwh:Double?,val pvKwh:Double?,val batteryMinV:Double?,val batteryMaxV:Double?){
    companion object{
        fun parse(j:JSONObject,max:Long):IntensiveCoverage{
            val n=j.count("expectedMinutes",max)
            val load=j.count("loadMinutes",n);val pv=j.count("pvMinutes",n);val batt=j.count("batteryMinutes",n)
            val paired=j.count("pairedMinutes",minOf(load,pv,batt))
            val l=j.sample("loadSampleKwh",90000.0);val p=j.sample("pvSampleKwh",90000.0)
            val lo=j.sample("batteryMinV",500.0);val hi=j.sample("batteryMaxV",500.0)
            require((load==0L)==(l==null)&&(pv==0L)==(p==null)&&(batt==0L)==(lo==null)&&(lo==null)==(hi==null))
            if(lo!=null&&hi!=null)require(lo<=hi)
            return IntensiveCoverage(n,paired,load,pv,batt,l,p,lo,hi)
        }
    }
}
data class IntensiveDayReview(val day:Int,val coverage:IntensiveCoverage,val plansJudged:Long,val demandCompared:Long,
    val demandAboveBand:Long,val interpretation:String?,val confidence:String?,val questions:List<String>){
    companion object{
        fun parse(j:JSONObject,id:String):List<IntensiveDayReview>{
            require(j.getString("status")=="ok"&&j.getString("campaignId")==id)
            val a=j.getJSONArray("reviews");require(a.length()<=25)
            val result=(0 until a.length()).map{i->
                val row=a.getJSONObject(i);val r=row.getJSONObject("review")
                val day=r.count("day",25).toInt();require(day>=1)
                val judged=r.count("plansJudged");val compared=r.count("demandCompared",judged)
                val analysis=row.optJSONObject("analysis")
                val text=analysis?.getString("interpretation")?.also{require(it.length<=600)}
                val confidence=analysis?.getString("confidence")?.also{require(it in setOf("low","medium","high"))}
                val questions=analysis?.let{strings(it.getJSONArray("missingInformation"),5,160)}.orEmpty()
                IntensiveDayReview(day,IntensiveCoverage.parse(r,1440),judged,compared,r.count("demandAboveBand",compared),text,confidence,questions)
            }
            require(result.zipWithNext().all{(x,y)->x.day<y.day})
            return result
        }
    }
}
data class IntensiveCompletion(val campaignId:String,val asOf:Long,val reason:String,val daysCompleted:Int,val elapsedMs:Long,
    val coverage:IntensiveCoverage,val observationWindows:Long,val dailyReviews:Long,val dailyAnalyses:Long,
    val reconciledMicroUsd:Long,val estimatedMicroUsd:Long,val outstandingMicroUsd:Long,val remainingMicroUsd:Long,
    val attempts:Long,val recordedResponses:Long,val heldResponses:Long,val eventResponses:Long,
    val inputTokens:Long,val outputTokens:Long,val knowledge:Map<String,Long>?,val adjudicated:Long?,
    val suggestedMeasurements:List<String>){
    companion object{
        fun parse(j:JSONObject,id:String):IntensiveCompletion{
            require(j.getString("status")=="ok")
            val r=j.getJSONObject("report");require(r.getInt("schema")==1&&r.getString("campaignId")==id)
            val elapsed=r.count("elapsedMs",25*86_400_000L);val days=r.count("daysCompleted",25).toInt()
            require(elapsed/86_400_000L==days.toLong())
            val reason=r.getString("completionReason");require(reason.matches(Regex("[a-z_]{1,80}")))
            val f=r.getJSONObject("financial");val attempts=f.count("attempts");val responses=f.count("recordedResponses",attempts)
            val k=r.optJSONObject("knowledge")
            val knowledge=k?.getJSONObject("byStatus")?.let{v->
                val names=setOf("AI_SUGGESTION","HYPOTHESIS","SIMULATION_TESTED","OBSERVED","ESTABLISHED","CONTRADICTED","RETIRED","REJECTED")
                require(v.keys().asSequence().toSet()==names)
                names.associateWith{v.count(it)}
            }
            if(k!=null)require(k.count("revisions")==knowledge!!.values.sum())
            val tokens=f.getJSONObject("reportedTokens")
            return IntensiveCompletion(id,r.count("asOf",4_000_000_000_000L),reason,days,elapsed,
                IntensiveCoverage.parse(r.getJSONObject("coverage"),36_000),r.count("observationWindows",1200),
                r.count("dailyReviews",25),r.count("dailyAnalyses",25),
                f.count("reconciledMicroUsd",Long.MAX_VALUE),f.count("estimatedMicroUsd",Long.MAX_VALUE),
                f.count("outstandingMicroUsd",Long.MAX_VALUE),f.count("remainingMicroUsd",100_000_000),
                attempts,responses,f.count("heldResponses",responses),f.getJSONObject("responsesByKind").count("event",responses),
                tokens.count("inputTokens",Long.MAX_VALUE),tokens.count("outputTokens",Long.MAX_VALUE),
                knowledge,k?.count("adjudicatedReceipts",responses),strings(r.getJSONArray("suggestedMeasurements"),10,160))
        }
    }
}
data class IntensiveReports(val campaignId:String,val reviews:List<IntensiveDayReview>?,val completion:IntensiveCompletion?)
