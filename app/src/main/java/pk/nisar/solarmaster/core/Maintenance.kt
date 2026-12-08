package pk.nisar.solarmaster.core

import java.time.Instant
import java.time.LocalDate

/** These are conservative application scheduling defaults, NOT manufacturer service intervals. */
enum class MaintenanceTask(val title: String, val maxDays: Int, val instructions: String) {
    WATER("Battery water inspection", 7, "Check electrolyte only on serviceable flooded batteries, following the battery manual. Do not open sealed batteries. Record actual findings; the app cannot measure the water level."),
    FILTER("Inverter filter and vents", 30, "Inspect accessible filters and ventilation according to the inverter manual. Isolate equipment safely before maintenance; use a qualified technician for internal work."),
    PANELS("Solar panel cleanliness", 21, "Inspect for dust, dirt or damage from a safe location. Arrange safe cleaning when needed. Do not climb onto an unsafe roof or touch electrical connections."),
    TERMINALS("Battery connections", 30, "Look for corrosion, damage or signs of overheating without touching energized terminals. Have qualified personnel service connections."),
    VENTILATION("Equipment ventilation", 14, "Check that the surrounding area is clear and ventilated. Record unusual heat, noise or obstructions."),
    EQUIPMENT("Equipment condition review", 90, "Review equipment condition, service records and warranty dates. Record observations or technician recommendations.")
}
enum class MaintenanceOutcome(val title: String) {
    CHECKED("Checked — no issue found"), SERVICED("Maintenance completed"), ATTENTION("Issue found — still needs attention")
}
data class MaintenancePlan(val task: MaintenanceTask, val due: LocalDate, val interval: Int, val lastChecked: LocalDate?,
                           val outcome: MaintenanceOutcome?, val reason: String)
data class ChargeMinute(val minute: Long, val amps: Double?)
data class ChargeDay(val date: LocalDate, val ah: Double, val coveredMinutes: Int) {
    val usable: Boolean get() = coveredMinutes >= 1080 && ah.isFinite() && ah >= 0
}
data class ChargeTrend(val recentAhPerDay: Double, val earlierAhPerDay: Double) {
    fun unusuallyHigh(capacityAh: Double): Boolean =
        capacityAh.isFinite() && capacityAh > 0 && recentAhPerDay > earlierAhPerDay * 1.5 &&
            recentAhPerDay - earlierAhPerDay >= capacityAh * 0.10
}

/** Reminders use actual completion and observed trends. They never claim to know electrolyte level. */
object MaintenancePolicy {
    fun initial(task: MaintenanceTask, firstDue: LocalDate) =
        MaintenancePlan(task, firstDue, task.maxDays, null, null, "Initial inspection; no previous completion recorded")

    fun completed(previous: MaintenancePlan, today: LocalDate, outcome: MaintenanceOutcome): MaintenancePlan {
        val cap = previous.interval.coerceIn(1, previous.task.maxDays)
        val days = when (outcome) {
            MaintenanceOutcome.ATTENTION -> 0
            MaintenanceOutcome.SERVICED -> maxOf(1, cap / 2)
            MaintenanceOutcome.CHECKED -> cap
        }
        return previous.copy(due = today.plusDays(days.toLong()), lastChecked = today, outcome = outcome,
            reason = when (outcome) {
                MaintenanceOutcome.ATTENTION -> "Unresolved issue: follow-up remains due"
                MaintenanceOutcome.SERVICED -> "Earlier follow-up after recorded maintenance"
                MaintenanceOutcome.CHECKED -> "Scheduled from your actual inspection"
            })
    }

    fun interval(previous: MaintenancePlan, days: Int, today: LocalDate): MaintenancePlan {
        require(days in 1..previous.task.maxDays)
        // A configuration change may bring an inspection forward, never erase an overdue inspection.
        val earlier = previous.lastChecked?.plusDays(days.toLong()) ?: previous.due
        return previous.copy(interval = days, due = minOf(previous.due, earlier),
            reason = if (earlier.isBefore(previous.due)) "Shorter inspection interval" else previous.reason)
    }

    fun advanceForCharge(plan: MaintenancePlan, today: LocalDate, trend: ChargeTrend?, capacityAh: Double): MaintenancePlan {
        val last = plan.lastChecked ?: return plan
        if (plan.task != MaintenanceTask.WATER || trend == null || !trend.unusuallyHigh(capacityAh) ||
            today.isBefore(last.plusDays(4)) || !today.isBefore(plan.due)) return plan
        return plan.copy(due = today, reason = "Higher observed charging exposure; inspect earlier (not a water-level estimate)")
    }

    /** No interpolation across gaps or dates. Integrate consecutive known minute samples only. */
    fun chargeDays(samples: List<ChargeMinute>): List<ChargeDay> {
        val groups = samples.distinctBy { it.minute }.sortedBy { it.minute }.groupBy {
            Instant.ofEpochSecond(it.minute * 60).atZone(MeterAccounting.zone).toLocalDate()
        }
        return groups.map { (date, points) ->
            var ah = 0.0
            var minutes = 0
            for ((a, b) in points.zipWithNext()) {
                val x = a.amps; val y = b.amps
                if (b.minute - a.minute == 1L && x != null && y != null &&
                    x.isFinite() && y.isFinite() && x in 0.0..500.0 && y in 0.0..500.0) {
                    ah += (x + y) / 120.0
                    minutes++
                }
            }
            ChargeDay(date, ah, minutes)
        }.sortedBy { it.date }
    }

    /** Require the three immediately preceding days and at least five of seven reference days. */
    fun chargeTrend(days: List<ChargeDay>, today: LocalDate): ChargeTrend? {
        val byDate = days.filter { it.usable }.associateBy { it.date }
        val recent = (1L..3L).mapNotNull { byDate[today.minusDays(it)] }
        val previous = (4L..10L).mapNotNull { byDate[today.minusDays(it)] }
        if (recent.size != 3 || previous.size < 5) return null
        // Normalize for observed coverage, but only above the 75% threshold.
        fun mean(list: List<ChargeDay>) = list.map { it.ah * 1440.0 / it.coveredMinutes }.average()
        return ChargeTrend(mean(recent), mean(previous))
    }
}
