package pk.nisar.solarmaster.core

/**
 * GAP-09 / AUD-09: one decision, one explanation. Built once per tick from the SAME snapshot and decision the engine used, so the
 * Home card can never disagree with the engine: the action, the main reason, and what would change it. Simulation wording only.
 */
data class DecisionBrief(val action: String, val reason: String, val whatWouldChange: String, val codes: List<String>, val atMs: Long,
                         /** FINAL-01: the plan's chosen strategy and why, from the same context. */
                         val plan: String? = null)

object DecisionBriefs {
    private fun primary(d: Decision): String =
        d.reasons.firstOrNull { it.startsWith("IL_") && it.removePrefix("IL_") in CommandInterlocks.SAFETY }
            ?: d.reasons.firstOrNull { it.startsWith("IL_") }
            ?: d.reasons.firstOrNull { it != "INTERLOCK" && it !in setOf("MANUAL_ON", "MANUAL_OFF") }
            ?: d.reasons.firstOrNull() ?: "UNKNOWN"

    fun build(d: Decision, s: Snapshot, intent: Intent, p: Policy, atMs: Long, plan: IntelligencePlan? = null): DecisionBrief {
        val action = when (d.action) {
            Action.REQUEST_ON -> "Would turn the grid on"
            Action.REQUEST_OFF -> "Would turn the grid off and run on solar and battery"
            Action.ALERT_ONLY -> "Needs your attention; nothing would be switched"
            Action.HOLD -> "Keep things as they are"
        } + if (!d.actuate) " (simulation)" else ""
        val code = primary(d)
        val reason = Reasons.explain(code)
        val need = maxOf(p.reservePct, s.reserveRequiredPct ?: 0.0)
        val change = when (code.removePrefix("IL_")) {
            "DATA_STALE", "BREAKER_STATE_UNKNOWN", "FAULT_STATE_UNKNOWN", "PREPAID_STATE_UNKNOWN" -> "A fresh reading from the inverter and the breaker."
            "SOLAR_NOT_SUFFICIENT" -> "Solar above ${p.solarOffW.toInt()} W and above the house load."
            "WAITING_FOR_STABLE_SUN" -> "Solar staying strong for ${p.dwellMin} minutes in a row."
            "RESERVE_LOW", "RESERVE_UNKNOWN", "RESERVE_UNCERTAIN" -> "A battery reserve of at least ${need.toInt()} % that the app can trust."
            "RUNWAY_SHORT", "RUNWAY_UNKNOWN" -> "A battery able to carry the present load for at least ${p.minRunwayMin / 60} hours."
            "DWELL" -> "Time: the grid changed a few minutes ago; at least ${p.dwellMin} minutes must pass."
            "DWELL_UNKNOWN", "TRANSITION_STATE_UNKNOWN" -> "The app watching the breaker long enough to know its recent changes."
            "TRANSITION_LIMIT" -> "Fewer than ${p.maxTransitionsPerHour} grid changes in the last hour."
            "METER_LOCKED" -> "A new billing period, a confirmed meter reading, or a budget exception you open for Keep ON."
            "MOTOR_RESTART_UNVERIFIED", "RECOVERY_NOT_COMMISSIONED" -> "Commissioning by a qualified electrician (a separate, owner-approved step)."
            "EXTERNAL_LOAD_UNKNOWN", "HEAVY_LOAD_ACTIVE" -> "The grid-only load (such as the pump) known to be off."
            "CLOCK_UNTRUSTED" -> "The phone's clock holding steady for a while."
            "UNRESOLVED_COMMAND", "COMMAND_STATE_UNKNOWN" -> "Reviewing the earlier breaker command that was never confirmed."
            "AUTHORITY_NOT_CURRENT", "NOT_CONTROLLER", "LINK_NOT_CONFIRMED" -> "This phone being the confirmed master, with the server reachable."
            else -> if (code.startsWith("OPEN_CAUSE_") || code.startsWith("IL_OPEN_CAUSE_")) "You checking why the breaker opened. The app never closes it after an unexplained opening."
                else if (code.contains("PUMP_EVIDENCE")) "Clear evidence that the pump is not running."
                else when (intent) {
                    Intent.AUTO -> "Sun, battery or meter conditions changing."
                    Intent.KEEP_ON, Intent.KEEP_OFF -> "Choosing Auto, or the conditions above changing."
                }
        }
        val planText = plan?.let { pl -> val name = when (pl.chosen) {
            Strategy.GRID_ON -> "keep the grid on"; Strategy.SOLAR_BATTERY_THROUGH_NIGHT -> "run on solar and battery through the night"
            Strategy.SOLAR_BATTERY_THEN_GRID -> "use the battery down to the safe reserve, then the grid"; null -> "no plan" }
            "Tonight's plan: $name. ${pl.why} Safe reserve tonight: ${pl.requiredReservePct.toInt()} %." }
        return DecisionBrief(action, reason, change, d.reasons, atMs, planText)
    }
}
