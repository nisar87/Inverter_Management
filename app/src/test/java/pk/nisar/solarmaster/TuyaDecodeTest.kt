package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.TuyaDecode
import pk.nisar.solarmaster.core.TuyaDecode.Freshness

class TuyaDecodeTest {
    // The three observed payloads from spec 6.1, without keys or device id.
    private val a = mapOf<String, Any?>("1" to 82957, "9" to 0, "11" to true, "13" to 947, "15" to 0, "16" to true, "104" to 926, "105" to 503, "116" to 2371, "117" to 3950, "118" to 867)
    private val b = mapOf<String, Any?>("1" to 82966, "9" to 0, "11" to true, "13" to 946, "15" to 0, "16" to true, "104" to 908, "105" to 506, "116" to 2385, "117" to 3250, "118" to 710)
    private val c = mapOf<String, Any?>("1" to 82967, "9" to 0, "11" to true, "13" to 946, "15" to 0, "16" to true, "104" to 910, "105" to 505, "116" to 2385, "117" to 3250, "118" to 710)

    @Test fun decodesObservedPayload() {
        val r = TuyaDecode.decode(a)
        assertEquals(829.57, r.importKwh!!, 1e-9); assertEquals(94.7, r.prepaidKwh!!, 1e-9)
        assertEquals(237.1, r.volts!!, 1e-9); assertEquals(3.95, r.amps!!, 1e-9); assertEquals(867.0, r.watts!!, 1e-9)
        assertEquals(0.926, r.powerFactor!!, 1e-9); assertEquals(50.3, r.hz!!, 1e-9)
        assertEquals(true, r.closed); assertEquals(true, r.prepaidOn); assertEquals(0L, r.faultBits)
    }

    @Test fun positionComesFromDps16NotDps1() {
        val r = TuyaDecode.decode(mapOf("1" to 0, "16" to true))
        assertEquals(true, r.closed)
        assertNull(TuyaDecode.decode(mapOf("1" to 5)).closed)       // no DPS 16: position unknown, not "off"
    }

    @Test fun powerMatchesVoltsAmpsAndFactor() {
        for (m in listOf(a, b, c)) assertEquals(true, TuyaDecode.decode(m).powerConsistent())
        assertEquals(false, TuyaDecode.decode(a + mapOf("118" to 3000)).powerConsistent())
        assertNull(TuyaDecode.decode(mapOf("118" to 700)).powerConsistent())
    }

    @Test fun missingPointsAreNullNotZero() {
        val r = TuyaDecode.decode(mapOf("16" to false))
        assertNull(r.watts); assertNull(r.importKwh); assertEquals(false, r.closed)
    }

    @Test fun counterStepsAreExact() {
        assertEquals(9L, TuyaDecode.deltaHundredths(82957, 82966))
        assertEquals(1L, TuyaDecode.deltaHundredths(82966, 82967))
        assertNull(TuyaDecode.deltaHundredths(82967, 100))           // reset or replaced device
        assertNull(TuyaDecode.deltaHundredths(null, 5))
    }

    @Test fun partialUpdatesKeepOlderValues() {
        val m = TuyaDecode.merge(a, mapOf("118" to 500))
        assertEquals(500.0, TuyaDecode.decode(m).watts!!, 0.0); assertEquals(829.57, TuyaDecode.decode(m).importKwh!!, 1e-9)
    }

    @Test fun freshnessIsNotJustASocketAnswer() {
        val ra = TuyaDecode.decode(a); val rb = TuyaDecode.decode(b); val rc = TuyaDecode.decode(c)
        assertEquals(Freshness.FRESH, TuyaDecode.freshness(ra, rb, true, 1000))
        assertEquals(Freshness.UNCHANGED, TuyaDecode.freshness(rc, rc, true, 1000))      // legitimately identical
        assertEquals(Freshness.STALE, TuyaDecode.freshness(rc, rc, false, 1000))         // no refresh answer and nothing moved
        assertEquals(Freshness.STALE, TuyaDecode.freshness(ra, rb, true, 10 * 60_000L))  // too old whatever the values
        assertEquals(Freshness.UNKNOWN, TuyaDecode.freshness(null, ra, false, 0))
    }

    @Test fun invalidCountersAndUnacknowledgedRefreshAreNotTrustworthy() {
        for (value in listOf(-1, 1.5, Double.NaN, Double.POSITIVE_INFINITY, "-1", "bad")) {
            assertNull(TuyaDecode.decode(mapOf("1" to value)).importRaw)
        }
        assertEquals(Freshness.STALE, TuyaDecode.freshness(TuyaDecode.decode(a), TuyaDecode.decode(b), false, 1000))
        assertEquals(Freshness.STALE, TuyaDecode.freshness(null, TuyaDecode.decode(a), true, -1))
        assertEquals(Freshness.UNKNOWN, TuyaDecode.freshness(null, TuyaDecode.decode(emptyMap()), true, 0))
    }

    @Test fun observationModeCanOnlyTriggerARefresh() {
        assertTrue(TuyaDecode.observationWriteAllowed("106", true))
        assertFalse(TuyaDecode.observationWriteAllowed("106", false))
        for (k in listOf("16", "1", "9", "11", "13", "15", "19")) assertFalse(TuyaDecode.observationWriteAllowed(k, true))
    }
}
