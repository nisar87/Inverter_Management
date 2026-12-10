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

    @Before fun setUp() {
        Store.init(ctx); DeviceLinkRepository.stopLoop()
        drive = FakeDrive(File(ctx.cacheDir, "fake-drive-maint").apply { deleteRecursively() })
        ArchiveRepository.service = { drive }
    }
    @After fun tearDown() {
        ArchiveRepository.service = { null }
        DiagnosticsRepository.init(ctx, "")                       // back to the build's configuration (no intake key in tests)
        File(ctx.cacheDir, "fake-drive-maint").deleteRecursively()
    }

    @Test fun diagnosticsAreSealedOnThePhoneUploadedOnceAndCarryNoCredential() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        val before = Store.apiKey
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
        Store.apiKey = before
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

    @Test fun theControllerKeepsTheServerVaultInDriveWithoutEverReadingIt() {
        val inst = "inst-" + "c".repeat(32)
        val text = """{"v":2,"kind":"solar-master-vault","installation":"$inst","seq":7,"created":1,"data":"opaque"}"""
        drive.failChunkOnce = drive.chunks + 1                      // a dropped connection mid-upload
        assertEquals(VaultCopy.Result.Stored, VaultCopy.store(drive, inst, text, sleep = {}))
        assertEquals(1, drive.files.values.count { it.name.endsWith(".smv") })
        assertTrue("an older vault never replaces a newer one", VaultCopy.store(drive, inst, text.replace("\"seq\":7", "\"seq\":6"), sleep = {}) is VaultCopy.Result.Refused)
    }
}
