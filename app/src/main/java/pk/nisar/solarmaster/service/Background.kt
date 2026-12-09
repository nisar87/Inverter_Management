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
        // Membership decides the role: a secondary reads the shared snapshot; the vendor gate lives inside every vendor client.
        try { pk.nisar.solarmaster.data.DeviceLinkRepository.sync() } catch (e: Exception) { }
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
        // Learning belongs to the master phone; a linked phone that is not the confirmed master does none of it.
        try { pk.nisar.solarmaster.data.DeviceLinkRepository.sync() } catch (e: Exception) { }
        if (!pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous()) return Result.success()
        try { pk.nisar.solarmaster.core.TunerRun.daily(applicationContext) } catch (e: Exception) { }
        return Result.success()
    }
}

/** Independent of API credentials, live monitoring and internet connectivity. */
class MaintenanceWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (pk.nisar.solarmaster.ui.Demo.on) return@withContext Result.success()
        Store.init(applicationContext)
        try {
            if (pk.nisar.solarmaster.data.db.MaintenanceRepository.notifyDue(applicationContext)) Result.success()
            else Result.retry()
        } catch (e: Exception) { Result.retry() }
    }
}

class WeatherWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (!pk.nisar.solarmaster.ui.Demo.on) {
            Store.init(applicationContext)
            pk.nisar.solarmaster.data.WeatherRepository.refresh()   // gated inside: only the master requests forecasts
        }
        Result.success()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Store.init(ctx)
        Engine.schedule(ctx)
        Engine.startService(ctx)
    }
}

class ActionReceiver : BroadcastReceiver() {
    companion object {
        const val METER_CHANGED = "pk.nisar.solarmaster.METER_CHANGED"
        const val SNOOZE = "pk.nisar.solarmaster.SNOOZE"
    }
    override fun onReceive(ctx: Context, intent: Intent) {
        Store.init(ctx)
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
        // Scheduled analysis is the master's job; other phones only read the reports and may ask for one by hand.
        try { pk.nisar.solarmaster.data.DeviceLinkRepository.sync() } catch (e: Exception) { }
        if (!pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous()) return@withContext Result.success()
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
        } catch (e: Exception) { Result.success() }
    }
}
