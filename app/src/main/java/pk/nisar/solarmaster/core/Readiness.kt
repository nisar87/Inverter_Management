package pk.nisar.solarmaster.core

/**
 * FINAL-08 / FINAL-10: onboarding and readiness. Pure: what is set up, what the app is still learning on its own, the ONE next
 * thing the owner should do, and why a feature is not available yet. Routine work (identities, weather, learning, sync) happens
 * automatically and is shown as "learning", never as a task for the owner. Commissioning of real switching is never part of this:
 * the app runs in simulation and the readiness list says so.
 */
enum class StepState { DONE, ACTION, LEARNING, OPTIONAL, BLOCKED }
enum class Step(val title: String) {
    INVERTER("Inverter readings"), BREAKER("Grid breaker readings (Tuya)"), LOCATION("Location for solar forecasts"),
    EQUIPMENT("Equipment and history review"), METERS("Both electricity meters"), BILLS("Bills for both meters"),
    RECONCILE("Meter reading reconciliation"), PAIRING("Second phone (optional)"), BATTERY("Battery learning"),
    MAINTENANCE("Maintenance baseline"), SOLAR("Solar learning"), OPERATION("Operating mode")
}
data class StepStatus(val step: Step, val state: StepState, val detail: String, val action: String? = null)

data class ReadinessInputs(
    val member: Boolean, val controller: Boolean, val linked: Boolean,
    val inverterConfigured: Boolean, val inverterFresh: Boolean,
    val breakerConfigured: Boolean, val breakerFresh: Boolean,
    val locationConfirmed: Boolean,
    val inverterIdentity: Boolean, val unverifiedHistorySources: Int, val equipmentBookHasInverter: Boolean,
    val meterBaselines: List<Boolean>, val billsPerMeter: List<Int>, val reconciliationNeeded: List<Boolean>,
    val batteryAnchored: Boolean, val qualifiedNights: Int, val nightsNeeded: Int,
    val maintenanceUnrecorded: Int, val solarLearnedDays: Int, val solarDaysNeeded: Int,
    /** LAI-05: a replaced battery whose chemistry changed or whose manufacturer limits are not confirmed. */
    val batteryValidationNeeded: Boolean = false,
)

object Readiness {
    fun evaluate(i: ReadinessInputs): List<StepStatus> {
        val viewer = i.member && !i.controller
        fun ownerOrController(s: StepStatus) = if (viewer && s.state == StepState.ACTION) s.copy(state = StepState.BLOCKED,
            detail = s.detail + " The controller phone does this.", action = null) else s
        return listOf(
            when {
                i.inverterFresh -> StepStatus(Step.INVERTER, StepState.DONE, "Readings are arriving.")
                i.inverterConfigured -> StepStatus(Step.INVERTER, StepState.LEARNING, "Configured; waiting for the first fresh reading.")
                viewer -> StepStatus(Step.INVERTER, StepState.DONE, "This phone reads through the controller phone; it needs no inverter key.")
                else -> StepStatus(Step.INVERTER, StepState.ACTION, "No inverter connection yet.", "Enter the inverter API key in Settings.")
            },
            when {
                i.breakerFresh -> StepStatus(Step.BREAKER, StepState.DONE, "Breaker readings are arriving.")
                i.breakerConfigured -> StepStatus(Step.BREAKER, StepState.LEARNING, "Configured; waiting for a fresh reading.")
                viewer -> StepStatus(Step.BREAKER, StepState.DONE, "Shown from the controller phone.")
                else -> StepStatus(Step.BREAKER, StepState.ACTION, "Without the breaker the whole-house meter and pump checks are unavailable.",
                    "Enter the Tuya device id and key in Settings.")
            },
            if (i.locationConfirmed) StepStatus(Step.LOCATION, StepState.DONE, "Forecasts use your confirmed location.")
            else ownerOrController(StepStatus(Step.LOCATION, StepState.ACTION, "Solar forecasts and night planning need the site location.",
                "Confirm the location on the Forecast screen.")),
            when {
                !i.inverterIdentity -> StepStatus(Step.EQUIPMENT, StepState.LEARNING, "The inverter's identity is recorded automatically with the first reading.")
                i.unverifiedHistorySources > 0 -> ownerOrController(StepStatus(Step.EQUIPMENT, StepState.ACTION,
                    "${i.unverifiedHistorySources} imported or older history sources are not yet confirmed as this inverter's, so they are not used for learning.",
                    "Review history on the Equipment screen and confirm the dates that came from this inverter."))
                !i.equipmentBookHasInverter -> StepStatus(Step.EQUIPMENT, StepState.OPTIONAL, "Add the inverter, battery and panels to the equipment book for maintenance records.",
                    "Open the Equipment book.")
                else -> StepStatus(Step.EQUIPMENT, StepState.DONE, "Equipment identity and history are confirmed.")
            },
            (0..1).filter { !i.meterBaselines[it] }.let { missing ->
                if (missing.isEmpty()) StepStatus(Step.METERS, StepState.DONE, "Both meters have a starting reading.")
                else ownerOrController(StepStatus(Step.METERS, StepState.ACTION, "Meter budgets need a starting reading for ${if (missing.size == 2) "both meters" else "one meter"}.",
                    "Enter the current reading of each meter on the Meters screen."))
            },
            (0..1).filter { i.billsPerMeter[it] == 0 }.let { missing ->
                if (missing.isEmpty()) StepStatus(Step.BILLS, StepState.DONE, "Each meter has a confirmed bill.")
                else ownerOrController(StepStatus(Step.BILLS, StepState.ACTION, "Billing periods and costs are unavailable until each meter has its latest bill.",
                    "Add the latest bill for ${if (missing.size == 2) "each meter" else "the other meter"} (photo or by hand)."))
            },
            if (i.reconciliationNeeded.none { it }) StepStatus(Step.RECONCILE, StepState.DONE, "Meter readings agree with the bills.")
            else ownerOrController(StepStatus(Step.RECONCILE, StepState.ACTION, "A meter reading and its latest bill need to be lined up before the budget is trusted.",
                "Reconcile the meter reading on the Meters screen.")),
            if (i.linked) StepStatus(Step.PAIRING, StepState.DONE, if (i.controller) "This phone is the controller." else "Linked to your installation.")
            else StepStatus(Step.PAIRING, StepState.OPTIONAL, "Pair a second phone to see the same data there.", "Pair from Settings when you want it."),
            when {
                i.batteryValidationNeeded -> ownerOrController(StepStatus(Step.BATTERY, StepState.ACTION,
                    "The battery bank was replaced. Until its manufacturer limits are confirmed the plan uses a cautious share of its energy and gives no charging advice.",
                    "Confirm the new battery's specifications and limits in Settings."))
                i.batteryAnchored && i.qualifiedNights >= i.nightsNeeded -> StepStatus(Step.BATTERY, StepState.DONE, "Battery reserve and night demand are learned.")
                !i.batteryAnchored -> StepStatus(Step.BATTERY, StepState.LEARNING, "The battery level is learned at the next full charge; nothing to do.")
                else -> StepStatus(Step.BATTERY, StepState.LEARNING, "Learning night demand: ${i.qualifiedNights} of ${i.nightsNeeded} complete nights. Until then the plan keeps extra reserve.")
            },
            if (i.maintenanceUnrecorded == 0) StepStatus(Step.MAINTENANCE, StepState.DONE, "Every maintenance item has a recorded check.")
            else ownerOrController(StepStatus(Step.MAINTENANCE, StepState.ACTION, "${i.maintenanceUnrecorded} maintenance items have never been recorded, so reminders start from today.",
                "Record when each item was last checked on the Maintenance screen.")),
            if (i.solarLearnedDays >= i.solarDaysNeeded) StepStatus(Step.SOLAR, StepState.DONE, "Solar forecasts are calibrated to this site.")
            else StepStatus(Step.SOLAR, StepState.LEARNING, "Calibrating forecasts: ${i.solarLearnedDays} of ${i.solarDaysNeeded} measured days. Until then forecasts show the reference only."),
            StepStatus(Step.OPERATION, StepState.DONE, "Simulation: the app decides and records what it would do, and never switches the grid. " +
                "Real switching needs separate commissioning and approval."),
        )
    }

    /** The one action to show: the first step that needs the owner. Null when nothing does. */
    fun next(steps: List<StepStatus>): StepStatus? = steps.firstOrNull { it.state == StepState.ACTION }

    fun summary(steps: List<StepStatus>): String {
        val done = steps.count { it.state == StepState.DONE || it.state == StepState.OPTIONAL }
        val learning = steps.count { it.state == StepState.LEARNING }
        return "$done of ${steps.size} ready" + (if (learning > 0) ", $learning learning automatically" else "")
    }
}
