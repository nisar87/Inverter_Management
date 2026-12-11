package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** FINAL-08: one next action at a time, learning is never a task, viewers are never asked for owner work, simulation is stated. */
class ReadinessTest {
    private fun inputs(member: Boolean = false, controller: Boolean = false) = ReadinessInputs(member, controller, member, inverterConfigured = false, inverterFresh = false,
        breakerConfigured = false, breakerFresh = false, locationConfirmed = false, inverterIdentity = false, unverifiedHistorySources = 0, equipmentBookHasInverter = false,
        meterBaselines = listOf(false, false), billsPerMeter = listOf(0, 0), reconciliationNeeded = listOf(false, false), batteryAnchored = false,
        qualifiedNights = 0, nightsNeeded = 7, maintenanceUnrecorded = 3, solarLearnedDays = 0, solarDaysNeeded = 15)

    @Test fun aNewStandalonePhoneIsAskedForOneThingFirstTheInverter() {
        val s = Readiness.evaluate(inputs())
        assertEquals(Step.INVERTER, Readiness.next(s)!!.step)
        assertEquals(StepState.LEARNING, s.first { it.step == Step.BATTERY }.state)
        assertEquals(StepState.LEARNING, s.first { it.step == Step.SOLAR }.state)
        assertTrue(s.first { it.step == Step.OPERATION }.detail.contains("never switches"))
    }

    @Test fun aViewerIsNeverAskedForTheOwnersWork() {
        val s = Readiness.evaluate(inputs(member = true, controller = false))
        assertNull(Readiness.next(s))
        assertTrue(s.filter { it.step in setOf(Step.METERS, Step.BILLS, Step.MAINTENANCE, Step.LOCATION) }.all { it.state == StepState.BLOCKED && it.action == null })
    }

    @Test fun whenEverythingIsDoneNothingIsAskedAndLearningProgressIsExplained() {
        val i = inputs().copy(inverterConfigured = true, inverterFresh = true, breakerConfigured = true, breakerFresh = true, locationConfirmed = true, inverterIdentity = true,
            equipmentBookHasInverter = true, meterBaselines = listOf(true, true), billsPerMeter = listOf(1, 1), batteryAnchored = true, qualifiedNights = 3,
            maintenanceUnrecorded = 0, solarLearnedDays = 20)
        val s = Readiness.evaluate(i)
        assertNull(Readiness.next(s))
        assertTrue(s.first { it.step == Step.BATTERY }.detail.contains("3 of 7"))
        assertEquals("11 of 12 ready, 1 learning automatically", Readiness.summary(s))
    }
}
