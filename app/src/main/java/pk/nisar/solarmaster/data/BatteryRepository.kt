package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.History
import java.time.LocalDate
import java.time.YearMonth

data class BatterySnapshot(val anchor: BatteryAnchor? = null, val reserve: ReserveEstimate? = null,
    val backup: BackupEstimate? = null, val days: List<BatteryExposure> = emptyList(),
    val recoveries: List<VoltageRecovery> = emptyList(), val profileKey: String = "",
    val error: String? = null, val loaded: Boolean = false, val nightPlan: NightPlan? = null,
    val careReview: BatteryCareSnapshot? = null, val cycleReview: BatteryCycleSnapshot? = null, val sunset: SunsetSnapshot? = null, val sunsetAudit: SunsetAuditSnapshot? = null)

object BatteryRepository {
    val state = MutableStateFlow(BatterySnapshot())
    private const val ANCHOR = "battery_anchor_v1"
    private var lastProfile = ""
    private var lastHistoryAt = 0L
    private var lastHistory = emptyList<BatteryMinute>()
    private var lastVerifiedHistory = emptyList<BatteryMinute>()

    fun profileKey(p: SystemProfile = SystemProfile.current()): String =
        "${p.signature()}|${p.bankV}|${SystemProfile.healthSince()}"

    private fun anchor(p: SystemProfile): BatteryAnchor? {
        val value = Store.s(ANCHOR,"").split(";",limit=2)
        if (value.size != 2 || value[1] != profileKey(p)) return null
        return value[0].toLongOrNull()?.takeIf { it > 0 }?.let { BatteryAnchor(it,100.0,value[1]) }
    }

    private fun fromMinute(p: SystemProfile, today: LocalDate): Long {
        val installed = runCatching { YearMonth.parse(p.installed).atDay(1) }.getOrDefault(today)
        val changed = runCatching { LocalDate.parse(SystemProfile.healthSince()) }.getOrDefault(installed)
        return MeterAccounting.startOf(maxOf(today.minusDays(14),installed,changed))/60_000L
    }

    /** Only called on IO. The anchor is an explicit owner observation, not derived from the inverter SOC. */
    @Synchronized fun confirmFull(now: Long = System.currentTimeMillis()) {
        SystemProfile.syncSignature()
        val p = SystemProfile.current()
        require(p.isFlooded && BatteryIntelligence.validCapacity(p.capAh) && p.bankV in 6.0..120.0) { "Confirm the installed flooded battery profile" }
        val minute = now/60_000L
        val sample = History.batterySamples(minute-2,minute+1).lastOrNull()
            ?: error("No recent validated battery observation")
        require(minute-sample.minute in 0..2 && sample.volts != null && sample.volts in p.bankV*0.8..p.bankV*1.4 &&
            sample.chargeA != null && sample.chargeA in 0.0..500.0 &&
            sample.dischargeA != null && sample.dischargeA in 0.0..2.0) {
            "Wait for a fresh observation without a substantial discharge load"
        }
        Store.set(ANCHOR,"${sample.minute};${profileKey(p)}")
        runCatching { BatteryCycleRepository.record(p,sample.minute) }
        lastHistoryAt=0
        refresh(now,true)
    }

    @Synchronized fun clear(now: Long = System.currentTimeMillis()) {
        Store.set(ANCHOR,"")
        runCatching { BatteryCycleRepository.clear() }
        refresh(now,true)
    }

    /** A bounded history query once per minute, independent of weather and AI. */
    @Synchronized fun refresh(now: Long = System.currentTimeMillis(), force: Boolean = false): BatterySnapshot {
        SystemProfile.syncSignature()
        val p=SystemProfile.current()
        val key=profileKey(p)
        val a=anchor(p)
        val minute=now/60_000L
        val snapshot=try {
            if(force || key!=lastProfile || now-lastHistoryAt !in 0..59_999L) {
                val from=fromMinute(p,MeterAccounting.date(now))
                val rows=if(from>minute)emptyList() else (History.meterDatabase() ?:error("Telemetry storage unavailable")).telemetry().range(from,minute+1)
                fun sample(row:pk.nisar.solarmaster.data.db.TelemetryRow)=BatteryMinute(row.minute,row.battV,row.chargeA,row.dischargeA,row.reportedSoc)
                lastHistory=rows.filter{it.source in setOf("import","live_verified_v2","live_verified_v3")}.map(::sample)
                lastVerifiedHistory=rows.filter{it.source=="live_verified_v3"}.map(::sample)
                lastHistoryAt=now
                lastProfile=key
            }
            val r=if(p.isFlooded) BatteryIntelligence.estimate(a,lastHistory,p.capAh,key,minute) else null
            val backup=BatteryIntelligence.backup(r,lastHistory,p.capAh,p.reservePct,minute)
            BatterySnapshot(a,r,backup,BatteryIntelligence.exposure(lastHistory,p.warnLowV),
                BatteryIntelligence.recoveries(lastHistory,p.capAh,p.bankV).takeLast(30).reversed(),key,loaded=true)
        } catch(e:Exception) { BatterySnapshot(anchor=a,profileKey=key,error="Battery history unavailable") }
        val withPlan = if (snapshot.loaded && !pk.nisar.solarmaster.ui.Demo.on) {
            val night=runCatching { NightPlanningRepository.refresh(p, snapshot.reserve, now) }.getOrNull()
            val sunset=runCatching { SunsetReadinessRepository.refresh(p,a,snapshot.reserve,night,lastHistory,now) }.getOrNull()
            snapshot.copy(nightPlan = night,
                careReview = runCatching { BatteryCareRepository.refresh(p,lastHistory,now,force) }.getOrNull(),
                cycleReview = runCatching { BatteryCycleRepository.refresh(p,lastHistory,now,force) }.getOrNull(),
                sunset = sunset,
                sunsetAudit = runCatching { SunsetPathAuditRepository.update(p,sunset,lastVerifiedHistory,now) }.getOrNull())
        } else snapshot
        state.value=withPlan
        return withPlan
    }

    /** Simulation only: the estimate with its bounds, or null when unknown, stale, changed-profile or too uncertain. */
    fun simulationEstimate(now: Long): ReserveEstimate? {
        val s=state.value
        if(!s.loaded || s.profileKey!=profileKey()) return null
        return s.reserve?.takeIf { now/60_000L-it.minute in 0..2 && it.uncertaintyPct <= 30.0 }
    }

    /** Simulation only. Unknown, stale, changed-profile or widely uncertain reserve stays unavailable. */
    fun simulationReserve(now: Long): Double? {
        val s=state.value
        if(!s.loaded || s.profileKey!=profileKey()) return null
        return s.reserve?.takeIf { now/60_000L-it.minute in 0..2 && it.uncertaintyPct <= 30.0 }?.lowPct
    }
}
