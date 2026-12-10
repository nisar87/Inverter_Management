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
 * that follows the server's documented behaviour. Nothing is injected into the UI. The monotonic clock is injected so
 * freshness can be tested without sleeping.
 */
class DeviceLinkIntegrationTest {
    private class FakeServer : Transport {
        var generation = 3L; var controller: String? = "phone-test"; var intentMode = "AUTO"; var intentGen = 1L
        var down = false; var authorizeOk = true; var dropIntentReply = false
        var duringStatus: (() -> Unit)? = null
        val ops = mutableMapOf<String, String>()
        override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
            if (down) throw IOException("down")
            if (deviceToken != "tok" && deviceToken != "tok2") return HttpReply(401, """{"reason":"bad_token"}""")
            return when (path) {
                "/api/device/status" -> {
                    val reply = HttpReply(200, """{"controllerId":${controller?.let { "\"$it\"" } ?: "null"},"generation":$generation,"state":"active","heartbeatAgeMs":null,
                        "controllerHealthy":true,"intent":{"mode":"$intentMode","gen":$intentGen,"by":null},"you":"phone-test","youAreController":${controller == "phone-test"}}""")
                    duringStatus?.invoke(); reply
                }
                "/api/device/heartbeat" -> HttpReply(200, """{"ok":true}""")
                "/api/device/work-lease" -> if(controller=="phone-test")HttpReply(200,
                    """{"ok":true,"generation":$generation,"you":"phone-test","validMs":15000,"vendorWaitMs":0}""") else HttpReply(409,"{}")
                "/api/device/authorize" -> HttpReply(200, """{"allowed":$authorizeOk}""")
                "/api/device/intent" -> {
                    val j = org.json.JSONObject(jsonBody!!); val op = j.getString("opId")
                    val reply = ops[op]?.let { HttpReply(200, """{"ok":true,"duplicate":true,"intent":$it}""") } ?: run {
                        if (j.getLong("expectedGen") != intentGen) HttpReply(409, """{"ok":false,"reason":"stale_generation"}""")
                        else { intentMode = j.getString("mode"); intentGen++; val i = """{"mode":"$intentMode","gen":$intentGen}"""; ops[op] = i; HttpReply(200, """{"ok":true,"duplicate":false,"intent":$i}""") }
                    }
                    if (dropIntentReply) throw IOException("reply lost") else reply
                }
                "/api/device/shared/event" -> {
                    val j = org.json.JSONObject(jsonBody!!); val type = j.getString("type"); val pl = j.getJSONObject("payload")
                    when {
                        controller != "phone-test" || j.optLong("generation", -1) != generation -> HttpReply(409, """{"ok":false,"reason":"not_controller"}""")
                        type == "command.begin" && openCommand != null -> HttpReply(409, """{"ok":false,"reason":"command_in_progress"}""")
                        type == "command.begin" -> { openCommand = pl.getString("commandId"); HttpReply(200, """{"ok":true,"rev":1}""") }
                        type == "command.finish" -> { finished += pl.getString("outcome"); openCommand = null; HttpReply(200, """{"ok":true,"rev":2}""") }
                        else -> HttpReply(400, """{"ok":false,"reason":"invalid"}""")
                    }
                }
                else -> HttpReply(404, "{}")
            }
        }
        var openCommand: String? = null; val finished = mutableListOf<String>()
    }
    private val server = FakeServer()
    private var mono = 1_000_000L

    @Before fun setUp() {
        DeviceLinkRepository.stopLoop()   // CP1-08: no production loop may tick through the injected transport and clock
        Store.init(InstrumentationRegistry.getInstrumentation().targetContext)
        Store.set("server_url", "https://solar.example.com"); Store.set("device_token_origin", "https://solar.example.com"); Store.deviceToken = "tok"
        Store.set("intent_pending", ""); Store.set("install_member", "")
        DeviceLinkRepository.transportFactory = { server }
        DeviceLinkRepository.monoClock = { mono }
        DeviceLinkRepository.state.value = pk.nisar.solarmaster.data.LinkState()
    }
    @After fun tearDown() {
        DeviceLinkRepository.unlink(); Store.set("server_url", ""); Store.set("install_member", "")
        DeviceLinkRepository.transportFactory = { pk.nisar.solarmaster.data.OkHttpTransport(it) }
        DeviceLinkRepository.monoClock = { android.os.SystemClock.elapsedRealtime() }
    }
    private fun role() = DeviceLinkRepository.state.value.role(mono)

    @Test fun controllerGetsFreshApprovalAndSharedIntent() {
        DeviceLinkRepository.sync(mono)
        assertEquals(DeviceRole.CONTROLLER, role()); assertTrue(DeviceLinkRepository.automationAllowed(mono)); assertEquals(Intent.AUTO, DeviceLinkRepository.sharedIntent(mono))
    }

    @Test fun anyFailedSyncWithdrawsApprovalAtOnce() {
        DeviceLinkRepository.sync(mono); assertTrue(DeviceLinkRepository.automationAllowed(mono))
        mono += 1_000; server.authorizeOk = false; DeviceLinkRepository.sync(mono)
        assertFalse(DeviceLinkRepository.automationAllowed(mono))
        mono += 1_000; server.authorizeOk = true; DeviceLinkRepository.sync(mono); assertTrue(DeviceLinkRepository.automationAllowed(mono))
        mono += 1_000; server.down = true; DeviceLinkRepository.sync(mono)
        assertFalse("an unreachable server must not leave a 20 s window", DeviceLinkRepository.automationAllowed(mono))
    }

    @Test fun approvalAndSharedIntentExpireByTheMonotonicClock() {
        DeviceLinkRepository.sync(mono)
        mono += 21_000; assertFalse(DeviceLinkRepository.automationAllowed(mono)); assertNotNull(DeviceLinkRepository.sharedIntent(mono))
        mono += 10_000; assertNull(DeviceLinkRepository.sharedIntent(mono))                     // 31 s without confirmation
        mono += 70_000; assertEquals(DeviceRole.OFFLINE, role())
    }

    @Test fun approvalIsBoundToOperationGenerationAndIntent() {
        assertTrue(DeviceLinkRepository.authorizeFor("op-a", mono))
        assertTrue(DeviceLinkRepository.automationAllowed(mono, "op-a")); assertFalse(DeviceLinkRepository.automationAllowed(mono, "op-b"))
        server.intentGen++                                       // someone changed the instruction
        DeviceLinkRepository.state.value = DeviceLinkRepository.state.value.copy(status = DeviceLinkRepository.state.value.status!!.copy(intentGen = server.intentGen))
        assertFalse(DeviceLinkRepository.automationAllowed(mono, "op-a"))
    }

    @Test fun generationChangeAndAnotherControllerInvalidateApproval() {
        DeviceLinkRepository.sync(mono); assertTrue(DeviceLinkRepository.automationAllowed(mono))
        server.generation++; server.controller = "phone-other"; mono += 1_000; DeviceLinkRepository.sync(mono)
        assertEquals(DeviceRole.VIEWER, role()); assertFalse(DeviceLinkRepository.automationAllowed(mono)); assertFalse(DeviceLinkRepository.authorizeFor("x", mono))
    }

    @Test fun anInFlightSyncCannotRestoreAuthorizationAfterUnlink() {
        server.duringStatus = { DeviceLinkRepository.unlink() }
        DeviceLinkRepository.sync(mono)
        assertFalse(DeviceLinkRepository.automationAllowed(mono)); assertFalse(DeviceLinkRepository.state.value.linked)
        assertNull(DeviceLinkRepository.sharedIntent(mono))
    }

    @Test fun anInFlightSyncCannotApplyAfterCredentialRotation() {
        server.duringStatus = { Store.deviceToken = "tok2" }       // the identity changes while the request is in flight
        DeviceLinkRepository.sync(mono)
        assertFalse(DeviceLinkRepository.automationAllowed(mono)); assertFalse(DeviceLinkRepository.state.value.linked)
    }

    @Test fun aChangedServerAddressMeansNotLinkedUntilEnrolledAgain() {
        DeviceLinkRepository.sync(mono); assertTrue(DeviceLinkRepository.configured)
        assertTrue(DeviceLinkRepository.saveServer("https://other.example.com"))
        assertFalse(DeviceLinkRepository.configured); assertFalse(DeviceLinkRepository.automationAllowed(mono)); assertNull(DeviceLinkRepository.sharedIntent(mono))
    }

    @Test fun confirmedIntentOnlyAndStaleIsRefused() {
        DeviceLinkRepository.sync(mono)
        assertNull(DeviceLinkRepository.pushIntent(Intent.KEEP_ON)); assertEquals(Intent.KEEP_ON, DeviceLinkRepository.sharedIntent(mono)); assertEquals(2L, server.intentGen)
        server.intentMode = "KEEP_OFF"; server.intentGen = 5
        val saved = DeviceLinkRepository.state.value
        DeviceLinkRepository.state.value = saved.copy(status = saved.status!!.copy(intentGen = 2))
        assertNotNull(DeviceLinkRepository.pushIntent(Intent.AUTO))
        assertEquals("KEEP_OFF", server.intentMode); assertEquals(Intent.KEEP_OFF, DeviceLinkRepository.sharedIntent(mono)); assertNull(DeviceLinkRepository.loadPending())
    }

    @Test fun noRequestIsSentWhileTheServerHasNotConfirmedThisPhone() {
        DeviceLinkRepository.sync(mono); mono += 40_000
        assertNotNull(DeviceLinkRepository.pushIntent(Intent.KEEP_OFF)); assertEquals("AUTO", server.intentMode)
    }

    @Test fun anUncertainSubmissionIsReconciledByItsOperationIdNotRepeated() {
        DeviceLinkRepository.sync(mono)
        server.dropIntentReply = true                                   // the server applied it but the answer was lost
        assertNotNull(DeviceLinkRepository.pushIntent(Intent.KEEP_ON))
        assertEquals("KEEP_ON", server.intentMode); assertEquals(2L, server.intentGen)
        val pending = DeviceLinkRepository.loadPending(); assertNotNull(pending)
        server.dropIntentReply = false; mono += 1_000
        DeviceLinkRepository.sync(mono)                                   // reconciles with the same operation id
        assertEquals(2L, server.intentGen)                                // not applied a second time
        assertNull(DeviceLinkRepository.loadPending()); assertEquals(Intent.KEEP_ON, DeviceLinkRepository.sharedIntent(mono))
    }

    @Test fun aLinkedPhoneThatLosesTheServerDoesNotActAlone() {
        DeviceLinkRepository.sync(mono); server.down = true; mono += 100_000; DeviceLinkRepository.sync(mono)
        assertTrue(DeviceLinkRepository.configured); assertNull(DeviceLinkRepository.sharedIntent(mono)); assertFalse(DeviceLinkRepository.automationAllowed(mono))
        assertNull("a linked phone that lost the server gets no command session", DeviceLinkRepository.commandSession("e".repeat(32)))
    }

    @Test fun unenrolledPhoneIsNeverAController() {
        DeviceLinkRepository.unlink(); DeviceLinkRepository.sync(mono)
        assertEquals(DeviceRole.UNLINKED, role()); assertFalse(DeviceLinkRepository.automationAllowed(mono)); assertNull(DeviceLinkRepository.sharedIntent(mono))
    }

    @Test fun manualInverterWritesNeedTheControllerAndTheCommandLease() {
        DeviceLinkRepository.sync(mono)
        val session = DeviceLinkRepository.commandSession("e".repeat(32))!!
        assertNull(DeviceLinkRepository.beginCommand(session, "c1", "ac_charging_current", "20", "30"))
        assertNotNull("a second phone-side change while one is open", DeviceLinkRepository.beginCommand(session, "c2", "other", "1", "2"))
        DeviceLinkRepository.finishCommand(session, "c1", "CONFIRMED"); assertEquals(listOf("CONFIRMED"), server.finished)
        server.controller = "phone-other"; server.generation++
        assertNotNull(DeviceLinkRepository.beginCommand(session, "c3", "ac_charging_current", "30", "20"))
        assertNull("nothing was opened", server.openCommand)
        // CP1-02: the old session's result is never published under the new authority.
        DeviceLinkRepository.finishCommand(session, "c3", "UNCONFIRMED"); assertEquals(listOf("CONFIRMED"), server.finished)
    }
}
