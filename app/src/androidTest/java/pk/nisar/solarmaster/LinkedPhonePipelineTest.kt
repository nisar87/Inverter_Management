package pk.nisar.solarmaster

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.*
import pk.nisar.solarmaster.data.db.History
import pk.nisar.solarmaster.service.Engine
import java.io.IOException
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The path that used to be dead: a phone linked to the owner's server reads its numbers from the server only. It must still
 * raise warnings, save its own history, feed battery learning, and never ask the inverter service itself.
 * Real Store, real Engine, real alert rules. Only the network is replaced by a small fake server.
 */
class LinkedPhonePipelineTest {
    private class Server : Transport {
        var down = false
        var loadW = 1200
        val paths = ArrayList<String>()
        private fun reading(): String {
            val stamp = ZonedDateTime.now(ZoneId.of("Asia/Karachi")).format(DateTimeFormatter.ofPattern("HH:mm d-MMM-yy", Locale.ENGLISH))
            return """{"status":{"data":{"AC_Volt":"239.5 V","AC_Freq":"49.9 HZ","AC_Watt":"0 W","AC_Amp":"0 A","Output_Volt":"239.5 V","Output_Freq":"49.9 HZ",
              "PV_Volt":"119.0 V","PV_Watt":"900 W","PV_Amp":"7.5 A","PV_Efi":"95 %","Output_Load_W":"$loadW W","Output_Load_VA":"${loadW + 40} VA",
              "Output_Load_P":"${loadW / 32} %","Output_Load_A":"5.0 A","Batt_Volt":"25.6 V","Batt_Status":"80 %","Batt_Charge_A":"10 A","Batt_Charge_W":"256 W",
              "Batt_Discharge_A":"0 A","Batt_Discharge_W":"0 W","In_Mode":"Line Mode","Inv_Temp":"27 C, 25 C","Inv_Fan":"30 %","Dev_Error":"No Error",
              "Last_Update":"Update: $stamp"}}}"""
        }
        override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
            paths += path
            if (down) throw IOException("down")
            if (deviceToken != "tok") return HttpReply(401, """{"reason":"bad_token"}""")
            return when (path) {
                "/api/device/status" -> HttpReply(200, """{"controllerId":"phone-test","generation":4,"state":"active","heartbeatAgeMs":null,"controllerHealthy":true,
                    "intent":{"mode":"AUTO","gen":1,"by":null},"you":"phone-test","youAreController":true}""")
                "/api/device/heartbeat" -> HttpReply(200, """{"ok":true}""")
                "/api/device/work-lease" -> HttpReply(200, """{"ok":true,"generation":4,"you":"phone-test","validMs":15000,"vendorWaitMs":0}""")
                "/api/device/authorize" -> HttpReply(200, """{"allowed":true}""")
                "/api/device/vendor/status" -> HttpReply(200, reading())
                else -> HttpReply(404, "{}")
            }
        }
    }

    private val server = Server()
    private var mono = 7_000_000L
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun vendorCalls() = SolarApi.recentCalls().size + SolarApi.requestsLastMinute

    @Before fun setUp() {
        DeviceLinkRepository.stopLoop()
        Store.init(ctx); History.init(ctx)
        Store.set("server_url", "https://solar.example.com"); Store.set("device_token_origin", "https://solar.example.com"); Store.deviceToken = "tok"
        Store.set("install_member", "https://solar.example.com")
        Store.forgetProvisionedCredentials()
        Store.apiKey = ""; Store.tuyaId = ""; Store.tuyaKey = ""
        for (id in listOf("overload", "server")) { Store.quiet("act_$id", false); Store.quiet("since_$id", 0L); Store.quiet("told_$id", 0L) }
        DeviceLinkRepository.transportFactory = { server }
        DeviceLinkRepository.monoClock = { mono }
        DeviceLinkRepository.state.value = LinkState()
        DeviceLinkRepository.sync(mono)
    }

    @After fun tearDown() {
        DeviceLinkRepository.unlink(); Store.set("server_url", ""); Store.set("install_member", ""); Store.apiKey = ""
        DeviceLinkRepository.transportFactory = { OkHttpTransport(it) }
        DeviceLinkRepository.monoClock = { android.os.SystemClock.elapsedRealtime() }
    }

    @Test fun aLinkedPhoneRaisesWarningsSavesHistoryLearnsAndNeverAsksTheVendor() = runBlocking<Unit> {
        Thread.sleep(5_000)                                     // Engine answers from cache inside its check interval; wait it out
        server.loadW = 3600                                     // above the load warning level
        val vendorBefore = vendorCalls()
        val s = Engine.pollStatus(ctx)
        assertNotNull("the reading from the server was used", s)
        assertTrue("the load warning was raised from the server's reading", Store.b("act_overload", false))
        val last = History.telemetrySpan()?.second
        assertNotNull("this phone saved its own history row", last)
        assertTrue("the row is from now", System.currentTimeMillis() / 60_000L - last!! in 0..3)
        assertEquals("the phone made no inverter-service request", vendorBefore, vendorCalls())
        assertTrue("every request went to the owner's server", server.paths.all { it.startsWith("/api/device/") })
        assertTrue("no minute rows or controller telemetry are pushed (the server records its own)",
            server.paths.none { it.contains("history/batch") || it.contains("shared/telemetry") })
        // Battery recovery learning gets the real reading (only when the controller conditions hold, as in real use).
        assumeTrue("controller conditions not met in this run", ProductAnalysis.allowed())
        assertTrue("battery learning received the reading", BatteryRepository.hasLiveRecoveryReference())
    }

    @Test fun aServerThatStaysUnreachableRaisesAWarningAndClearsWhenItIsBack() {
        // Unreachable for less than ten minutes: no warning yet.
        AlertEngine.serverReachable(ctx, false)
        assertFalse(Store.b("act_server", false))
        // Unreachable for more than ten minutes: the warning is raised.
        Store.quiet("since_server", System.currentTimeMillis() - 11 * 60_000L)
        AlertEngine.serverReachable(ctx, false)
        assertTrue(Store.b("act_server", false))
        // The server answers again: cleared.
        AlertEngine.serverReachable(ctx, true)
        assertFalse(Store.b("act_server", false))
    }
}
