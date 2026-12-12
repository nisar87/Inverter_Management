package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.core.Backup
import pk.nisar.solarmaster.data.DayUsage

class BackupTest {
    private val d = DayUsage("2026-12-01", 10.5, 4.0, 2.0, 6.0, 3.0, 9.0, 3100.0, 2500.0)

    @Test fun csvHasHeaderAndRows() {
        val lines = Backup.csv(listOf(d)).trim().lines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("date,solar_units"))
        assertTrue(lines[1].startsWith("2026-12-01,10.500,"))
        assertTrue(lines[1].endsWith(",5.000"))   // grid units = gridLoad 3 + gridBatt 2
    }

    @Test fun roundTrip() {
        val prefs = mapOf<String, Any?>("limit" to 150f, "pump_month" to 18f, "live" to true, "reading_day" to 28, "name_a" to "Meter A", "t" to 5L)
        val dec = Backup.decode(Backup.encode(prefs, listOf(d)))!!
        assertEquals(150f, dec.prefs["limit"]); assertEquals(true, dec.prefs["live"]); assertEquals(28, dec.prefs["reading_day"])
        assertEquals("Meter A", dec.prefs["name_a"]); assertNull(dec.prefs["t"])
        assertEquals(listOf(d), dec.days)
    }

    @Test fun volatileAndSecretLikeKeysAreLeftOut() {
        val enc = Backup.encode(mapOf("act_grid" to true, "snooze_x" to 5L, "pin_fails" to 3, "days" to "{}", "limit" to 150f), emptyList())
        val dec = Backup.decode(enc)!!
        assertEquals(setOf("limit"), dec.prefs.keys)
        assertFalse(Backup.includePref("paused_until"))
        assertFalse(Backup.includePref("auto_on"))
        assertFalse(Backup.includePref("tuner_apply"))
        assertFalse(Backup.includePref("auto_t_batt_grid"))
    }

    @Test fun unknownAndMalformedKeysAreRejectedInBothDirections() {
        val prefs = mapOf("future_secret" to "fixture", "api_key" to "fixture",
            "load_generation" to "sample", "poll_sec" to "60", "rate" to Float.NaN)
        assertTrue(Backup.decode(Backup.encode(prefs, emptyList()))!!.prefs.isEmpty())
        val f = 31.toChar()
        val raw = listOf(Backup.HEADER, "P${f}api_key${f}S${f}fixture",
            "P${f}poll_sec${f}S${f}60", "P${f}reading_day${f}I${f}55")
        assertTrue(Backup.decode(raw.joinToString("\n"))!!.prefs.isEmpty())
    }

    @Test fun rejectsOtherFiles() {
        assertNull(Backup.decode("hello"))
        assertNull(Backup.decode(""))
        assertNotNull(Backup.decode(Backup.HEADER + "\n"))
    }

    @Test fun aKeepOnOrKeepOffHoldTravelsWithABackupButNothingElseDoes() {
        assertTrue(Backup.includePref("intent_mode"))
        assertTrue(Backup.portableValue("intent_mode", "KEEP_OFF"))
        assertFalse(Backup.portableValue("intent_mode", "SOMETHING_ELSE"))
        assertFalse(Backup.portableValue("intent_mode", 3))
    }
}
