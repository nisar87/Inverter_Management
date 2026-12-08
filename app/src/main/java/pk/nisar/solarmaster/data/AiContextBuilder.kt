package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.AiEvidence
import pk.nisar.solarmaster.core.DailyUse
import pk.nisar.solarmaster.core.OutlookRisk
import pk.nisar.solarmaster.data.db.MaintenanceRepository
import pk.nisar.solarmaster.data.db.MeterRepository
import java.time.LocalDate

/**
 * Collects the optional report context from what the app actually knows right now. Anything stale, unconfirmed or
 * uncertain is left out rather than guessed; nothing is estimated here.
 */
object AiContextBuilder {
    private const val FRESH_MS = 6 * 3_600_000L

    fun current(today: LocalDate, now: Long = System.currentTimeMillis(), wholeHouse: List<DailyUse> = emptyList()): AiEvidence.Context {
        val meters = try { MeterRepository.state.value } catch (e: Exception) { null }
        val active = meters?.active
        // A remaining allowance is described only for a confirmed selected meter whose counter was read recently.
        val fresh = meters?.lastCounterAt?.let { now - it in 0..FRESH_MS } == true
        val remaining = if (active != null && fresh) meters.allowances.getOrNull(active)?.remaining?.let { it / 100.0 } else null
        val other = if (active != null && fresh) meters.allowances.getOrNull(1 - active)?.remaining?.let { it / 100.0 } else null
        val change = if (active != null && fresh) meters.outlooks.getOrNull(active)?.risk?.let { it == OutlookRisk.CHANGE_SOON || it == OutlookRisk.EXCEEDED } else null
        val est = BatteryRepository.simulationEstimate(now)
        val minV = BatteryRepository.state.value.days.lastOrNull { it.date == today.minusDays(1) }?.minV
        val tomorrow = WeatherRepository.state.value.predictions.firstOrNull { it.date == today.plusDays(1) }
        val overdue = MaintenanceRepository.state.value.takeIf { it.loaded }?.plans?.any { it.due < today }
        return AiEvidence.Context(meterRemainingKwh = remaining, otherMeterRemainingKwh = other, batteryMinVolts = minV,
            reserveLowPct = est?.lowPct, reserveHighPct = est?.highPct,
            forecastTomorrowKwh = tomorrow?.let { it.harvestKwh ?: it.referenceKwh }, forecastLowKwh = tomorrow?.lowKwh, forecastHighKwh = tomorrow?.highKwh,
            meterChangeSuggested = change, maintenanceOverdue = overdue, forecastCalibrated = tomorrow?.let { it.harvestKwh != null && it.learnedDays >= 15 },
            wholeHouse = wholeHouse)
    }
}
