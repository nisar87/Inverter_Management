package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.data.SharedAlerts

/** GAP-04: an alert firing has one stable id, and only well-formed alerts from the installation are accepted. */
class SharedAlertsTest {
    @Test fun oneFiringHasOneStableIdWhateverTheRetry() {
        val t = 1_765_346_400_000L
        assertEquals(SharedAlerts.idFor("batt_pct", t), SharedAlerts.idFor("batt_pct", t + 30_000))
        assertNotEquals(SharedAlerts.idFor("batt_pct", t), SharedAlerts.idFor("batt_pct", t + 60_000))
        assertTrue(Regex("^[A-Za-z0-9_-]{1,64}$").matches(SharedAlerts.idFor("Batt Pct!", t)))
    }

    @Test fun onlyWellFormedAlertsAreAccepted() {
        val ok = JSONObject().put("alertId", "batt_pct-29422440").put("rule", "batt_pct").put("state", "raised").put("atMs", 1L).put("title", "t").put("text", "x")
        assertNotNull(SharedAlerts.Alert.parse(ok))
        assertNull(SharedAlerts.Alert.parse(JSONObject(ok.toString()).put("state", "other")))
        assertNull(SharedAlerts.Alert.parse(JSONObject(ok.toString()).put("rule", "Bad Rule")))
        assertNull(SharedAlerts.Alert.parse(JSONObject(ok.toString()).put("alertId", "x y")))
        assertNull(SharedAlerts.Alert.parse(JSONObject(ok.toString()).apply { remove("title") }))
        assertEquals(ok.toString(), SharedAlerts.Alert.parse(ok)!!.json().toString())
    }

    @Test fun aFullOutboxDropsClearedNoticesAndOldAlertsButNeverARecentRaisedAlert() {
        val now = 10_000_000_000L
        fun a(i: Int, state: String, age: Long) = SharedAlerts.Alert("id-$i", "r", state, now - age, "t", "x", "auth")
        val recent = (1..SharedAlerts.OUTBOX_MAX).map { a(it, "raised", 1_000) }
        val list = listOf(a(-1, "cleared", 1_000), a(-2, "raised", 3 * 86_400_000L)) + recent
        val kept = SharedAlerts.trim(list, now)
        assertEquals(SharedAlerts.OUTBOX_MAX, kept.size)
        assertTrue("every recent raised alert is kept", kept.containsAll(recent))
    }
}
