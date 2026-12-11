package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** FINAL-02: the shared intelligence contract is strict, bounded and withdrawn when authority or freshness lapse. */
class SharedIntelligenceCodecTest {
    private val t = 1_765_000_000_000L
    private fun sample() = SharedIntelligence(t, "a".repeat(32), listOf(SharedForecastDay("2026-12-11", 6.0, 8.0, 11.0)), SharedForecastQuality(21, 14.0),
        SharedNight(29_000_000, 29_000_660, 2.0, 2.6, 3.2, 14), SharedReserve(54.0, listOf("NIGHT_DEMAND_HIGH"), 71.0, 9.0, "ANCHORED"),
        SharedRecovery(false, null, "WAITING"), SharedPlan("SOLAR_BATTERY_THEN_GRID", "Least grid energy.",
            listOf(SharedOutcome("GRID_ON", true, 71.0, 3.2, emptyList()))), SharedDecision("HOLD", "Simulation.", "Nothing.", listOf("SIMULATION"), t - 1000),
        listOf(SharedMaintenance("panels", "Solar panel cleanliness", "DUE", t)), SharedPump("CLEAR", emptyList()),
        listOf(SharedReport("daily", "2026-12-10", "A sunny day.", "local", t - 5000)))

    @Test fun roundTripsExactly() {
        val j = SharedIntelligenceCodec.encode(sample())
        assertEquals(sample(), SharedIntelligenceCodec.decode(JSONObject(j.toString())))
    }

    @Test fun refusesUnknownFieldsOutOfRangeValuesAndUnknownStrategies() {
        val j = SharedIntelligenceCodec.encode(sample())
        fun bad(f: (JSONObject) -> Unit) = assertTrue(runCatching { SharedIntelligenceCodec.decode(JSONObject(j.toString()).also(f)) }.isFailure)
        bad { it.put("latitude", 33.6) }
        bad { it.getJSONObject("reserve").put("requiredPct", 140) }
        bad { it.getJSONObject("plan").put("chosen", "CLOSE_BREAKER") }
        bad { it.getJSONObject("night").put("highKwh", 1.0) }
        bad { it.getJSONObject("decision").put("atMs", t + 1) }
        assertTrue(runCatching { SharedIntelligenceCodec.encode(sample().copy(reports = List(11) { sample().reports[0] })) }.isFailure)
    }

    @Test fun aViewerShowsItOnlyWhileTheSameHealthyControllerHoldsAndWithinTheHold() {
        val env = SharedIntelligenceEnvelope("phone-master-0001", 3, t, 1_000, sample())
        val a = AuthorityState("phone-master-0001", 3, "active", 1000, true, "AUTO", 1, null, "phone-viewer-0002", false)
        assertNotNull(SharedIntelligenceCodec.current(env, a, 10_000))
        assertNull(SharedIntelligenceCodec.current(env, a.copy(generation = 4), 10_000))
        assertNull(SharedIntelligenceCodec.current(env, a.copy(controllerHealthy = false), 10_000))
        assertNull(SharedIntelligenceCodec.current(env, a, SharedIntelligenceCodec.HOLD_MS))
        assertNull(SharedIntelligenceCodec.current(env, a, -1))
    }

    @Test fun readsTheServerEnvelope() {
        val body = JSONObject().put("ok", true).put("snapshot", JSONObject().put("by", "phone-master-0001").put("generation", 3).put("receivedAt", t)
            .put("ageMs", 10).put("data", SharedIntelligenceCodec.encode(sample())))
        assertEquals(sample(), SharedIntelligenceCodec.read(body)!!.data)
        assertNull(SharedIntelligenceCodec.read(JSONObject().put("ok", true).put("snapshot", JSONObject.NULL)))
    }
}
