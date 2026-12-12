package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.io.IOException

class ServerSyncTest {
    private class Fake(val replies: MutableMap<String, HttpReply> = mutableMapOf(), var fail: Boolean = false) : Transport {
        val calls = mutableListOf<Pair<String, String?>>()
        override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
            calls += method + " " + path to jsonBody
            if (fail) throw IOException("down")
            return replies[path] ?: HttpReply(404, "{}")
        }
    }
    private val slept = mutableListOf<Long>()
    private fun client(f: Fake, token: String? = "tok") = ServerStatusClient(f, { token }, { slept += it }, 3)
    private val cfg = """{"version":3,"values":{"reservePct":45,"unitsTargets":null,"apiKey":"x","bogus":1},"ownerMustSet":["unitsTargets"]}"""

    @Test fun classifyStates() {
        assertEquals(ServerState.UNREACHABLE, ServerStateRules.classify(null, true, false, 1000))
        assertEquals(ServerState.CONNECTED, ServerStateRules.classify(1000, true, false, 5000))
        assertEquals(ServerState.STALE, ServerStateRules.classify(0, true, false, 120_000))
        assertEquals(ServerState.STALE, ServerStateRules.classify(1000, false, false, 2000))
        assertEquals(ServerState.STALE, ServerStateRules.classify(1000, true, true, 2000))
        assertEquals(ServerState.UNREACHABLE, ServerStateRules.classify(0, true, false, 400_000))
    }

    @Test fun backoffDoublesAndCaps() {
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L), (0..6).map { Backoff.delayMs(it) })
    }

    @Test fun unreachableGetRetriesWithBackoffThenReports() {
        val f = Fake(fail = true); slept.clear()
        assertEquals(PullOutcome.Unreachable, client(f).pullSettings())
        assertEquals(3, f.calls.size); assertEquals(listOf(1000L, 2000L), slept)
    }

    @Test fun pullDropsSecretsAndUnknownKeys() {
        val s = (client(Fake(mutableMapOf("/api/device/config" to HttpReply(200, cfg)))).pullSettings() as PullOutcome.Got).snapshot
        assertEquals(3L, s.version); assertEquals(mapOf("reservePct" to "45", "unitsTargets" to "null"), s.values)
        assertEquals(2, s.droppedKeys); assertEquals(listOf("unitsTargets"), s.ownerMustSet)
    }

    @Test fun pushSendsVersionAndRefusesSecretsOrUnknownKeys() {
        val f = Fake(mutableMapOf("/api/device/config" to HttpReply(200, """{"status":"ok","version":4,"values":{}}""")))
        assertEquals(PushOutcome.Applied(4), client(f).pushSettings(3, mapOf("reservePct" to "50")))
        assertTrue(f.calls[0].second!!.contains("\"expectedVersion\":3"))
        f.calls.clear()
        assertTrue(client(f).pushSettings(3, mapOf("apiKey" to "\"x\"")) is PushOutcome.Rejected)
        assertTrue(client(f).pushSettings(3, mapOf("schedules" to """[{"name":"a","token":"b"}]""")) is PushOutcome.Rejected)
        assertTrue(client(f).pushSettings(3, mapOf("reservePct" to "{broken")) is PushOutcome.Rejected)
        assertTrue(f.calls.isEmpty())
    }

    @Test fun conflictIsReportedNeverRetriedOrOverwritten() {
        val f = Fake(mutableMapOf("/api/device/config" to HttpReply(409, """{"status":"conflict","version":5,"values":{"reservePct":60}}""")))
        val r = client(f).pushSettings(3, mapOf("reservePct" to "50")) as PushOutcome.Conflict
        assertEquals(5L, r.latest!!.version); assertEquals(1, f.calls.size)
    }

    @Test fun pushUnreachableIsSentOnce() {
        val f = Fake(fail = true)
        assertEquals(PushOutcome.Unreachable, client(f).pushSettings(1, mapOf("reservePct" to "50"))); assertEquals(1, f.calls.size)
    }

    @Test fun notLinkedMakesNoCall() {
        val f = Fake(); assertEquals(PullOutcome.NotLinked, client(f, null).pullSettings()); assertTrue(f.calls.isEmpty())
    }

    @Test fun statusReading() {
        val f = Fake(mutableMapOf("/api/device/status" to HttpReply(200, """{"state":"journal_fault"}""")))
        assertEquals(StatusReading(true, true, null), client(f).readStatus())
        assertFalse(client(Fake(fail = true)).readStatus().ok)
    }

    @Test fun fallbackNeverSwitchesBecauseServerIsGone() {
        for (s in listOf(ServerState.STALE, ServerState.UNREACHABLE)) {
            val d = OfflineFallback.decide(s, manualCommand = false, autoWantsBreakerChange = true, localStateKnown = true)
            assertEquals(FallbackAction.HOLD_AND_ALERT, d.action); assertFalse(d.mayAutoSwitchBreaker); assertTrue(d.showBanner)
            val k = OfflineFallback.decide(s, false, false, true)
            assertEquals(FallbackAction.KEEP_LOCAL, k.action); assertFalse(k.mayAutoSwitchBreaker); assertTrue(k.showBanner)
        }
    }

    @Test fun unsureLocalStateHolds() {
        assertEquals(FallbackAction.HOLD_AND_ALERT, OfflineFallback.decide(ServerState.CONNECTED, false, true, false).action)
        assertEquals(FallbackAction.NO_RESTRICTION, OfflineFallback.decide(ServerState.CONNECTED, false, true, true).action)
    }

    @Test fun manualAlwaysWins() {
        for (s in ServerState.values()) for (known in listOf(true, false))
            assertEquals(FallbackAction.MANUAL_WINS, OfflineFallback.decide(s, true, true, known).action)
    }

    @Test fun versionLabelsAndBanner() {
        assertEquals("Settings: applied v2, server has v3", SettingsVersionView.label(2, 3))
        assertNull(ServerBannerText.of(ServerState.CONNECTED, null))
        assertNotNull(ServerBannerText.of(ServerState.UNREACHABLE, null))
    }
}
