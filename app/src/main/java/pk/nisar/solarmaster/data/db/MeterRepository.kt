package pk.nisar.solarmaster.data.db

import androidx.room.*
import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.WeatherRepository
import java.time.LocalDate
import java.util.concurrent.Callable

/** Append-only observations, physical selections and reconciliation anchors. */
@Entity(tableName = "meter_journal", indices = [Index(value = ["kind", "atMs"]), Index(value = ["kind", "meter", "id"])])
data class MeterJournalRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val atMs: Long, val kind: String, val meter: Int, val value: Long,
    val generation: Long = 0, val periodStart: String = "", val uncertainty: Long = 0
)

@Dao
interface MeterJournalDao {
    @Insert fun insert(row: MeterJournalRow): Long
    /** Shared-sync queries (read only; no schema change). */
    @Query("SELECT * FROM meter_journal WHERE id > :after ORDER BY id LIMIT :limit") fun pendingAfter(after: Long, limit: Int): List<MeterJournalRow>
    @Query("SELECT * FROM meter_journal WHERE kind = :kind AND meter = :meter AND atMs = :at LIMIT 1") fun find(kind: String, meter: Int, at: Long): MeterJournalRow?
    @Query("SELECT * FROM meter_journal WHERE kind = 'selection' AND atMs = :at ORDER BY id LIMIT 1") fun selectionAt(at: Long): MeterJournalRow?
    @Query("SELECT * FROM meter_journal WHERE kind = 'selection' AND atMs = :at ORDER BY id") fun selectionsAt(at:Long):List<MeterJournalRow>
    @Query("SELECT * FROM meter_journal WHERE kind = 'selection' AND periodStart = :portable ORDER BY id") fun selectionsByPortable(portable:String):List<MeterJournalRow>
    @Query("SELECT * FROM meter_journal WHERE id = :id") fun byId(id: Long): MeterJournalRow?
    /** Latest by TIME, not by arrival: a late record from another phone must never become "the latest" because it was inserted last. Ties are settled the same way on every phone. */
    @Query("SELECT * FROM meter_journal WHERE kind = :kind ORDER BY atMs DESC, meter DESC, id DESC LIMIT 1")
    fun latest(kind: String): MeterJournalRow?
    @Query("SELECT * FROM meter_journal WHERE kind = :kind AND meter = :meter ORDER BY atMs DESC, id DESC LIMIT 1")
    fun latestFor(kind: String, meter: Int): MeterJournalRow?
    @Query("SELECT * FROM meter_journal WHERE kind = 'selection' AND atMs > :at ORDER BY atMs, meter, id") fun selectionsAfter(at: Long): List<MeterJournalRow>
    @Query("SELECT * FROM meter_journal WHERE kind = :kind AND atMs <= :at ORDER BY atMs DESC, meter DESC, id DESC LIMIT 1")
    fun before(kind: String, at: Long): MeterJournalRow?
    @Query("SELECT * FROM meter_journal WHERE kind = 'observation' AND atMs > :at ORDER BY atMs, id")
    fun after(at: Long): List<MeterJournalRow>
    @Query("SELECT * FROM meter_journal WHERE kind='observation' AND atMs>:from AND atMs<=:to ORDER BY atMs,id LIMIT :limit")
    fun boundedObservations(from:Long,to:Long,limit:Int):List<MeterJournalRow>
    @Query("SELECT COUNT(DISTINCT periodStart) FROM meter_journal WHERE kind='source'")
    fun sourceIdentities():Int
    @Query("SELECT COUNT(*) FROM meter_journal WHERE kind='observation' AND atMs=:at")
    fun observationsAt(at:Long):Int
}

data class MeterSnapshot(
    val active: Int? = null,
    val allowances: List<MeterAllowance> = List(2) { MeterAllowance(null, null, null) },
    val lastCounterAt: Long? = null,
    val selectedAt: Long? = null,
    val error: String? = null,
    val latestBills: List<BillRecord?> = listOf(null,null),
    val outlooks: List<Outlook?> = listOf(null,null)
) {
    fun allowance(meter: Int): MeterAllowance = allowances.getOrNull(meter) ?: MeterAllowance(null, null, null)
    fun current(meter: Int, now: Long = System.currentTimeMillis(), target: Long = pk.nisar.solarmaster.core.MeterLedger.TARGET_HUNDREDTHS): Long? =
        allowance(meter).remaining(target).takeIf {
            error == null && (!Store.ready || (!Store.b("meter_selection_review",false) &&
                Store.l("meter_allocation_review_at",0)==0L)) &&
                MeterAccounting.isRecent(lastCounterAt, now) && selectedAt != null &&
                lastCounterAt != null && lastCounterAt >= selectedAt && active != null
        }
}

/** Database operations run on the IO dispatcher. No hardware writes. No inferred initial selection. */
object MeterRepository {
    val state = MutableStateFlow(MeterSnapshot())
    /** No database or repository monitor: safe after a Room import transaction. */
    fun invalidateSelectionBudget(){
        val s=state.value
        state.value=s.copy(active=null,allowances=List(2){MeterAllowance(null,null,null)},
            outlooks=listOf(null,null),error="Meter selection needs review. Confirm the physical meter and reconcile both baselines.")
    }
    private fun db() = History.meterDatabase() ?: error("Meter database is not ready")
    private var dailyCache: Triple<LocalDate, Long, List<DailyUse>>? = null
    private const val DAILY_CACHE_MS = 30 * 60_000L

    /** Whole-house daily use is rescanned at most every 30 minutes, not on every counter sample. */
    private fun dailyUse(dao: MeterJournalDao, today: LocalDate, now: Long): List<DailyUse> {
        dailyCache?.let { (date, at, rows) -> if (date == today && now - at in 0..DAILY_CACHE_MS) return rows }
        val from = MeterAccounting.startOf(today.minusDays(MeterOutlook.LOOKBACK_DAYS.toLong()))
        val rows = (listOfNotNull(dao.before("observation", from)) + dao.after(from)).map {
            CounterObservation(it.atMs, it.value, it.meter, it.generation)
        }.filter { it.atMs <= now }
        return MeterOutlook.dailyUse(rows, today).also { dailyCache = Triple(today, now, it) }
    }

    /** Qualified whole-house daily use from the Tuya counter, for reports. Empty when the ledger cannot be read; never estimated. */
    @Synchronized fun wholeHouseDaily(now: Long = System.currentTimeMillis()): List<DailyUse> = try {
        dailyUse(db().meterJournal(), MeterAccounting.date(now), now)
    } catch (e: Exception) { emptyList() }

    private fun meanC(w: WeatherDay): Double? = if (w.minC != null && w.maxC != null && w.minC.isFinite() && w.maxC.isFinite()) (w.minC + w.maxC) / 2.0 else null

    private fun anchor(r: MeterJournalRow?): UsageAnchor? = r?.let {
        UsageAnchor(it.atMs, LocalDate.parse(it.periodStart), it.value, it.uncertainty)
    }

    @Synchronized fun refresh(now: Long = System.currentTimeMillis()): MeterSnapshot {
        val snapshot = try {
            val database = db()
            database.runInTransaction(Callable {
                val dao = database.meterJournal()
                val today = MeterAccounting.date(now)
                val plans = (0..1).map { anchor(dao.latestFor("plan", it)) }
                val bills = (0..1).map { anchor(dao.latestFor("bill", it)) }
                val monthStart = MeterAccounting.startOf(today.withDayOfMonth(1))
                val earliest = (plans.mapNotNull { it?.atMs?.let { ms -> maxOf(ms, monthStart) } } +
                    bills.mapNotNull { it?.atMs } + monthStart).minOrNull()!!
                val observations = (listOfNotNull(dao.before("observation", earliest)) + dao.after(earliest)).map {
                    CounterObservation(it.atMs, it.value, it.meter, it.generation)
                }.filter { it.atMs <= now }
                val selection = dao.latest("selection")
                val latestBills = (0..1).map { database.bills().newest(it) }
                val allowances = (0..1).map { m ->
                    val latestBill = latestBills[m]
                    val anchor = bills[m]?.takeIf { a -> latestBill == null ||
                        a.periodStart.toString() > latestBill.details.readingDate ||
                        (a.periodStart.toString() == latestBill.details.readingDate && a.atMs >= latestBill.savedAt) }
                    MeterAccounting.allowance(m, observations, plans[m], anchor, now)
                }
                val daily = dailyUse(dao, today, now)
                val history = WeatherRepository.historicalWeather(now).mapNotNull { w -> meanC(w)?.let { w.date to it } }.toMap()
                val forecast = WeatherRepository.state.value.predictions.mapNotNull { p -> meanC(p.weather)?.let { p.date to it } }.toMap()
                val lastObs = observations.lastOrNull()?.atMs
                val outlooks = (0..1).map { m ->
                    val a = allowances[m]
                    // The next reading date is estimated as one month after the last one; the engine says so when unknown.
                    MeterOutlook.evaluate(OutlookInput(today, daily,
                        a.calendar?.takeIf { it.complete }?.upper, a.billing?.takeIf { it.complete }?.upper,
                        a.billStart?.plusMonths(1), allowances[1 - m].remaining,
                        now, lastObs, history, forecast))
                }
                MeterSnapshot(selection?.meter?.takeIf { it in 0..1 }, allowances,
                    observations.lastOrNull()?.atMs, selection?.atMs, latestBills=latestBills, outlooks=outlooks)
            })
        } catch (e: Exception) { MeterSnapshot(error = "Meter history unavailable; no budget can be confirmed") }
        // Selections that arrived out of order from another phone stay flagged until the owner confirms the physical meter again.
        val physicalReview=Store.b("meter_selection_review",false)
        val allocationReview=Store.l("meter_allocation_review_at",0)>0
        val shown=if(physicalReview || allocationReview)snapshot.copy(
            active=if(physicalReview)null else snapshot.active,
            allowances=List(2){MeterAllowance(null,null,null)},outlooks=listOf(null,null),
            error=if(physicalReview)"Meter selections disagree. Confirm the physical meter and refresh the breaker."
                else "Meter allocation needs review. Reconcile both meters' calendar and billing baselines before trusting allowances.")
            else snapshot
        state.value = shown
        return shown
    }

    /** Initial private account association is only available while the owner
     * is reviewing the currently confirmed physical slot and fresh counter.
     * The local identity registry still has to prove the reviewed bill. */
    internal data class ReviewSource(val fingerprint:String,val selectionId:String)
    @Synchronized internal fun billingReviewSource(meter:Int,now:Long):ReviewSource?{
        if(meter !in 0..1 || !pk.nisar.solarmaster.data.DeviceLinkRepository.member ||
            !pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous() ||
            Store.b("meter_selection_review",false))return null
        val id=Store.tuyaId
        if(id.isBlank())return null
        val load=Store.loadGeneration()
        val fp=java.security.MessageDigest.getInstance("SHA-256")
            .digest(id.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 255)}
        return runCatching{
            val database=db()
            database.runInTransaction(Callable{
                val dao=database.meterJournal()
                val s=dao.latest("source") ?:return@Callable null
                val selection=dao.latest("selection") ?:return@Callable null
                val observation=dao.latest("observation") ?:return@Callable null
                if(dao.sourceIdentities()!=1 || s.periodStart!=fp || selection.meter!=meter ||
                    !SelectionIdentity.valid(selection.periodStart) || dao.selectionsAt(selection.atMs).size!=1 ||
                    observation.meter!=meter || observation.generation!=selection.id ||
                    observation.atMs<maxOf(selection.atMs,s.atMs) || dao.observationsAt(observation.atMs)!=1 ||
                    !MeterAccounting.isRecent(observation.atMs,now))return@Callable null
                ReviewSource(fp,selection.periodStart)
            })?.takeIf{Store.loadGeneration()==load && Store.tuyaId==id &&
                pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous() && !Store.b("meter_selection_review",false)}
        }.getOrNull()
    }

    /** Read-only actual ledger capture for PQ-FIN-01. No save, reconciliation,
     * vendor request or physical operation. Linked viewers cannot calculate. */
    @Synchronized internal fun billingCapture(a:LocalBillingAssociation,now:Long):BillingLedgerCapture?{
        if(a.meter !in 0..1 || !pk.nisar.solarmaster.data.DeviceLinkRepository.member ||
            !pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous() ||
            Store.b("meter_selection_review",false) || Store.l("meter_allocation_review_at",0)>0)return null
        val load=Store.loadGeneration();val id=Store.tuyaId
        if(id.isBlank() || load!=a.loadGeneration)return null
        val fingerprint=java.security.MessageDigest.getInstance("SHA-256")
            .digest(id.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 255)}
        if(fingerprint!=a.counterFingerprint)return null
        return try{
            val database=db()
            val captured=database.runInTransaction(Callable{
                val dao=database.meterJournal()
                val source=dao.latest("source") ?:return@Callable null
                if(dao.sourceIdentities()!=1 || source.periodStart!=fingerprint || source.atMs>now)return@Callable null
                val selected=dao.latest("selection") ?:return@Callable null
                val observed=dao.latest("observation") ?:return@Callable null
                if(selected.meter!=a.meter || !SelectionIdentity.valid(selected.periodStart) ||
                    dao.selectionsAt(selected.atMs).size!=1 || dao.observationsAt(observed.atMs)!=1 ||
                    observed.generation!=selected.id || observed.meter!=a.meter ||
                    observed.atMs<selected.atMs || !MeterAccounting.isRecent(observed.atMs,now))return@Callable null
                val actual=database.bills().newest(a.meter) ?:return@Callable null
                val bill=anchor(dao.latestFor("bill",a.meter)) ?:return@Callable null
                val plan=anchor(dao.latestFor("plan",a.meter)) ?:return@Callable null
                val today=MeterAccounting.date(now)
                val lower=maxOf(a.confirmedAt,source.atMs)
                val from=maxOf(lower,minOf(bill.atMs,plan.atMs, MeterAccounting.startOf(today.minusDays(MeterOutlook.LOOKBACK_DAYS.toLong()))))
                val rows=dao.boundedObservations(from,now,60_001)
                if(rows.size>60_000)return@Callable null
                val boundary=dao.before("observation",from)?.takeIf{it.atMs>=lower}
                if(boundary!=null && dao.observationsAt(boundary.atMs)!=1)return@Callable null
                val obs=(listOfNotNull(boundary)+rows).filter{it.atMs>=lower}
                    .map{CounterObservation(it.atMs,it.value,it.meter,it.generation)}
                if(obs.zipWithNext().any{(x,y)->y.atMs<=x.atMs})return@Callable null
                val usage=MeterAccounting.allowance(a.meter,obs,plan,bill,now)
                BillingLedgerCapture(a.meter,selected.meter,selected.periodStart,selected.atMs,observed.atMs,
                    fingerprint,load,source.atMs,LocalDate.parse(actual.details.readingDate),actual.revision,actual.savedAt,
                    bill,plan,usage,BillingInputPolicy.completeDays(obs,today,lower),now,false)
            })
            captured?.takeIf{Store.loadGeneration()==load && Store.tuyaId==id &&
                pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous() &&
                !Store.b("meter_selection_review",false) && Store.l("meter_allocation_review_at",0)==0L}
        }catch(_:Exception){null}
    }

    /** Reject a local selection, counter, bill or anchor mutation during the
     * calculation. This is only a local recheck; the eventual publication
     * must also compare the authoritative server evidence and expiry. */
    @Synchronized internal fun billingCaptureStillCurrent(c:BillingLedgerCapture):Boolean{
        if(!pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous() ||
            Store.loadGeneration()!=c.loadGeneration || Store.b("meter_selection_review",false) ||
            Store.l("meter_allocation_review_at",0)>0)return false
        return runCatching{
            val database=db()
            database.runInTransaction(Callable{
                val dao=database.meterJournal()
                val selected=dao.latest("selection") ?:return@Callable false
                val observed=dao.latest("observation") ?:return@Callable false
                val source=dao.latest("source") ?:return@Callable false
                val bill=database.bills().newest(c.meter) ?:return@Callable false
                selected.meter==c.meter && selected.periodStart==c.selectionId && selected.atMs==c.selectedAt &&
                    observed.generation==selected.id && observed.meter==c.meter && observed.atMs==c.observedAt &&
                    dao.selectionsAt(selected.atMs).size==1 && dao.observationsAt(observed.atMs)==1 &&
                    source.periodStart==c.counterFingerprint && source.atMs==c.sourceRecordedAt &&
                    dao.sourceIdentities()==1 && bill.revision==c.billRevision && bill.savedAt==c.billSavedAt &&
                    LocalDate.parse(bill.details.readingDate)==c.billReading &&
                    anchor(dao.latestFor("bill",c.meter))==c.billingAnchor &&
                    anchor(dao.latestFor("plan",c.meter))==c.calendarAnchor
            }) && Store.loadGeneration()==c.loadGeneration && !Store.b("meter_selection_review",false) &&
                Store.l("meter_allocation_review_at",0)==0L
        }.getOrDefault(false)
    }

    /** -1 denotes changeover in progress or an unknown physical selection. */
    @Synchronized fun select(meter: Int, now: Long = System.currentTimeMillis()) {
        require(meter in -1..1 && now>0)
        val review=Store.b("meter_selection_review",false)
        val token=Store.s("meter_selection_review_token","")
        val database=db()
        var recorded=false
        database.runInTransaction(Runnable{
            val dao=database.meterJournal()
            val last=dao.latest("selection")
            if(last?.meter!=meter || review){
                require(last==null || now>last.atMs){"Device clock moved backwards or selection has the same timestamp. Review the clock and try again."}
                // Selection rows previously had an unused periodStart; reserve it
                // for the portable identity, without changing Room schema.
                dao.insert(MeterJournalRow(atMs=now,kind="selection",meter=meter,value=0,
                    periodStart=SelectionIdentity.newId()))
                recorded=true
            }
        })
        // Clear physical review only after durable confirmation. Keep allocation
        // review until both sets of anchors are confirmed. A concurrent conflict wins.
        if(recorded && review && meter in 0..1)Store.confirmMeterSelectionReview(token,now)
        refresh(now)
    }

    /** Ingest only a counter explicitly observed in the current refresh response. */
    @Synchronized fun observe(raw: Long, sampledAt: Long, deviceId: String, now: Long = System.currentTimeMillis()) {
        require(raw >= 0 && sampledAt in 1..now && deviceId.isNotBlank())
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(deviceId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
        val database = db()
        database.runInTransaction(Runnable {
            val dao = database.meterJournal()
            val source = dao.latest("source")
            require(source == null || source.periodStart == fingerprint) { "Breaker identity changed; reconcile equipment before resuming" }
            if (source == null) dao.insert(MeterJournalRow(atMs = sampledAt, kind = "source", meter = -1, value = 0, periodStart = fingerprint))
            val last = dao.latest("observation")
            if (last != null && sampledAt <= last.atMs) return@Runnable
            val selection = if(Store.b("meter_selection_review",false))null else dao.before("selection", sampledAt)
            dao.insert(MeterJournalRow(atMs = sampledAt, kind = "observation", meter = selection?.meter ?: -1,
                value = raw, generation = selection?.id ?: 0))
        })
        refresh(now)
    }

    /**
     * A physical reconciliation updates only this meter. Keep an existing calendar anchor unless the owner
     * supplies a replacement. If no calendar measurement exists and billing covers the month, the full
     * billing amount is a conservative upper bound; it is not labelled measured calendar consumption.
     */
    @Synchronized fun reconcile(meter: Int, billingUsed: Long, billingStart: LocalDate,
                                calendarUsed: Long?, now: Long = System.currentTimeMillis(), expectedBillId: Long? = null) {
        require(meter in 0..1 && billingUsed in 0..10_000_000)
        require(!Store.b("meter_selection_review",false)){"Confirm the physical meter first"}
        val reviewToken=Store.s("meter_selection_review_token","")
        val today = MeterAccounting.date(now)
        val monthStart = today.withDayOfMonth(1)
        require(billingStart in today.minusDays(90)..today) { "Enter the actual bill reading date" }
        require(calendarUsed == null || calendarUsed in 0..10_000_000) { "Invalid calendar usage" }
        require(calendarUsed == null || billingStart.isAfter(monthStart) || calendarUsed <= billingUsed) {
            "Calendar usage cannot exceed billing usage when billing includes the entire month"
        }
        val database = db()
        database.runInTransaction(Runnable {
            val newestBill = database.bills().newest(meter)
            require(expectedBillId == null || newestBill?.id == expectedBillId) {
                "The bill reading changed. Review the current reading again."
            }
            require(newestBill == null || billingStart.toString() >= newestBill.details.readingDate) {
                "A newer confirmed bill is available. Reconcile against its reading."
            }
            val dao = database.meterJournal()
            val last = dao.latest("observation") ?: error("Refresh the breaker first")
            val selected = dao.latest("selection") ?: error("Confirm the active physical meter first")
            require(selected.meter in 0..1 && last.generation == selected.id && MeterAccounting.isRecent(last.atMs, now)) {
                "Confirm the physical meter and refresh the breaker before reconciling"
            }
            dao.insert(MeterJournalRow(atMs = now, kind = "bill", meter = meter, value = billingUsed, periodStart = billingStart.toString()))
            if (calendarUsed != null) {
                dao.insert(MeterJournalRow(atMs = now, kind = "plan", meter = meter, value = calendarUsed, periodStart = monthStart.toString()))
            } else if (dao.latestFor("plan", meter) == null && !billingStart.isAfter(monthStart)) {
                dao.insert(MeterJournalRow(atMs = now, kind = "plan", meter = meter, value = 0,
                    periodStart = monthStart.toString(), uncertainty = billingUsed))
            }
        })
        val since=Store.l("meter_allocation_review_at",0)
        if(since>0 && !Store.b("meter_selection_review",false)){
            val dao=database.meterJournal()
            val qualified=(0..1).all{m->listOf("bill","plan").all{k->
                dao.latestFor(k,m)?.atMs?.let{it>=since && it<=now}==true
            }}
            if(qualified)Store.finishMeterAllocationReview(reviewToken)
        }
        refresh(now)
    }
}
