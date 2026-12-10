package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** AUD-01: one membership and authority rule for every decision entry point. A member is never standalone. */
class DecisionAuthorityTest {
    @Test fun aMemberWithoutAFreshServerConfirmationHasNoInstruction() {
        // Token lost, keystore failed, offline, revoked or mid-transfer: all reach the rule as "no fresh shared instruction".
        for (local in Intent.values()) assertNull(DecisionAuthority.intent(member = true, sharedConfirmed = null, local = local))
        assertEquals(Intent.KEEP_OFF, DecisionAuthority.intent(true, Intent.KEEP_OFF, Intent.AUTO))
    }

    @Test fun onlyANeverJoinedPhoneUsesItsOwnChoice() {
        assertEquals(Intent.KEEP_ON, DecisionAuthority.intent(false, null, Intent.KEEP_ON))
        assertEquals("a stale shared value cannot reach a standalone phone either", Intent.AUTO, DecisionAuthority.intent(false, Intent.KEEP_OFF, Intent.AUTO))
    }

    @Test fun aMemberDecidesOnlyAsTheFreshlyConfirmedController() {
        for (role in DeviceRole.values()) {
            assertEquals(role == DeviceRole.CONTROLLER, DecisionAuthority.mayDecide(member = true, workAllowed = true, role = role))
            assertFalse("no fresh work permission, no decision", DecisionAuthority.mayDecide(true, false, role))
        }
    }

    @Test fun aStandalonePhoneStillNeedsWorkingSecureStorage() {
        // workAllowed is false when secure storage failed or demo mode is on; the role is irrelevant without membership.
        assertTrue(DecisionAuthority.mayDecide(false, true, DeviceRole.UNLINKED))
        assertFalse(DecisionAuthority.mayDecide(false, false, DeviceRole.UNLINKED))
    }

    @Test fun everyRoleOtherThanControllerHoldsAMemberRegardlessOfItsLocalChoice() {
        // Process restart: the role starts OFFLINE until the server answers; the local preference never fills the gap.
        assertFalse(DecisionAuthority.mayDecide(true, true, DeviceRole.OFFLINE))
        assertNull(DecisionAuthority.intent(true, null, Intent.KEEP_ON))
    }
}
