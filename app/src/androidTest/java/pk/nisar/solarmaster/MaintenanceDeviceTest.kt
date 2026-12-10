package pk.nisar.solarmaster

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.*
import java.io.File
import java.security.KeyPairGenerator
import java.util.Base64

/**
 * M08 on the device, through the production repositories (Android crypto provider, encrypted storage, WorkManager-free calls):
 * diagnostics sealed on the phone reach a fake Drive and open only with the intake key, with credentials masked; a crash loop is
 * noticed; a replacement phone gets its credentials back from the vault but no authority, no device credential and no approvals.
 */
class MaintenanceDeviceTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var drive: FakeDrive
    private val saved = HashMap<String, String>()

    @Before fun setUp() {
        Store.init(ctx); DeviceLinkRepository.stopLoop()
        saved["api"] = Store.apiKey; saved["tid"] = Store.tuyaId; saved["tkey"] = Store.tuyaKey
        drive = FakeDrive(File(ctx.cacheDir, "fake-drive-maint").apply { deleteRecursively() })
        ArchiveRepository.service = { drive }
        listOf("vault_data_key", "vault_wrap", "vault_sha").forEach { Store.secureSet(it, "") }
    }
    @After fun tearDown() {
        ArchiveRepository.service = { null }
        Store.apiKey = saved["api"]!!; Store.tuyaId = saved["tid"]!!; Store.tuyaKey = saved["tkey"]!!
        listOf("vault_data_key", "vault_wrap", "vault_sha").forEach { Store.secureSet(it, "") }
        DiagnosticsRepository.init(ctx, "")                       // back to the build's configuration (no intake key in tests)
        File(ctx.cacheDir, "fake-drive-maint").deleteRecursively()
    }

    @Test fun diagnosticsAreSealedOnThePhoneUploadedOnceAndCarryNoCredential() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        Store.apiKey = "device-test-inverter-key-31337"
        DiagnosticsRepository.init(ctx, Base64.getEncoder().encodeToString(pair.public.encoded))
        DiagnosticsRepository.enabled = true
        Diag.error(DiagCat.INVERTER, "vendor.status", "request with ${Store.apiKey} failed", error = java.io.IOException("reset by ${Store.apiKey}"))
        val r = DiagnosticsRepository.runOnce()
        assertNull(r.error); assertTrue(r.sealed); assertEquals(0, r.pending)
        val batches = drive.files.values.filter { !it.folder && it.name.endsWith(".smd") }
        assertEquals(1, batches.size)
        val (_, text) = DiagSeal.open(batches[0].bytes(), pair.private)!!
        assertTrue(text.contains("vendor.status"))
        assertFalse("credentials never leave the phone in diagnostics", text.contains("device-test-inverter-key-31337"))
        // A second run never re-sends a batch; turning reports off stops uploads.
        DiagnosticsRepository.runOnce()
        assertEquals("a batch is never sent twice", 1, drive.files.values.count { it.name == batches[0].name })
        DiagnosticsRepository.enabled = false
        assertEquals("off", DiagnosticsRepository.runOnce().error)
        DiagnosticsRepository.enabled = true
    }

    @Test fun aCrashLoopAfterAnUpdateIsReportedAtOnce() {
        val build = Updater.installedBuild(ctx)
        Store.quiet("diag_crash_loop_build", 0)
        val now = System.currentTimeMillis()
        File(ctx.filesDir, "diag").mkdirs()
        File(ctx.filesDir, "diag/crashes.json").writeText("[[${now - 60_000},$build],[${now - 30_000},$build],[${now - 5_000},$build]]")
        DiagnosticsRepository.init(ctx, "")
        assertTrue(DiagnosticsRepository.crashLooping(build))
        File(ctx.filesDir, "diag/crashes.json").delete(); Store.quiet("diag_crash_loop_build", 0)
    }

    @Test fun aReplacementPhoneGetsCredentialsBackButNoAuthorityOrApprovals() {
        Store.apiKey = "vault-device-inverter-key-1"; Store.tuyaId = "vault-device-tuya-id"; Store.tuyaKey = "0123456789abcdef"
        val key = VaultRepository.setUp(drive, System.currentTimeMillis())
        assertTrue(VaultRepository.on)
        val vault = drive.files.values.single { it.name.endsWith(".smv") }
        assertFalse(String(vault.bytes()).contains("vault-device-inverter-key-1"))
        // The phone is lost: a new phone has none of it.
        Store.apiKey = ""; Store.tuyaId = ""; Store.tuyaKey = ""; listOf("vault_data_key", "vault_wrap", "vault_sha").forEach { Store.secureSet(it, "") }
        val tokenBefore = Store.deviceToken
        assertTrue(VaultRepository.restore(drive, ArchiveKeys.newRecoveryKey()).applied.isEmpty())
        assertEquals("", Store.apiKey)
        val r = VaultRepository.restore(drive, key.lowercase())
        assertEquals(listOf("inverter key", "breaker credentials"), r.applied)
        assertEquals("vault-device-inverter-key-1", Store.apiKey); assertEquals("0123456789abcdef", Store.tuyaKey)
        assertEquals("no device credential is restored", tokenBefore, Store.deviceToken)
        assertTrue(r.message.contains("not restored"))
        assertFalse("the restored phone is not the vault owner either", VaultRepository.on)
        // An existing credential is never overwritten.
        Store.apiKey = "owner-typed-key-on-new-phone"
        VaultRepository.restore(drive, key)
        assertEquals("owner-typed-key-on-new-phone", Store.apiKey)
    }

    @Test fun theVaultIsResealedOnlyWhenCredentialsChange() {
        Store.apiKey = "vault-device-inverter-key-2"; Store.tuyaId = ""; Store.tuyaKey = ""
        VaultRepository.setUp(drive, 1_000)
        assertFalse(VaultRepository.refreshIfChanged(drive, 2_000))
        Store.apiKey = "vault-device-inverter-key-3"
        assertTrue(VaultRepository.refreshIfChanged(drive, 3_000))
        assertEquals(2, drive.files.values.count { it.name.endsWith(".smv") })
    }
}
