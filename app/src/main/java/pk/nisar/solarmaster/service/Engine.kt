package pk.nisar.solarmaster.service

import android.content.Context
import android.content.Intent
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.AlertEngine
import pk.nisar.solarmaster.core.MeterEngine
import pk.nisar.solarmaster.data.SolarApi
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.data.Store
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/** The shared "brain": fetches data, keeps the latest state, and runs all checks. */
object Engine {
    val status = MutableStateFlow<Status?>(null)
    val error = MutableStateFlow<String?>(null)
    @Volatile var serviceRunning = false
    private val mutex = Mutex()
    private val statusMutex = Mutex()
    @Volatile private var lastPoll = 0L
    @Volatile private var lastSlow = 0L   // slow housekeeping runs at most every 30 s, whatever the check interval (audit NEW-04)

    /** One check at a time. A second caller that arrives within 80 % of the check interval (at most 20 s) gets the result just fetched. */
    suspend fun pollStatus(ctx: Context): Status? = withContext(Dispatchers.IO) {
        statusMutex.withLock {
            val cached = status.value
            val now = System.currentTimeMillis()
            if (now - lastPoll in 0..minOf(19_999L, Store.pollSec * 800L)) return@withLock cached   // follows the owner's check interval (5 s allowed)
            lastPoll = now
            val slowDue = now - lastSlow !in 0..29_999L; if (slowDue) lastSlow = now
            // Leave room for a manual command (four requests) so the display never takes the last permits (audit NEW-03).
            if (!pk.nisar.solarmaster.data.SolarApi.hasBudget(5)) return@withLock cached
            // Observe the LAN breaker independently of vendor cloud availability.
            val master = pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous()
            val membership = pk.nisar.solarmaster.data.DeviceLinkRepository.member
            val recoverySession = pk.nisar.solarmaster.data.DeviceLinkRepository.liveSession()
            val recoveryGeneration = pk.nisar.solarmaster.data.DeviceLinkRepository.state.value.status?.generation
            if (master) try { TuyaMonitor.poll(ctx) } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.TUYA, "tuya.poll", e) }
            val loadGeneration = Store.loadGeneration()
            var localObservation:Status?=null
            val s = when {
                // Linked to the owner's server: the server collects from the inverter service; this phone only reads from the server.
                // The linked phone gets the same follow-up work as before (warnings, history, learning) from the server's reading.
                membership -> pollServer(ctx)?.also { localObservation=it }
                master && Store.apiKey.isNotEmpty() -> pollOnce(ctx)?.also {
                    localObservation=it
                    try { pk.nisar.solarmaster.data.SharedSync.pushTelemetry(it) } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.SYNC, "sync.telemetry", e) }
                }
                // A member that is not the confirmed master shows the master's reading, whatever keys it still holds. It makes no vendor
                // request and runs no calculations of its own.
                pk.nisar.solarmaster.data.DeviceLinkRepository.member -> if (master) null else pollShared(ctx)
                else -> null
            }
            fun recoveryCurrent()=master && pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous() &&
                membership==pk.nisar.solarmaster.data.DeviceLinkRepository.member && loadGeneration==Store.loadGeneration() &&
                (!membership || (recoverySession?.current?.invoke()==true && recoveryGeneration!=null &&
                    recoveryGeneration==pk.nisar.solarmaster.data.DeviceLinkRepository.state.value.status?.generation))
            pk.nisar.solarmaster.data.BatteryRepository.noteRecoveryLive(localObservation.takeIf{recoveryCurrent()},loadGeneration)
            if (slowDue) pk.nisar.solarmaster.data.db.MeterRepository.refresh()
            // Equipment identity follows the equipment book (durable recovery of a recorded replacement, CP1-04).
            if (slowDue && pk.nisar.solarmaster.data.DeviceLinkRepository.mayDecide()) try { pk.nisar.solarmaster.data.db.EquipmentBookRepository.reconcileIdentity() } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.DB, "equipment.reconcile", e) }
            // Owner confirmations that arrived before this phone knew the identity are applied once it does (CP1-04).
            if (slowDue) try { pk.nisar.solarmaster.data.HistoryConfirmations.applyPending() } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.DB, "history.confirmations", e) }
            if (pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous()) try { pk.nisar.solarmaster.core.Diag.timed(pk.nisar.solarmaster.core.DiagCat.DB, "battery.refresh", 2000) { pk.nisar.solarmaster.data.BatteryRepository.refresh() } } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.DB, "battery.refresh", e) }
            if (pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous()) try { pk.nisar.solarmaster.core.Diag.timed(pk.nisar.solarmaster.core.DiagCat.DB, "load.refresh", 2000) { pk.nisar.solarmaster.data.LoadRepository.refresh(s, loadGeneration) } } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.DB, "load.refresh", e) }
            try { pk.nisar.solarmaster.data.ChargeRecoveryRepository.observe(localObservation.takeIf{recoveryCurrent()},loadGeneration) } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.DECISION, "recovery.observe", e) }
            if (pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous()) try { pk.nisar.solarmaster.core.Diag.timed(pk.nisar.solarmaster.core.DiagCat.DECISION, "decision.evaluate", 2000) { SimController.evaluate() } } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.DECISION, "decision.evaluate", e) }
            s
        }
    }

    /** One cheap request to the owner's own server. No inverter-service request, no inverter key. */
    private fun pollServer(ctx: Context): Status? {
        val r = pk.nisar.solarmaster.data.DeviceLinkRepository.linkOrNull()?.serverStatus()
        val d = r?.value
        if (d == null) {
            error.value = if (r != null && r.unreachable) "Your server is not reachable." else "Waiting for a reading from your server."
            // A server that cannot be reached is a warning of its own (raised only after it stays unreachable for a while).
            if (!pk.nisar.solarmaster.ui.Demo.on && Store.ready) try { AlertEngine.serverReachable(ctx, false) } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.APP, "alerts.server", e) }
            return null
        }
        val s = try { SolarApi.parseStatus(d) } catch (e: Exception) { error.value = e.message ?: "Unreadable reading"; return null }
        status.value = s; error.value = null
        try { StatusWidget.refresh(ctx, s) } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.APP, "widget.refresh", e) }
        afterServerReading(ctx, s)
        return s
    }

    /**
     * What used to run only inside [pollOnce] (the phone asking the inverter service itself) now also runs on a reading that came from the
     * owner's server, because a linked phone never calls [pollOnce]. Before this, a linked phone raised no warning, saved no history and
     * learned nothing.
     *
     * Decisions (one place, so nobody has to guess):
     *  - Warnings and this phone's own history run here, on every linked phone, from the server's reading.
     *  - Battery recovery learning gets the reading through [pollStatus] (localObservation) and is still gated by the master rules.
     *  - NOT run here: [pk.nisar.solarmaster.core.Automation.run] (it asks the inverter service for settings, and this phone makes no
     *    inverter-service request); the decision simulation [SimController] already runs in [pollStatus].
     *  - NOT pushed here: minute rows and controller telemetry. The server now writes its own minute history and runs its own AI
     *    (server/host-ai.js), so a phone upload for the same minutes would only double-count.
     */
    internal fun afterServerReading(ctx: Context, s: Status) {
        if (pk.nisar.solarmaster.ui.Demo.on || !Store.ready) return
        try { AlertEngine.serverReachable(ctx, true) } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.APP, "alerts.server", e) }
        try { AlertEngine.evaluate(ctx, s) } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.APP, "alerts.evaluate", e) }
        try { pk.nisar.solarmaster.core.Diag.timed(pk.nisar.solarmaster.core.DiagCat.DB, "history.saveLive", 2000) { pk.nisar.solarmaster.data.db.History.saveLive(s) } } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.DB, "history.saveLive", e) }
    }

    private fun pollShared(ctx: Context): Status? {
        val s = pk.nisar.solarmaster.data.SharedSync.pullLive()
        if (s == null) { status.value=null; error.value = "Waiting for a current verified reading from the master phone."; return null }
        status.value = s; error.value = null
        // Secondary phones read shared evidence, not locally generated electrical alerts.
        try { StatusWidget.refresh(ctx, s) } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.APP, "widget.refresh", e) }
        return s
    }

    private suspend fun pollOnce(ctx: Context): Status? {
        return try {
            val source=Store.loadGeneration()
            val wasMember=pk.nisar.solarmaster.data.DeviceLinkRepository.member
            val sharedCapture=runCatching{pk.nisar.solarmaster.data.DeviceLinkRepository.captureMinute()}.getOrNull()
            val s = SolarApi.status()
            if(!pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous() || source!=Store.loadGeneration() ||
                wasMember!=pk.nisar.solarmaster.data.DeviceLinkRepository.member){
                status.value=null;return null
            }
            // Persist newly observed shared evidence independently of live projection.
            try{sharedCapture?.invoke(s)}catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.SYNC, "sync.capture", e) }
            status.value = s
            error.value = null
            AlertEngine.evaluate(ctx, s)
            StatusWidget.refresh(ctx, s)
            try { pk.nisar.solarmaster.core.Diag.timed(pk.nisar.solarmaster.core.DiagCat.DECISION, "automation.run", 2000) { pk.nisar.solarmaster.core.Automation.run(ctx, s) } } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.DECISION, "automation.run", e) }
            try { pk.nisar.solarmaster.core.Diag.timed(pk.nisar.solarmaster.core.DiagCat.DB, "history.saveLive", 2000) { pk.nisar.solarmaster.data.db.History.saveLive(s) } } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.DB, "history.saveLive", e) }
            s
        } catch (e: Exception) {
            pk.nisar.solarmaster.core.Diag.warn(pk.nisar.solarmaster.core.DiagCat.INVERTER, "vendor.status", error = e)
            error.value = e.message ?: "Connection problem"
            null
        }
    }

    /** Daily usage (for the meters) and the fault report. Runs at most every 14 minutes unless forced. */
    suspend fun syncUsage(ctx: Context, force: Boolean = false) = withContext(Dispatchers.IO) {
        if (Store.apiKey.isEmpty() || !pk.nisar.solarmaster.data.DeviceLinkRepository.vendorAllowed()) return@withContext
        mutex.withLock {
            val now = System.currentTimeMillis()
            var did = false   // at most one kind of sync per round unless forced, so requests do not pile up in one minute
            try {
                if (force || now - Store.l("last_usage_sync", 0) > 14 * 60_000L) {
                    did = true
                    val today = LocalDate.now()
                    val needRange = Store.s("range_synced", "") != today.toString()
                    if (needRange) {
                        val from = minOf(MeterEngine.cycleStart(today), today.withDayOfMonth(1)).minusDays(1)
                        Store.putDays(SolarApi.usageRange(from, today))
                        Store.quiet("range_synced", today.toString())
                    }
                    // Just after midnight the provider may still send yesterday's totals as "today": wait until 00:20.
                    if (!java.time.LocalTime.now().isBefore(java.time.LocalTime.of(0, 20))) SolarApi.usageToday()?.let { Store.putDays(listOf(it)) }
                    Store.quiet("last_usage_sync", now)
                }
                if (force || (!did && now - Store.l("last_fault_sync", 0) > 30 * 60_000L)) {
                    did = true
                    AlertEngine.checkFaults(ctx, SolarApi.faults("this_month", true))
                    Store.quiet("last_fault_sync", now)
                }
                if (force || (!did && now - Store.l("last_settings_sync", 0) > 6 * 3600_000L)) {
                    // the "AC Input Range" setting decides where the inverter drops the grid
                    val r = SolarApi.settings().firstOrNull { it.key == "ac_input_range" }?.value ?: ""
                    if (r.isNotBlank()) Store.quiet("ac_appliance", r.contains("appliance", true))
                    Store.quiet("last_settings_sync", now)
                }
            } catch (e: Exception) {
                pk.nisar.solarmaster.core.Diag.warn(pk.nisar.solarmaster.core.DiagCat.INVERTER, "vendor.usage", error = e)
                error.value = e.message ?: "Connection problem"
            }
            try { pk.nisar.solarmaster.core.MeterNotices.check(ctx) } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.APP, "meter.notices", e) }
            Store.bump()
        }
    }

    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("solar_sync", ExistingPeriodicWorkPolicy.KEEP, req)
        val tune = PeriodicWorkRequestBuilder<TunerWorker>(6, TimeUnit.HOURS).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("solar_tuner", ExistingPeriodicWorkPolicy.KEEP, tune)
        val weather = PeriodicWorkRequestBuilder<WeatherWorker>(1, TimeUnit.HOURS)
            .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("solar_weather", ExistingPeriodicWorkPolicy.KEEP, weather)
        val maintenance = PeriodicWorkRequestBuilder<MaintenanceWorker>(2, TimeUnit.HOURS).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("solar_maintenance", ExistingPeriodicWorkPolicy.KEEP, maintenance)
        val ai = PeriodicWorkRequestBuilder<AiReportWorker>(12, TimeUnit.HOURS)
            .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("solar_ai_reports", ExistingPeriodicWorkPolicy.KEEP, ai)
        val learn = PeriodicWorkRequestBuilder<AiLearnWorker>(6, TimeUnit.HOURS)
            .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build()).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("solar_ai_learn", ExistingPeriodicWorkPolicy.KEEP, learn)
    }

    fun startService(ctx: Context) {
        if (!Store.liveEnabled || (Store.apiKey.isEmpty() && !TuyaMonitor.configured && !pk.nisar.solarmaster.data.DeviceLinkRepository.member)) return
        try { ctx.startForegroundService(Intent(ctx, MonitorService::class.java)) } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.APP, "service.start", e) }
    }

    fun stopService(ctx: Context) {
        try { ctx.stopService(Intent(ctx, MonitorService::class.java)) } catch (e: Exception) { }
    }
}
