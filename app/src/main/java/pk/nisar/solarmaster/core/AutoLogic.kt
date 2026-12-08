package pk.nisar.solarmaster.core

/** What the automation looks at. */
data class AutoState(val battPct: Double, val gridOn: Boolean, val hour: Int)

/** A template changes one setting when [trigger] holds and puts it back when [restoreWhen] holds. Off by default. */
data class AutoTemplate(
    val id: String, val title: String, val desc: String, val key: String,
    val pick: (List<String>) -> String?, val trigger: (AutoState) -> Boolean, val restoreWhen: (AutoState) -> Boolean
)

sealed class AutoAction {
    data class Apply(val value: String, val previous: String) : AutoAction()
    data class Restore(val value: String) : AutoAction()
}

/**
 * Pure decision logic of the automation (no Android, no network) so every safety rule can be tested.
 * Charge voltages are never touched: only the settings named by the templates below can change.
 */
object AutoLogic {
    /** The only settings automation may ever send. Charge voltages and cut-offs are deliberately absent. */
    val allowedKeys = setOf("output_source_priority", "buzzer")

    val templates = listOf(
        AutoTemplate("batt_grid", "Low battery: use grid",
            "When the battery falls to 25% or less and grid is on, make the inverter take its load from the grid. Goes back when the battery reaches 60%.",
            "output_source_priority",
            { o -> o.firstOrNull { it.contains("utility", true) } },
            { it.battPct in 1.0..25.0 && it.gridOn },
            { it.battPct >= 60.0 || !it.gridOn }),
        AutoTemplate("night_buzzer", "Quiet at night",
            "Switch the inverter buzzer off from 22:00 to 06:00 and back on in the morning.",
            "buzzer",
            { o -> o.firstOrNull { it.equals("disable", true) || it.equals("off", true) } },
            { it.hour >= 22 || it.hour < 6 },
            { it.hour in 6..21 }),
    )

    /**
     * [current] is the value the inverter has now, [saved] the value kept before this automation changed it (or null).
     * Returns the one change to make, or null.
     */
    fun decide(t: AutoTemplate, st: AutoState, options: List<String>, current: String, saved: String?): AutoAction? {
        if (t.key !in allowedKeys) return null
        if (t.trigger(st)) {
            val target = t.pick(options) ?: return null
            return if (current != target) AutoAction.Apply(target, current) else null
        }
        if (t.restoreWhen(st) && saved != null && saved != current && saved in options) return AutoAction.Restore(saved)
        return null
    }

    /** Could this template want to act? Cheap check done before spending a request on reading the settings. */
    fun mayAct(t: AutoTemplate, st: AutoState, hasSaved: Boolean) = t.trigger(st) || (hasSaved && t.restoreWhen(st))

    /** Daily and spacing limits. [changesToday] counts real changes, not dry runs. */
    fun allowed(now: Long, changesToday: Int, lastChange: Long, maxPerDay: Int, minGapMin: Int): Boolean =
        changesToday < maxPerDay && now - lastChange >= minGapMin * 60_000L
}
