package pk.nisar.solarmaster.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import pk.nisar.solarmaster.core.MeterEngine
import pk.nisar.solarmaster.core.Snooze
import pk.nisar.solarmaster.core.Notifier
import pk.nisar.solarmaster.data.Store

/** Fallback when live monitoring is off or was stopped by the system: checks about every 15 minutes. */
class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Store.init(applicationContext)
        try { pk.nisar.solarmaster.data.DeviceLinkRepository.backgroundSync() } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.SYNC, "sync.background", e) }
        if (!Engine.serviceRunning) {
            Engine.pollStatus(applicationContext)
            Engine.syncUsage(applicationContext)
            Engine.startService(applicationContext)
        }
        return Result.success()
    }
}

/** Runs once a day. The tuner uses this scheduled job, not the live loop, so it works after the phone has slept. */
class TunerWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Store.init(applicationContext)
        try { pk.nisar.solarmaster.data.DeviceLinkRepository.backgroundSync() } catch (e: Exception) { }
        if (!pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous()) return Result.success()
        try { pk.nisar.solarmaster.core.TunerRun.daily(applicationContext) } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.DECISION, "tuner.daily", e) }
        return Result.success()
    }
}

/** Independent of API credentials, live monitoring and internet connectivity. */
class MaintenanceWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (pk.nisar.solarmaster.ui.Demo.on) return@withContext Result.success()
        Store.init(applicationContext)
        // Only the eligible master or genuine standalone phone issues autonomous reminders/reports.
        if (pk.nisar.solarmaster.data.DeviceLinkRepository.member) {
            try { pk.nisar.solarmaster.data.DeviceLinkRepository.backgroundSync() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
        }
        if (!pk.nisar.solarmaster.data.ProductAnalysis.allowed()) return@withContext Result.success()
        // Due inspections take precedence over optional energy report work.
        // Never let a report error change maintenance retry semantics.
        val delivered = try {
            pk.nisar.solarmaster.data.db.MaintenanceRepository.notifyDue(applicationContext)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
          catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.DB, "maintenance.notify", e); false }
        if (!delivered) return@withContext Result.retry()
        try {
            pk.nisar.solarmaster.data.LocalHealthReportRepository.runDue(applicationContext)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
          catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.APP, "health.report", e) }
        Result.success()
    }
}

class WeatherWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (!pk.nisar.solarmaster.ui.Demo.on) {
            Store.init(applicationContext)
            pk.nisar.solarmaster.data.WeatherRepository.refresh()
        }
        Result.success()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        // Only the system's own boot broadcasts; any other action delivered to this receiver is ignored.
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Store.init(ctx)
        Engine.schedule(ctx)
        Engine.startService(ctx)
    }
}

class ActionReceiver : BroadcastReceiver() {
    companion object {
        const val METER_CHANGED = "pk.nisar.solarmaster.METER_CHANGED"
        const val SNOOZE = "pk.nisar.solarmaster.SNOOZE"
        const val ACK = "pk.nisar.solarmaster.ACK"
    }
    override fun onReceive(ctx: Context, intent: Intent) {
        Store.init(ctx)
        if (intent.action == ACK) {
            val id = intent.getStringExtra("alertId") ?: return
            val pending = goAsync()
            Thread { try { pk.nisar.solarmaster.data.SharedAlerts.acknowledge(id) } finally { pending.finish() } }.start()
            return
        }
        if (intent.action == SNOOZE) {
            val rule = intent.getStringExtra("rule") ?: return
            Snooze.start(rule, 60)
            Notifier.cancel(ctx, intent.getIntExtra("nid", 0))
            return
        }
        if (intent.action == METER_CHANGED) {
            // An old notification cannot establish the actual physical meter in the new ledger.
            Notifier.cancel(ctx, Notifier.ID_METER_CHANGE)
        }
    }
}

/**
 * Optional scheduled analysis. Does nothing unless the owner switched it on in Reports, and only asks for periods that are
 * already complete. The server answers from its cache when a report exists and enforces the monthly cost limit itself.
 */
class AiReportWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (pk.nisar.solarmaster.ui.Demo.on) return@withContext Result.success()
        Store.init(applicationContext)
        if (!Store.b("ai_auto", false) || !pk.nisar.solarmaster.data.DeviceLinkRepository.configured) return@withContext Result.success()
        try { pk.nisar.solarmaster.data.DeviceLinkRepository.backgroundSync() } catch (e: Exception) { }
        if (!pk.nisar.solarmaster.data.ProductAnalysis.allowed()) return@withContext Result.success()
        try {
            val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Karachi"))
            // The server is the authority on what exists and on whether a paid attempt was already made, so nothing is marked as
            // asked here: a period is skipped only when the server already holds its report. No evidence, offline and in-flight
            // outcomes leave it open for the next run; a paid attempt is deduplicated by the server.
            val repo = pk.nisar.solarmaster.data.DeviceLinkRepository
            repo.refreshAi()
            val have = repo.state.value.reports.map { it.key }.toSet()
            pk.nisar.solarmaster.core.AiEvidence.latestPeriods(today).filter { it.kind != "monthly" && "${it.kind}:${it.period}" !in have }
                .forEach { repo.requestReport(it) }
            Result.success()
        } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.AI, "ai.reports", e); Result.success() }
    }
}

/** Once a day (when the phone has internet): one short learning round with the owner's own key, inside the budget. */
class AiLearnWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        Store.init(applicationContext)
        try { pk.nisar.solarmaster.data.PhoneAi.learnOnce() }
        catch (e: pk.nisar.solarmaster.data.PhoneAi.AiException) { pk.nisar.solarmaster.core.Diag.warn(pk.nisar.solarmaster.core.DiagCat.APP, "ai.learn", error = e) }
        catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.APP, "ai.learn", e) }
        Result.success()
    }
}
