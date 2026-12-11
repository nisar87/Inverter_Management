package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.io.IOException

class DeviceLinkTest {
    private class Fake(val replies: MutableMap<String, HttpReply> = mutableMapOf(), var fail: Boolean = false) : Transport {
        val calls = mutableListOf<Triple<String, String, String?>>()
        override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
            calls += Triple(path, deviceToken ?: "", jsonBody)
            if (fail) throw IOException("down")
            return replies[path] ?: HttpReply(404, "{}")
        }
    }
    private fun link(f: Fake, token: String? = "tok") = DeviceLink(f, { token }, { "op-1" })
    private val statusJson = """{"controllerId":"phone-a","generation":4,"state":"ok","heartbeatAgeMs":null,"controllerHealthy":true,
        "intent":{"mode":"KEEP_ON","gen":7,"by":null},"you":"phone-a","youAreController":true}"""

    @Test fun statusParsesAndJsonNullsBecomeNull() {
        val r = link(Fake(mutableMapOf("/api/device/status" to HttpReply(200, statusJson)))).status()
        assertTrue(r.ok); val s = r.value!!
        assertEquals("phone-a", s.controllerId); assertEquals(4L, s.generation); assertNull(s.heartbeatAgeMs)
        assertNull(s.intentBy); assertEquals("KEEP_ON", s.intentMode); assertEquals(7L, s.intentGen); assertTrue(s.youAreController)
    }

    @Test fun noTokenMeansNoCallAndUnreachableIsCodeZero() {
        val f = Fake(); assertEquals("not_linked", link(f, null).status().reason); assertTrue(f.calls.isEmpty())
        f.fail = true; val r = link(f).status(); assertTrue(r.unreachable); assertFalse(r.ok)
    }

    @Test fun tokenIsSentOnlyAsHeader() {
        val f = Fake(mutableMapOf("/api/device/status" to HttpReply(200, statusJson))); link(f).status()
        assertEquals("tok", f.calls[0].second); assertFalse((f.calls[0].third ?: "").contains("tok"))
    }

    @Test fun errorStatusIsNotSuccess() {
        val r = link(Fake(mutableMapOf("/api/device/status" to HttpReply(401, """{"reason":"bad_token"}""")))).status()
        assertFalse(r.ok); assertEquals(401, r.code); assertEquals("bad_token", r.reason)
    }

    @Test fun intentSendsExpectedGenerationAndOpId() {
        val f = Fake(mutableMapOf("/api/device/intent" to HttpReply(200, """{"ok":true,"duplicate":false,"intent":{"mode":"KEEP_OFF","gen":8}}""")))
        val r = link(f).submitIntent("KEEP_OFF", 7)
        assertTrue(r.ok); assertEquals(8L, r.value!!.gen)
        val body = f.calls[0].third!!; assertTrue(body.contains("\"expectedGen\":7")); assertTrue(body.contains("\"opId\":\"op-1\""))
    }

    @Test fun staleIntentSurfacesReason() {
        val r = link(Fake(mutableMapOf("/api/device/intent" to HttpReply(409, """{"ok":false,"reason":"stale_generation"}""")))).submitIntent("AUTO", 1)
        assertFalse(r.ok); assertEquals("stale_generation", r.reason)
    }

    @Test fun aiRefusalsBecomeOutcomesNotSuccess() {
        val r = link(Fake(mutableMapOf("/api/device/ai/report" to HttpReply(409, """{"status":"over_cap"}""")))).aiReport("daily", "2026-12-08", mapOf("pvKwh" to 5.0))
        assertEquals("over_cap", r.value?.status); assertFalse(r.ok)
    }

    @Test fun sharedEventReturnsRevisionOrReasonAndSendsTheOperationId() {
        val f = Fake(mutableMapOf("/api/device/shared/event" to HttpReply(200, """{"ok":true,"rev":12}""")))
        val r = link(f).sharedEvent("command.begin", org.json.JSONObject().put("commandId", "c1"), opId = "begin-c1", generation = 4)
        assertEquals(12L, r.value); val body = f.calls[0].third!!
        assertTrue(body.contains("\"opId\":\"begin-c1\"")); assertTrue(body.contains("\"generation\":4"))
        val refused = link(Fake(mutableMapOf("/api/device/shared/event" to HttpReply(409, """{"ok":false,"reason":"command_in_progress"}""")))).sharedEvent("command.begin", org.json.JSONObject())
        assertFalse(refused.ok); assertEquals("command_in_progress", refused.reason)
    }

    @Test fun roleRules() {
        val s = AuthorityState("a", 1, "ok", null, true, "AUTO", 1, null, "a", true)
        val now = 1_000_000L
        assertEquals(DeviceRole.UNLINKED, DeviceRoles.of(false, s, now, now))
        assertEquals(DeviceRole.OFFLINE, DeviceRoles.of(true, null, null, now))
        assertEquals(DeviceRole.OFFLINE, DeviceRoles.of(true, s, now - 91_000, now))
        assertEquals(DeviceRole.OFFLINE, DeviceRoles.of(true, s.copy(state = "journal_corrupt"), now, now))
        assertEquals(DeviceRole.NO_CONTROLLER, DeviceRoles.of(true, s.copy(controllerId = null, youAreController = false), now, now))
        assertEquals(DeviceRole.VIEWER, DeviceRoles.of(true, s.copy(youAreController = false), now, now))
        assertEquals(DeviceRole.CONTROLLER, DeviceRoles.of(true, s, now, now))
    }

    @Test fun automationNeedsFreshMatchingApproval() {
        val now = 1_000_000L
        assertTrue(DeviceRoles.mayAutomate(DeviceRole.CONTROLLER, now - 5_000, 4, 4, now))
        assertFalse(DeviceRoles.mayAutomate(DeviceRole.CONTROLLER, now - 25_000, 4, 4, now))
        assertFalse(DeviceRoles.mayAutomate(DeviceRole.CONTROLLER, now - 1_000, 3, 4, now))
        assertFalse(DeviceRoles.mayAutomate(DeviceRole.CONTROLLER, null, null, 4, now))
        assertFalse(DeviceRoles.mayAutomate(DeviceRole.VIEWER, now, 4, 4, now))
        assertFalse(DeviceRoles.mayAutomate(DeviceRole.OFFLINE, now, 4, 4, now))
    }

    @Test fun serverUrlRules() {
        assertEquals("https://solar.example.com", ServerUrl.normalize(" https://solar.example.com/ "))
        assertEquals("https://solar.example.com:8443", ServerUrl.normalize("https://Solar.Example.com:8443"))
        // Plain http is never accepted, on any network: credentials are bound to a TLS origin.
        assertNull(ServerUrl.normalize("http://192.168.1.20:8080")); assertNull(ServerUrl.normalize("http://localhost:3000"))
        assertNull(ServerUrl.normalize("http://example.com"))
        assertNull(ServerUrl.normalize("https://x.com/path")); assertNull(ServerUrl.normalize("https://user:pw@x.com"))
        assertNull(ServerUrl.normalize("ftp://x.com")); assertNull(ServerUrl.normalize("https://x.com:99999")); assertNull(ServerUrl.normalize("https://"))
    }
}
