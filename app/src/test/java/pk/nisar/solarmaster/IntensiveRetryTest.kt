package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.IntensiveRetry

class IntensiveRetryTest {
    private val base="inst|il-daily|campaign|1"
    @Test fun onlyExplicitPreDispatchRefusalCanRetry(){
        val body=JSONObject().put("status","rate_limited").put("retrySafe",true)
        assertTrue(IntensiveRetry.safe("rate_limited",body))
        assertFalse(IntensiveRetry.safe("provider_error",JSONObject().put("status","provider_error").put("retrySafe",true)))
        assertFalse(IntensiveRetry.safe("rate_limited",JSONObject(body.toString()).put("retrySafe","true")))
        assertFalse(IntensiveRetry.safe("routine_cooldown",body))
        assertFalse(IntensiveRetry.safe("rate_limited",JSONObject(body.toString()).put("key","receipt")))
        assertFalse(IntensiveRetry.safe("rate_limited",JSONObject(body.toString()).put("costMicroUsd",0)))
        assertFalse(IntensiveRetry.safe("rate_limited",null))
    }
    @Test fun retriesAreBoundedPersistedAndNeverReopenAnUnknownOrIncompleteAttempt(){
        val rows=mutableMapOf<String,IntensiveRetry.Attempt>()
        fun next(now:Long)=IntensiveRetry.nextKey(base,now){rows[it]}
        assertEquals(base,next(10L))
        rows[base]=IntensiveRetry.Attempt("PENDING",null)
        assertNull(next(1000000L))
        rows[base]=IntensiveRetry.Attempt("UNAVAILABLE",100L)
        assertNull(next(1000000L))
        rows[base]=IntensiveRetry.Attempt("DEFERRED",100L)
        assertNull(next(99L));assertNull(next(90099L));assertEquals(base+"|retry|1",next(90100L))
        rows[base+"|retry|1"]=IntensiveRetry.Attempt("DEFERRED",90200L)
        assertEquals(base+"|retry|2",next(180200L))
        rows[base+"|retry|2"]=IntensiveRetry.Attempt("DEFERRED",180300L)
        assertNull(next(900000L))
        rows.remove(base+"|retry|2");rows.remove(base)
        assertNull(next(900000L))
    }
}
