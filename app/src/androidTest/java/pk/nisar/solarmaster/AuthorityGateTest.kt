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
        var iAmController = false; var down = false; var heartbeatOk = true; var leaseOk = true; var waitMs=0L
        var generation=4L
        var onLease:(()->Unit)?=null
        var onCredentials:(()->Unit)?=null
        var credentialReply=HttpReply(404,"{}")
        override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
            if (down) throw IOException("down")
            if (deviceToken != "tok") return HttpReply(401, """{"reason":"bad_token"}""")
            return when (path) {
                "/api/device/status" -> HttpReply(200, """{"controllerId":"phone-test","generation":$generation,"state":"active","heartbeatAgeMs":null,"controllerHealthy":true,
                    "intent":{"mode":"AUTO","gen":1,"by":null},"you":"${if (iAmController) "phone-test" else "phone-other"}","youAreController":$iAmController}""")
                "/api/device/heartbeat" -> HttpReply(if(heartbeatOk)200 else 409, """{"ok":$heartbeatOk}""")
                "/api/device/work-lease" -> {
                    onLease?.invoke()
                    if(leaseOk && iAmController)HttpReply(200,"""{"ok":true,"generation":$generation,"you":"phone-test","validMs":15000,"vendorWaitMs":$waitMs}""")
                    else HttpReply(409,"""{"ok":false,"reason":"not_controller"}""")
                }
                "/api/device/authorize" -> HttpReply(200, """{"allowed":true}""")
                "/api/device/vendor/credentials" -> {onCredentials?.invoke();credentialReply}
                else -> HttpReply(404, "{}")
            }
        }
    }
    private val server = Server()
    private var mono = 5_000_000L
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun setUp() {
        DeviceLinkRepository.stopLoop()   // CP1-08: no production loop may tick through the injected transport and clock
        Store.init(ctx)
        Store.set("server_url", "https://solar.example.com"); Store.set("device_token_origin", "https://solar.example.com"); Store.deviceToken = "tok"
        Store.set("install_member", "https://solar.example.com")
        Store.forgetProvisionedCredentials()
        Store.tuyaId="";Store.tuyaKey=""
        Store.apiKey = "old-key-kept-on-a-secondary"
        DeviceLinkRepository.transportFactory = { server }
        DeviceLinkRepository.monoClock = { mono }
        DeviceLinkRepository.state.value = LinkState()
    }
    @After fun tearDown() {
        DeviceLinkRepository.unlink(); Store.set("server_url", ""); Store.set("install_member", ""); Store.apiKey = ""
        Store.tuyaId="";Store.tuyaKey=""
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
        assertNull("a manual inverter write gets no command session without a credential", DeviceLinkRepository.commandSession(null))
    }

    @Test fun formerMembersCannotEscapeThroughStandaloneEvenWithFreshViewerStatus() {
        server.iAmController = true; DeviceLinkRepository.sync(mono)
        assertNotNull(DeviceLinkRepository.useStandalone(mono)); assertTrue(DeviceLinkRepository.member)
        server.iAmController = false; mono += 1_000; DeviceLinkRepository.sync(mono)
        assertNotNull(DeviceLinkRepository.useStandalone(mono))
        mono += 100_000; assertNotNull(DeviceLinkRepository.useStandalone(mono))
        DeviceLinkRepository.unlink(); assertNotNull(DeviceLinkRepository.useStandalone(mono))
        assertTrue(DeviceLinkRepository.member); assertFalse(DeviceLinkRepository.mayRunAutonomous(mono))
    }

    @Test fun theMasterMayWorkOnlyWhileTheServerKeepsConfirmingIt() {
        server.iAmController = true; DeviceLinkRepository.sync(mono)
        assertTrue(DeviceLinkRepository.vendorAllowed())
        mono += 15_000; assertFalse("work permission expires independently of UI role", DeviceLinkRepository.vendorAllowed())
        server.down = true; mono += 1_000; DeviceLinkRepository.sync(mono); assertFalse(DeviceLinkRepository.vendorAllowed())
    }

    /**
     * CP1-08 root cause, reproduced deterministically: one production-loop tick between the clock step and the assertion renews the lease.
     * The loops therefore stay stopped in these tests; this test performs the tick explicitly where the race used to put it.
     */
    @Test fun aLoopTickAfterTheClockStepRenewsTheLeaseWhichIsWhyLoopsAreStoppedInTests() {
        assertFalse(DeviceLinkRepository.looping)
        server.iAmController = true; DeviceLinkRepository.sync(mono)
        mono += 15_000
        DeviceLinkRepository.sync()                                   // exactly what the 10 s loop calls, using the injected clock
        assertTrue("an interleaved tick renews the work lease", DeviceLinkRepository.vendorAllowed())
    }

    /**
     * CP1-08, second mechanism, reproduced with latches (no sleeps): a sync withdraws the lease while it runs, so a scheduled worker's
     * sync overlapping a test's assertion read "not allowed". Background callers therefore go through [DeviceLinkRepository.backgroundSync],
     * which does nothing once the loops are stopped.
     */
    @Test fun anOverlappingSyncWithdrawsPermissionWhileItRunsAndBackgroundSyncsStayQuietInTests() {
        server.iAmController = true; DeviceLinkRepository.sync(mono); assertTrue(DeviceLinkRepository.vendorAllowed())
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        server.onLease = { entered.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        val other = Thread { DeviceLinkRepository.sync(mono) }; other.start()
        assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse("permission is withdrawn while another sync is in flight", DeviceLinkRepository.vendorAllowed())
        release.countDown(); other.join(10_000); server.onLease = null
        assertTrue(DeviceLinkRepository.vendorAllowed())
        assertTrue(DeviceLinkRepository.quiesced)
        server.iAmController = false
        DeviceLinkRepository.backgroundSync()
        assertTrue("a background caller changed nothing while quiesced", DeviceLinkRepository.vendorAllowed())
    }

    @Test fun failedHeartbeatOrLeaseImmediatelyWithdrawsPermission(){
        server.iAmController=true;DeviceLinkRepository.sync(mono);assertTrue(DeviceLinkRepository.vendorAllowed())
        server.heartbeatOk=false;mono+=1000;DeviceLinkRepository.sync(mono)
        assertFalse(DeviceLinkRepository.mayRunAutonomous(mono));assertFalse(DeviceLinkRepository.vendorAllowed())
        server.heartbeatOk=true;server.leaseOk=false;mono+=1000;DeviceLinkRepository.sync(mono)
        assertFalse(DeviceLinkRepository.vendorAllowed())
    }

    @Test fun waitingIsNotLocallyConvertedIntoVendorPermission(){
        server.iAmController=true;server.waitMs=1000;DeviceLinkRepository.sync(mono)
        assertTrue(DeviceLinkRepository.mayRunAutonomous(mono));assertFalse(DeviceLinkRepository.vendorAllowed())
        mono+=2000;assertFalse(DeviceLinkRepository.vendorAllowed())
        server.waitMs=0;DeviceLinkRepository.sync(mono);assertTrue(DeviceLinkRepository.vendorAllowed())
    }

    @Test fun lateLeaseResponseAndChangedCredentialCannotAuthorize(){
        server.iAmController=true;server.onLease={mono+=15000}
        DeviceLinkRepository.sync(mono);assertFalse(DeviceLinkRepository.vendorAllowed())
        server.onLease=null;DeviceLinkRepository.sync(mono);assertTrue(DeviceLinkRepository.vendorAllowed())
        Store.deviceToken="rotated"
        assertFalse(DeviceLinkRepository.mayRunAutonomous(mono));assertFalse(DeviceLinkRepository.vendorAllowed())
    }

    private fun offered(generation:Long=4,you:String="phone-test")=HttpReply(200,
        """{"ok":true,"generation":$generation,"you":"$you","inverterKey":"synthetic-inverter-key","tuya":{"id":"synthetic-breaker-id","key":"abcdefghijklmnop"}}""")

    @Test fun provisioningPreservesLocalInverterAndRemovesOnlyManagedBreakerOnRoleLoss(){
        server.iAmController=true;server.credentialReply=offered()
        DeviceLinkRepository.sync(mono)
        assertEquals("old-key-kept-on-a-secondary",Store.apiKey)
        assertEquals("synthetic-breaker-id",Store.tuyaId);assertEquals("abcdefghijklmnop",Store.tuyaKey)
        server.iAmController=false
        DeviceLinkRepository.sync(mono)
        assertEquals("old-key-kept-on-a-secondary",Store.apiKey)
        assertEquals("",Store.tuyaId);assertEquals("",Store.tuyaKey)
    }

    @Test fun inFlightLocalEditOrTokenChangeCannotApplyRemoteKeys(){
        Store.apiKey=""
        server.iAmController=true;server.credentialReply=offered()
        server.onCredentials={Store.apiKey="new-local-inverter-key"}
        DeviceLinkRepository.sync(mono)
        assertEquals("new-local-inverter-key",Store.apiKey);assertEquals("",Store.tuyaId)
        server.onCredentials={Store.deviceToken="changed-token"}
        DeviceLinkRepository.sync(mono)
        assertEquals("",Store.tuyaId);assertFalse(DeviceLinkRepository.vendorAllowed())
    }

    @Test fun wrongGenerationRecipientAndRemoteRoleLossRejectProvisioning(){
        Store.apiKey="";server.iAmController=true;server.credentialReply=offered(generation=5)
        DeviceLinkRepository.sync(mono);assertEquals("",Store.apiKey)
        server.credentialReply=offered(you="phone-other")
        DeviceLinkRepository.sync(mono);assertEquals("",Store.apiKey)
        server.credentialReply=offered();server.onCredentials={server.iAmController=false}
        DeviceLinkRepository.sync(mono);assertEquals("",Store.apiKey);assertEquals("",Store.tuyaId)
        assertFalse(DeviceLinkRepository.vendorAllowed())
    }

    @Test fun changedAuthorityScopeCannotUseOldServerSuppliedKeysWhenRefreshFails(){
        server.iAmController=true;server.credentialReply=offered()
        DeviceLinkRepository.sync(mono);assertEquals("synthetic-breaker-id",Store.tuyaId)
        server.generation=5;server.credentialReply=HttpReply(403,"{}")
        DeviceLinkRepository.sync(mono)
        assertEquals("",Store.tuyaId);assertEquals("",Store.tuyaKey)
        assertEquals("old-key-kept-on-a-secondary",Store.apiKey)
    }

    @Test fun manualPartialBreakerEditNeverAdoptsServerSuppliedOtherHalf(){
        server.iAmController=true;server.credentialReply=offered()
        DeviceLinkRepository.sync(mono);assertEquals("abcdefghijklmnop",Store.tuyaKey)
        Store.tuyaId="owner-entered-breaker-id"
        assertEquals("",Store.tuyaKey)
        DeviceLinkRepository.sync(mono)
        assertEquals("owner-entered-breaker-id",Store.tuyaId);assertEquals("",Store.tuyaKey)
        server.iAmController=false;DeviceLinkRepository.sync(mono)
        assertEquals("owner-entered-breaker-id",Store.tuyaId)
    }
}
