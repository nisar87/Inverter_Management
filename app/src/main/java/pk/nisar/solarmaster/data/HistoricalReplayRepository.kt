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
