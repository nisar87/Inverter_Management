package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.Status

/** Server receipt age, transport and master-local sample-to-publish lag.
 * Never refresh a future, stale or previous-authority observation. */
object SharedLivePolicy {
    const val MAX_AGE_MS=300_000L
    const val MAX_CLOCK_SKEW_MS=120_000L
    data class Accepted(val status:Status?,val breakerClosed:Boolean?,val breakerAt:Long?)
    fun accept(t:SharedTelemetry,a:AuthorityState,elapsedMs:Long,wallMs:Long):Accepted?{
        if(a.state!="active" || !a.controllerHealthy || a.controllerId.isNullOrBlank() ||
            t.by!=a.controllerId || t.generation!=a.generation || a.generation<=0 ||
            elapsedMs !in 0..MAX_AGE_MS || wallMs<=MAX_AGE_MS ||
            t.atMs !in 1..4_000_000_000_000L || t.receivedAt !in 1..4_000_000_000_000L ||
            kotlin.math.abs(t.atMs-t.receivedAt)>MAX_CLOCK_SKEW_MS)return null
        val age=t.ageMs?.takeIf{it in 0..MAX_AGE_MS}?.plus(elapsedMs) ?:return null
        if(age>=MAX_AGE_MS)return null
        val status=t.status?.let{j->
            runCatching{
                val f=j.get("fetchedAt")
                require(f is Number && f.toDouble()==f.toLong().toDouble())
                val fetched=f.toLong()
                require(fetched in 1..t.atMs && t.atMs-fetched<MAX_AGE_MS)
                val total=age+t.atMs-fetched
                require(total<MAX_AGE_MS)
                val raw=StatusJson.fromJson(j,wallMs-total,wallMs)
                require(raw.updateAgeMin>=0)
                // Provider age is minute-rounded; count a further minute.
                raw.copy(updateAgeMin=raw.updateAgeMin+1).takeUnless{it.stale}
            }.getOrNull()
        }
        val breaker=t.breaker?.let{j->
            runCatching{
                require(j.get("fresh")==true)
                val read=j.get("readAtMs");require(read is Number && read.toDouble()==read.toLong().toDouble())
                val at=read.toLong();require(at in 1..t.atMs)
                val total=age+t.atMs-at;require(total in 0 until MAX_AGE_MS)
                val closed=j.get("closed") as? Boolean ?:error("Unknown breaker state")
                closed to (wallMs-total)
            }.getOrNull()
        }
        return Accepted(status,breaker?.first,breaker?.second)
    }
}
