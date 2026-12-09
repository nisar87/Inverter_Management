package pk.nisar.solarmaster.data.db

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.WeatherRepository
import java.time.LocalDate
import java.util.concurrent.Callable

/** The schedule is derived from an append-only journal; actual inspections survive restarts and updates. */
@Entity(tableName = "maintenance_event", indices = [Index(value = ["task", "id"])])
data class MaintenanceRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val task: String, val atMs: Long, val kind: String, val dueDate: String,
    val intervalDays: Int, val lastChecked: String, val outcome: String,
    val reason: String, val note: String, val profile: String
)
@Dao
interface MaintenanceDao {
    @Insert fun insert(row: MaintenanceRow): Long
    /** Shared-sync queries (read only; no schema change). */
    @Query("SELECT * FROM maintenance_event WHERE id > :after ORDER BY id LIMIT :limit") fun pendingAfter(after: Long, limit: Int): List<MaintenanceRow>
    @Query("SELECT * FROM maintenance_event WHERE task = :task AND atMs = :at AND kind = :kind LIMIT 1") fun exact(task: String, at: Long, kind: String): MaintenanceRow?
    @Query("SELECT * FROM maintenance_event WHERE task = :task ORDER BY id DESC LIMIT 1")
    fun latest(task: String): MaintenanceRow?
    @Query("SELECT * FROM maintenance_event WHERE kind = 'inspection' ORDER BY id DESC LIMIT :limit")
    fun inspections(limit: Int): List<MaintenanceRow>
}

data class MaintenanceSnapshot(val plans: List<MaintenancePlan> = emptyList(), val history: List<MaintenanceRow> = emptyList(),
                               val trend: ChargeTrend? = null, val error: String? = null, val loaded: Boolean = false, val care: CareEvidence = CareEvidence())

object MaintenanceRepository {
    val state = MutableStateFlow(MaintenanceSnapshot())
    private fun db() = History.meterDatabase() ?: error("Maintenance history is unavailable")
    private fun enabled(p: SystemProfile) = MaintenanceTask.values().filter { it != MaintenanceTask.WATER || p.isFlooded }
    private fun profile(task: MaintenanceTask, p: SystemProfile): String =
        if (task in listOf(MaintenanceTask.WATER, MaintenanceTask.TERMINALS)) "${p.signature()}|${p.bankV}" else "installation"
    private fun MaintenanceRow.plan() = MaintenancePlan(MaintenanceTask.valueOf(task), LocalDate.parse(dueDate), intervalDays,
        lastChecked.takeIf { it.isNotBlank() }?.let(LocalDate::parse),
        outcome.takeIf { it.isNotBlank() }?.let(MaintenanceOutcome::valueOf), reason)

    private fun row(plan: MaintenancePlan, now: Long, kind: String, profile: String, note: String = "") =
        MaintenanceRow(task = plan.task.name, atMs = now, kind = kind, dueDate = plan.due.toString(),
            intervalDays = plan.interval, lastChecked = plan.lastChecked?.toString() ?: "",
            outcome = plan.outcome?.name ?: "", reason = plan.reason, note = note.take(500), profile = profile)

    private fun current(dao: MaintenanceDao, task: MaintenanceTask, p: SystemProfile, now: Long): MaintenancePlan {
        val old = dao.latest(task.name)
        val signature = profile(task, p)
        val today = MeterAccounting.date(now)
        if (old != null && old.profile == signature) return old.plan()
        // Installation-specific owner-selected initial date; never shift it just because installation is delayed.
        val initialDate = LocalDate.of(2026, 12, 10)
        val plan = MaintenancePolicy.initial(task, if (old == null) initialDate else today)
        dao.insert(row(plan, now, if (old == null) "initial" else "equipment_changed", signature))
        return plan
    }

    @Synchronized fun refresh(now: Long = System.currentTimeMillis()): MaintenanceSnapshot {
        val p = SystemProfile.current()
        val today = MeterAccounting.date(now)
        val snapshot = try {
            // Read cached weather before opening the database transaction.
            val historical = WeatherRepository.historicalWeather(now)
            val weather = WeatherRepository.state.value
            val site = WeatherRepository.site()
            val forecast = if (site != null && weather.siteKey == WeatherRepository.key(site) &&
                WeatherPolicy.fresh(weather.fetchedAt,now)) weather.predictions.map { it.weather } else emptyList()
            val database = db()
            database.runInTransaction(Callable {
                val dao = database.maintenance()
                val from = MeterAccounting.startOf(today.minusDays(30)) / 60_000L
                val to = MeterAccounting.startOf(today) / 60_000L
                val rows = database.telemetry().range(from,to)
                val chargeDays = MaintenancePolicy.chargeDays(rows.filter { it.source in setOf("import","live_verified","live_verified_v2","live_verified_v3") }
                    .map { ChargeMinute(it.minute,it.chargeA) })
                val trend = MaintenancePolicy.chargeTrend(chargeDays,today)
                // Older live rows can contain synthetic temperatures.
                val coolingRows = rows.filter { it.source in setOf("import","live_verified_v3") }.map {
                    CoolingMinute(it.minute,EquipmentCare.temperatures(it.temps).maxOrNull(),it.loadW,it.pvW,it.chargeA,it.dischargeA,it.mode,it.faultCode)
                }
                val care = CareEvidence(EquipmentCare.drySpell(historical,today),
                    EquipmentCare.cooling(coolingRows,historical,today,p.ratedW,Store.panelW.toDouble(),p.capAh),
                    EquipmentCare.hotCharging(historical,chargeDays,p.capAh,today),
                    EquipmentCare.inspectionWeather(forecast,today))
                val plans = enabled(p).map { task ->
                    val previous = current(dao, task, p, now)
                    val next = EquipmentCare.advance(MaintenancePolicy.advanceForCharge(previous, today, trend, p.capAh),today,care)
                    if (next != previous) dao.insert(row(next, now, "earlier", profile(task, p)))
                    next
                }.sortedBy { it.due }
                MaintenanceSnapshot(plans, dao.inspections(100), trend, loaded = true, care = care)
            })
        } catch (e: Exception) { MaintenanceSnapshot(error = "Maintenance history could not be read. No inspections have been assumed.") }
        state.value = snapshot
        return snapshot
    }

    @Synchronized fun complete(task: MaintenanceTask, outcome: MaintenanceOutcome, note: String,
                               now: Long = System.currentTimeMillis()) {
        val p = SystemProfile.current()
        require(task in enabled(p)) { "Task does not apply to this equipment" }
        val database = db()
        database.runInTransaction(Runnable {
            val dao = database.maintenance()
            val previous = current(dao, task, p, now)
            val today = MeterAccounting.date(now)
            require(previous.lastChecked == null || !today.isBefore(previous.lastChecked)) { "Device clock moved backwards" }
            dao.insert(row(MaintenancePolicy.completed(previous, today, outcome), now, "inspection", profile(task, p), note))
        })
        refresh(now)
    }

    @Synchronized fun setInterval(task: MaintenanceTask, days: Int, now: Long = System.currentTimeMillis()) {
        val p = SystemProfile.current()
        require(task in enabled(p))
        val database = db()
        database.runInTransaction(Runnable {
            val dao = database.maintenance()
            val previous = current(dao, task, p, now)
            val next = MaintenancePolicy.interval(previous, days, MeterAccounting.date(now))
            if (next != previous) dao.insert(row(next, now, "interval", profile(task, p)))
        })
        refresh(now)
    }

    /** Set the owner's first maintenance date only for tasks that have not been inspected. */
    @Synchronized fun initialDue(date: LocalDate, now: Long = System.currentTimeMillis()) {
        val p = SystemProfile.current()
        val today = MeterAccounting.date(now)
        require(date in today.minusDays(365)..today.plusDays(30)) { "Choose an initial date within the past year or next 30 days" }
        val database = db()
        database.runInTransaction(Runnable {
            val dao = database.maintenance()
            enabled(p).forEach { task ->
                val previous = current(dao, task, p, now)
                if (previous.lastChecked == null && previous.due != date)
                    dao.insert(row(previous.copy(due = date, reason = "Initial date confirmed by owner"), now, "initial_date", profile(task, p)))
            }
        })
        refresh(now)
    }

    /** Called from WorkManager independently of the inverter API. One notification per due task per day. */
    @Synchronized fun notifyDue(ctx: Context, now: Long = System.currentTimeMillis()): Boolean {
        val snapshot = refresh(now)
        if (!snapshot.loaded) return false
        val today = MeterAccounting.date(now)
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val allowed = manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(Notifier.CH_MAINTENANCE)?.importance != android.app.NotificationManager.IMPORTANCE_NONE
        snapshot.plans.forEach { plan ->
            val id = 200 + plan.task.ordinal
            if (plan.due.isAfter(today)) {
                Notifier.cancel(ctx, id)
            } else {
                val key = "maintenance_notice_${plan.task.name}"
                if (allowed && Store.s(key, "") != today.toString()) {
                    Notifier.show(ctx, id, Notifier.CH_MAINTENANCE, "maintenance_${plan.task.name}",
                        plan.task.title + if (plan.due.isBefore(today)) " overdue" else " due",
                        plan.reason + ". Open Activity → Maintenance to record the result.")
                    Store.set(key, today.toString())
                }
            }
        }
        if (!SystemProfile.current().isFlooded) Notifier.cancel(ctx, 200 + MaintenanceTask.WATER.ordinal)
        return true
    }
}
