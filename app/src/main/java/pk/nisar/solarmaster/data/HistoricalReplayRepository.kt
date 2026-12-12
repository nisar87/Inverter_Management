package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.History

/** On-demand local historical assessment. Uses the same product master/standalone gate as other
 * historical analysis; no new polling, network, commands, or shared writes. */
object HistoricalReplayRepository {
    private val sources = setOf("import", "live_verified_v2", "live_verified_v3")
    private fun configuration(p: SystemProfile) = listOf(Store.loadGeneration(), Store.panelW, p.ratedW, p.bankV).joinToString("|")

    fun analyze(now: Long = System.currentTimeMillis(), days: Int = 30): HistoricalReplayReport? {
        if (!ProductAnalysis.allowed() || days !in 1..30) return null
        val profile = SystemProfile.current()
        val key = configuration(profile)
        val today = MeterAccounting.date(now)
        val panelLimit = Store.panelW.toDouble() * 1.5
        val loadLimit = profile.ratedW * 1.5
        val report = try {
            val db = History.meterDatabase() ?: return null
            val last = pk.nisar.solarmaster.data.db.History.trustedLast(db) ?: return null
            if (last <= 0 || now <= 0) return null
            val latestDay = MeterAccounting.date(minOf(last, now / 60_000L) * 60_000L)
            val through = minOf(latestDay, today.minusDays(1))
            val from = through.minusDays(days.toLong() - 1)
            val rows = pk.nisar.solarmaster.data.db.History.trusted(db,MeterAccounting.startOf(from) / 60_000,
                MeterAccounting.startOf(through.plusDays(1)) / 60_000)
            val points = rows.filter { it.source in sources }.map {
                ReplayMinute(it.minute, it.pvW, it.loadW, it.battV, it.chargeA, it.dischargeA)
            }
            HistoricalAutomationReplay.analyze(points, from, through, today, panelLimit, loadLimit, profile.bankV)
        } catch (_: Exception) { null }
        return report.takeIf { ProductAnalysis.allowed() && configuration(SystemProfile.current()) == key }
    }
}

/** Item 1: replay of saved history through the unified planner. Off the main thread; one day of minutes in memory at a time. */
object PlanReplayRepository {
    const val DUSK_HOUR = 18; const val DAWN_HOUR = 6

    fun analyze(now: Long = System.currentTimeMillis(), days: Int = 60): PlanReplayReport? {
        if (!ProductAnalysis.allowed() || days !in 8..365) return null
        val profile = SystemProfile.current()
        val bank = profile.bankWh.takeIf { it > 0 } ?: return null
        val list = days(now, days) ?: return null
        return PlanReplay.run(list, bank, Policy(pvMinV = profile.pvMinV, reservePct = profile.reservePct)).takeIf { ProductAnalysis.allowed() }
    }

    /** The replayable days (each built only from that day's and night's own measurements). Off the main thread. */
    fun days(now: Long, days: Int): List<ReplayDay>? {
        val db = History.meterDatabase() ?: return null
        val zone = MeterAccounting.zone
        val through = MeterAccounting.date(now).minusDays(2)          // the last night must have ended and its next day too
        val list = (0 until days).map { through.minusDays((days - 1 - it).toLong()) }.map { date ->
            fun minute(d: java.time.LocalDate, h: Int) = d.atTime(h, 0).atZone(zone).toEpochSecond() / 60
            val dayRows = History.trusted(db, minute(date, 0), minute(date.plusDays(1), 0))
            val harvest = if (dayRows.count { it.pvW != null } >= 1440 * 0.9) dayRows.sumOf { it.pvW ?: 0.0 } / 60_000.0 else null
            val duskMin = minute(date, DUSK_HOUR)
            val dusk = dayRows.filter { kotlin.math.abs(it.minute - duskMin) <= 15 && it.reportedSoc != null }.minByOrNull { kotlin.math.abs(it.minute - duskMin) }?.reportedSoc
            val nightRows = History.trusted(db, duskMin, minute(date.plusDays(1), DAWN_HOUR))
            val span = (DAWN_HOUR + 24 - DUSK_HOUR) * 60
            val night = if (nightRows.count { it.loadW != null } >= span * 0.9) nightRows.sumOf { it.loadW ?: 0.0 } / 60_000.0 else null
            ReplayDay(date, night, harvest, dusk?.takeIf { it in 0.0..100.0 })
        }
        return list
    }
}
