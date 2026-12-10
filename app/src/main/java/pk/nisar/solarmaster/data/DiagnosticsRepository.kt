package pk.nisar.solarmaster.data

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.json.JSONArray
import pk.nisar.solarmaster.core.AsyncDiagSink
import pk.nisar.solarmaster.core.Diag
import pk.nisar.solarmaster.core.DiagCat
import pk.nisar.solarmaster.core.DiagRedact
import pk.nisar.solarmaster.core.DiagSeal
import pk.nisar.solarmaster.core.DiagSpool
import pk.nisar.solarmaster.core.DiagUploader
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * M01/M02 on the phone: starts structured diagnostics, catches crashes, notices a crash loop after an update, and sends sealed
 * batches to the owner's Drive every 30 minutes (and soon after a critical event).
 *
 * Uploads happen only when ALL of these hold: the owner authorised Google Drive for archives (no separate sign-in), the build
 * carries the maintenance intake's public key, and "Send diagnostic reports" is on (default on; Settings ▸ Backup). Without them
 * diagnostics stay on the phone in a bounded spool (4 MiB). The batches go to their own Drive folder, "SolarMaster-diagnostics",
 * never into the archive folder, and are sealed with a key unrelated to the archive and the credential vault.
 */
object DiagnosticsRepository {
    private lateinit var dir: File
    private lateinit var spool: DiagSpool
    private lateinit var uploader: DiagUploader
    private var publicKeyText: String = ""
    /** No Context is kept (only the WorkManager handle), so nothing can leak an Activity. */
    @Volatile private var work: WorkManager? = null
    @Volatile private var appContext: java.lang.ref.WeakReference<Context>? = null
    /** The phone's diagnostic signing key (Android Keystore), created on first use. */
    private val signer by lazy { DiagDeviceKey.signer() }
    const val CRASH_LOOP_COUNT = 3
    const val CRASH_LOOP_WINDOW_MS = 15 * 60_000L

    val ready get() = work != null
    fun configured() = DiagSeal.publicKey(publicKeyText) != null
    var enabled: Boolean
        get() = Store.b("diag_upload", true)
        set(v) { Store.set("diag_upload", v) }

    fun diagId(): String = Store.s("diag_id", "").ifEmpty { Diag.hex(8).also { Store.quiet("diag_id", it) } }

    fun init(ctx: Context, publicKey: String) {
        publicKeyText = publicKey
        dir = File(ctx.filesDir, "diag").apply { mkdirs() }
        // Segments of the first diagnostics version lay directly in spool/; they are taken into the new routine part once.
        File(dir, "spool").listFiles { f -> f.isFile && f.name.startsWith("seg-") }?.forEach { f -> File(dir, "spool/routine").mkdirs(); f.renameTo(File(dir, "spool/routine/${f.name}")) }
        spool = DiagSpool(File(dir, "spool"))
        uploader = DiagUploader(dir, spool, { DiagSeal.publicKey(publicKeyText) }, ::diagId, { signer })
        work = runCatching { WorkManager.getInstance(ctx.applicationContext) }.getOrNull()
        val build = Updater.installedBuild(ctx)
        Diag.version = "1.0.$build"; Diag.build = build
        Diag.sink = AsyncDiagSink(spool)
        PerfMonitor.start(ctx)
        appContext = ctx.applicationContext.let { java.lang.ref.WeakReference(it) }
        Diag.onCritical = { requestNow() }
        registerSecrets()
        installCrashHandler()
        val previous = Store.i("diag_last_build", 0)
        if (previous != build) { Store.quiet("diag_last_build", build); Store.quiet("diag_prev_build", previous); if (previous != 0) Diag.info(DiagCat.UPDATE, "installed", ctx = mapOf("from" to previous, "to" to build)) }
        checkCrashLoop(build)
        Diag.info(DiagCat.APP, "start", ctx = mapOf("sdk" to android.os.Build.VERSION.SDK_INT, "uploads" to (enabled && configured())))
    }

    /** Every credential the app holds is masked wherever it would appear in a diagnostic line. */
    fun registerSecrets() = runCatching { listOf(Store.apiKey, Store.tuyaKey, Store.tuyaId, Store.ghToken, Store.deviceToken).forEach(DiagRedact::register) }

    internal val crashFile get() = File(dir, "crashes.json")
    internal fun crashes(): List<Pair<Long, Int>> = runCatching { JSONArray(crashFile.readText()).let { a -> (0 until a.length()).map { a.getJSONArray(it).let { p -> p.getLong(0) to p.getInt(1) } } } }.getOrDefault(emptyList())

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is Handler) return
        Thread.setDefaultUncaughtExceptionHandler(Handler(previous))
    }

    private class Handler(val next: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            try {
                // Written and synced before the process dies; uploaded on the next start.
                Diag.critical(DiagCat.CRASH, "uncaught", ctx = mapOf("thread" to (if (t.name == "main") "main" else "background")), error = e)
                val now = System.currentTimeMillis()
                val list = (DiagnosticsRepository.crashes() + (now to Diag.build)).filter { now - it.first < 24 * 3600_000L }.takeLast(20)
                DiagnosticsRepository.crashFile.writeText(JSONArray(list.map { JSONArray().put(it.first).put(it.second) }).toString())
            } catch (_: Throwable) { }
            next?.uncaughtException(t, e)
        }
    }

    /** Three crashes of this build within 15 minutes: a critical report at once, and the updater looks for a fix every hour. */
    private fun checkCrashLoop(build: Int) {
        val now = System.currentTimeMillis()
        val recent = crashes().filter { it.second == build && now - it.first < CRASH_LOOP_WINDOW_MS }
        if (recent.size >= CRASH_LOOP_COUNT && Store.i("diag_crash_loop_build", 0) != build) {
            Store.quiet("diag_crash_loop_build", build)
            Diag.critical(DiagCat.APP, "crash-loop", ctx = mapOf("count" to recent.size, "build" to build, "previousBuild" to Store.i("diag_prev_build", 0)))
        }
    }
    fun crashLooping(build: Int) = Store.i("diag_crash_loop_build", 0) == build

    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<DiagWorker>(30, TimeUnit.MINUTES).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("solar_diagnostics", ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /** After a critical event: one expedited run, at most every 10 minutes (more events join the next batch). */
    fun requestNow() {
        runCatching { Store.quiet("diag_critical_pending", true) }
        val w = work ?: return
        val now = System.currentTimeMillis()
        if (now - Store.l("diag_now_at", 0) < 10 * 60_000L) return
        Store.quiet("diag_now_at", now)
        runCatching {
            val req = OneTimeWorkRequestBuilder<DiagWorker>().setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()).build()
            w.enqueueUniqueWork("diag_now", ExistingWorkPolicy.KEEP, req)
        }
    }

    data class Status(val enabled: Boolean, val configured: Boolean, val driveReady: Boolean, val pendingBatches: Int, val spoolBytes: Long, val lastUpload: Long, val lastError: String?)
    fun status(): Status = Status(enabled, configured(), ArchiveRepository.service() != null, if (ready) uploader.pending().size else 0,
        if (ready) spool.size() else 0, Store.l("diag_uploaded_at", 0), Store.s("diag_error", "").ifEmpty { null })

    /** One run: seal what is spooled, upload what waits, apply Drive retention once a day. */
    @Synchronized fun runOnce(now: Long = System.currentTimeMillis()): DiagUploader.Report = Diag.correlate("diag") {
        if (!ready) return@correlate DiagUploader.Report(error = "not-started")
        registerSecrets()
        if (!enabled || !configured()) return@correlate DiagUploader.Report(error = if (!enabled) "off" else "no-intake-key")
        appContext?.get()?.let { c -> runCatching { PerfMonitor.sample(c, now) } }
        Diag.flush()
        val critical = Store.b("diag_critical_pending", false)
        val sealed = runCatching { uploader.seal(now, critical, Diag.version, Diag.build) }.onFailure { Diag.caught(DiagCat.APP, "diag.seal", it) }.getOrNull()
        if (sealed != null) Store.quiet("diag_critical_pending", false)
        if (pk.nisar.solarmaster.ui.Demo.on) return@correlate DiagUploader.Report(sealed = sealed != null, pending = uploader.pending().size)
        val svc = ArchiveRepository.service() ?: return@correlate DiagUploader.Report(sealed = sealed != null, pending = uploader.pending().size, error = "drive-not-authorised")
        val r = uploader.upload(svc)
        if (r.error == null) { Store.quiet("diag_uploaded_at", now); Store.quiet("diag_error", "") } else Store.quiet("diag_error", r.error)
        var deleted = 0
        val day = now / 86_400_000L
        if (r.error == null && Store.l("diag_retention_day", -1) != day) { Store.quiet("diag_retention_day", day); deleted = uploader.retention(svc, now) }
        r.copy(sealed = sealed != null, deleted = deleted)
    }
}

class DiagWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        Store.init(applicationContext)
        runCatching { DiagnosticsRepository.runOnce() }
        Result.success()
    }
}
