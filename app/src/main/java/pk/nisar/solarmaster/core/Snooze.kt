package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.Store

/** Silences one alert rule for a while. The condition is still tracked; only the notification is held back. */
object Snooze {
    /** "grid_clear" style ids belong to their base rule. */
    private fun base(rule: String) = rule.removeSuffix("_clear")

    fun until(rule: String, now: Long = System.currentTimeMillis()): Long {
        val u = Store.l("snooze_${base(rule)}", 0)
        return if (u > now) u else 0
    }

    fun isSnoozed(rule: String, now: Long = System.currentTimeMillis()) = until(rule, now) > 0

    fun start(rule: String, minutes: Int) = Store.set("snooze_${base(rule)}", System.currentTimeMillis() + minutes * 60_000L)

    fun clear(rule: String) = Store.set("snooze_${base(rule)}", 0L)
}
