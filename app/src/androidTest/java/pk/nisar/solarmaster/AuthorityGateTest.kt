package pk.nisar.solarmaster

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.*
import pk.nisar.solarmaster.service.Engine
import pk.nisar.solarmaster.service.TuyaMonitor
import java.io.IOException

/**
 * Audit ARCH-01 / ARCH-02 on the real Store and the real vendor clients: a phone that belongs to an installation but is not the freshly
 * confirmed master does no vendor work at all, even while it still holds old keys, and losing its credential never makes it standalone.
 */
class AuthorityGateTest {
    private class Server : Transport {
        var iAmController = false; var down = false
        override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
            if (down) throw IOException("down")
            if (deviceToken != "tok") return HttpReply(401, """{"reason":"bad_token"}""")
            return when (path) {
                "/api/device/status" -> HttpReply(200, """{"controllerId":"phone-test","generation":4,"state":"ok","heartbeatAgeMs":null,"controllerHealthy":true,
                    "intent":{"mode":"AUTO","gen":1,"by":null},"you":"${if (iAmController) "phone-test" else "phone-other"}","youAreController":$iAmController}""")
                "/api/device/heartbeat" -> HttpReply(200, """{"ok":true}""")
                "/api/device/authorize" -> HttpReply(200, """{"allowed":true}""")
                else -> HttpReply(404, "{}")
            }
        }
    }
    private val server = Server()
    private var mono = 5_000_000L
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun setUp() {
        Store.init(ctx)
        Store.set("server_url", "https://solar.example.com"); Store.set("device_token_origin", "https://solar.example.com"); Store.deviceToken = "tok"
        Store.set("install_member", "https://solar.example.com")
        Store.apiKey = "old-key-kept-on-a-secondary"
        DeviceLinkRepository.transportFactory = { server }
        DeviceLinkRepository.monoClock = { mono }
        DeviceLinkRepository.state.value = LinkState()
    }
    @After fun tearDown() {
        DeviceLinkRepository.unlink(); Store.set("server_url", ""); Store.set("install_member", ""); Store.apiKey = ""
        DeviceLinkRepository.transportFactory = { OkHttpTransport(it) }
        DeviceLinkRepository.monoClock = { android.os.SystemClock.elapsedRealtime() }
    }

    private fun vendorCalls() = SolarApi.recentCalls().size + SolarApi.requestsLastMinute

    @Test fun aSecondaryPhoneWithOldKeysDoesNoVendorWork() = runBlocking {
        server.iAmController = false; DeviceLinkRepository.sync(mono)
        assertEquals(DeviceRole.VIEWER, DeviceLinkRepository.state.value.role(mono))
        val before = vendorCalls(); val breaker = TuyaMonitor.state.value; val weather = WeatherRepository.state.value
        for (call in listOf<() -> Unit>({ SolarApi.status() }, { SolarApi.settings() }, { SolarApi.usageToday() }, { SolarApi.faults("this_month", false) }, { SolarApi.chart(60) })) {
            val e = try { call(); null } catch (e: ApiException) { e }
            assertNotNull("the vendor client must refuse", e); assertEquals(-4, e!!.code)
        }
        TuyaMonitor.poll(ctx, force = true); assertSame(breaker, TuyaMonitor.state.value)
        assertNull(TuyaMonitor.findAgain())
        assertSame(weather, WeatherRepository.refresh(force = true))
        Engine.syncUsage(ctx, force = true); Engine.pollStatus(ctx)
        assertEquals("not one vendor request was attempted", before, vendorCalls())
        assertFalse(DeviceLinkRepository.mayRunAutonomous(mono))
    }

    @Test fun losingTheCredentialOrTheOriginNeverTurnsAMemberIntoAStandaloneController() {
        server.iAmController = true; DeviceLinkRepository.sync(mono); assertTrue(DeviceLinkRepository.mayRunAutonomous(mono))
        Store.deviceToken = ""                                                           // keystore loss / failed decryption
        DeviceLinkRepository.state.value = LinkState()
        assertFalse(DeviceLinkRepository.configured); assertTrue(DeviceLinkRepository.member)
        assertFalse(DeviceLinkRepository.mayRunAutonomous(mono)); assertFalse(DeviceLinkRepository.vendorAllowed())
        assertEquals(-4, try { SolarApi.status(); 0 } catch (e: ApiException) { e.code })
        Store.deviceToken = "tok"; Store.set("device_token_origin", "https://elsewhere.example.com")   // wrong origin
        assertFalse(DeviceLinkRepository.configured); assertFalse(DeviceLinkRepository.mayRunAutonomous(mono))
        DeviceLinkRepository.unlink()                                                   // an explicit disconnect keeps the lock
        assertTrue(DeviceLinkRepository.member); assertFalse(DeviceLinkRepository.mayRunAutonomous(mono))
        assertNotNull("a manual inverter write is refused without a credential", DeviceLinkRepository.beginCommand("c1", "k", "a", "b"))
    }

    @Test fun onlyAnExplicitStandaloneChoiceEndsMembershipAndNeverWhileThePhoneIsTheMaster() {
        server.iAmController = true; DeviceLinkRepository.sync(mono)
        assertNotNull(DeviceLinkRepository.useStandalone(mono)); assertTrue(DeviceLinkRepository.member)
        server.iAmController = false; mono += 1_000; DeviceLinkRepository.sync(mono)
        assertNull(DeviceLinkRepository.useStandalone(mono))
        assertFalse(DeviceLinkRepository.member); assertTrue(DeviceLinkRepository.mayRunAutonomous(mono))
    }

    @Test fun theMasterMayWorkOnlyWhileTheServerKeepsConfirmingIt() {
        server.iAmController = true; DeviceLinkRepository.sync(mono)
        assertTrue(DeviceLinkRepository.vendorAllowed())
        mono += 100_000; assertFalse("no confirmation for more than 90 s: the vendor gate closes", DeviceLinkRepository.vendorAllowed())
        server.down = true; mono += 1_000; DeviceLinkRepository.sync(mono); assertFalse(DeviceLinkRepository.vendorAllowed())
    }
}
