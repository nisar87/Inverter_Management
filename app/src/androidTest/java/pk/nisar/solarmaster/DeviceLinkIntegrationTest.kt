package pk.nisar.solarmaster

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.DeviceLinkRepository
import pk.nisar.solarmaster.data.Store
import java.io.IOException

/**
 * Drives the real repository (real Store, real DeviceLink parsing, real role and gate logic) against an in-memory server
 * that follows the server's documented behaviour. Nothing is injected into the UI; this checks state moves through the
 * repository the way the app uses it.
 */
class DeviceLinkIntegrationTest {
    private class FakeServer : Transport {
        var generation = 3L; var controller: String? = "phone-test"; var intentMode = "AUTO"; var intentGen = 1L
        var down = false; var authorizeOk = true
        override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
            if (down) throw IOException("down")
            if (deviceToken != "tok") return HttpReply(401, """{"reason":"bad_token"}""")
            return when (path) {
                "/api/device/status" -> HttpReply(200, """{"controllerId":${controller?.let { "\"$it\"" } ?: "null"},"generation":$generation,"state":"ok","heartbeatAgeMs":null,
                    "controllerHealthy":true,"intent":{"mode":"$intentMode","gen":$intentGen,"by":null},"you":"phone-test","youAreController":${controller == "phone-test"}}""")
                "/api/device/heartbeat" -> HttpReply(200, """{"ok":true}""")
                "/api/device/authorize" -> HttpReply(200, """{"allowed":$authorizeOk}""")
                "/api/device/intent" -> {
                    val j = org.json.JSONObject(jsonBody!!)
                    if (j.getLong("expectedGen") != intentGen) HttpReply(409, """{"ok":false,"reason":"stale_generation"}""")
                    else { intentMode = j.getString("mode"); intentGen++; HttpReply(200, """{"ok":true,"duplicate":false,"intent":{"mode":"$intentMode","gen":$intentGen}}""") }
                }
                else -> HttpReply(404, "{}")
            }
        }
    }
    private val server = FakeServer()

    @Before fun setUp() {
        Store.init(InstrumentationRegistry.getInstrumentation().targetContext)
        Store.set("server_url", "https://solar.example.com"); Store.deviceToken = "tok"
        DeviceLinkRepository.transportFactory = { server }
        DeviceLinkRepository.state.value = pk.nisar.solarmaster.data.LinkState()
    }
    @After fun tearDown() {
        DeviceLinkRepository.unlink(); Store.set("server_url", "")
        DeviceLinkRepository.transportFactory = { pk.nisar.solarmaster.data.OkHttpTransport(it) }
    }

    @Test fun controllerGetsFreshApprovalAndSharedIntent() {
        DeviceLinkRepository.sync()
        assertEquals(DeviceRole.CONTROLLER, DeviceLinkRepository.state.value.role)
        assertTrue(DeviceLinkRepository.automationAllowed())
        assertEquals(Intent.AUTO, DeviceLinkRepository.sharedIntent())
    }

    @Test fun serverRefusalOrOutageRemovesAutomation() {
        server.authorizeOk = false; DeviceLinkRepository.sync()
        assertFalse(DeviceLinkRepository.automationAllowed())
        server.authorizeOk = true; DeviceLinkRepository.sync(); assertTrue(DeviceLinkRepository.automationAllowed())
        server.down = true
        // An outage after a successful sync: the approval is not carried on for ever.
        val later = System.currentTimeMillis() + 25_000
        DeviceLinkRepository.sync(later)
        assertFalse(DeviceLinkRepository.automationAllowed(later))
        assertEquals(DeviceRole.CONTROLLER, DeviceLinkRepository.state.value.role)   // last state still recent, but approval is stale
        val muchLater = System.currentTimeMillis() + 200_000
        DeviceLinkRepository.sync(muchLater)
        assertEquals(DeviceRole.OFFLINE, DeviceLinkRepository.state.value.role); assertNull(DeviceLinkRepository.sharedIntent(muchLater))
    }

    @Test fun anotherPhoneBeingControllerMakesThisOneAViewer() {
        server.controller = "phone-other"; DeviceLinkRepository.sync()
        assertEquals(DeviceRole.VIEWER, DeviceLinkRepository.state.value.role); assertFalse(DeviceLinkRepository.automationAllowed())
    }

    @Test fun generationChangeInvalidatesEarlierApproval() {
        DeviceLinkRepository.sync(); assertTrue(DeviceLinkRepository.automationAllowed())
        server.generation++; server.controller = "phone-other"
        DeviceLinkRepository.sync()
        assertFalse(DeviceLinkRepository.automationAllowed())
    }

    @Test fun pushedIntentIsSharedAndStaleOneIsRefused() {
        DeviceLinkRepository.sync()
        assertNull(DeviceLinkRepository.pushIntent(Intent.KEEP_ON))
        assertEquals(Intent.KEEP_ON, DeviceLinkRepository.sharedIntent()); assertEquals(2L, server.intentGen)
        // Another phone changes it first; this phone still holds the older generation.
        server.intentMode = "KEEP_OFF"; server.intentGen = 5
        val saved = DeviceLinkRepository.state.value
        DeviceLinkRepository.state.value = saved.copy(status = saved.status!!.copy(intentGen = 2))
        val msg = DeviceLinkRepository.pushIntent(Intent.AUTO)
        assertNotNull(msg); assertEquals("KEEP_OFF", server.intentMode)
        assertEquals(Intent.KEEP_OFF, DeviceLinkRepository.sharedIntent())
    }

    @Test fun unenrolledPhoneIsNeverAController() {
        DeviceLinkRepository.unlink(); DeviceLinkRepository.sync()
        assertEquals(DeviceRole.UNLINKED, DeviceLinkRepository.state.value.role)
        assertFalse(DeviceLinkRepository.automationAllowed()); assertNull(DeviceLinkRepository.sharedIntent())
    }
}
