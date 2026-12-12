package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.io.IOException
import java.time.LocalDate

class ServerInsightsTest {
    private class Fake(val replies: Map<String, HttpReply> = emptyMap(), val fail: Boolean = false) : Transport {
        val calls = mutableListOf<Triple<String, String, String?>>()
        override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
            calls += Triple(method, path, jsonBody)
            if (fail) throw IOException("down")
            return replies[path] ?: HttpReply(404, "{}")
        }
    }
    private fun client(f: Fake, token: String? = "tok") = ServerInsightsClient(f, { token })
    private val today = LocalDate.of(2026, 12, 12)
    private val meterJson = """{"meterId":"B","used":150.5,"remaining":49.5,"level":"warn","daysLeftInPeriod":9,"lastReadingDate":"2026-12-11","reasons":[]}"""

    @Test fun parsesBackup() {
        assertEquals(BackupInfo("locked", null), ServerInfoParsing.backup("""{"state":"locked","lastSuccessAt":null}"""))
        assertEquals(1000L, ServerInfoParsing.backup("""{"state":"ok","lastSuccessAt":1000}""")!!.lastSuccessAt)
        assertEquals("unknown", ServerInfoParsing.backup("""{"state":"weird"}""")!!.state)
        assertNull(ServerInfoParsing.backup("not json"))
    }

    @Test fun parsesMeter() {
        val m = ServerInfoParsing.meter(meterJson)!!
        assertEquals("B", m.meterId); assertEquals(150.5, m.used!!, 0.0); assertEquals(49.5, m.remaining!!, 0.0)
        assertEquals("warn", m.level); assertEquals(9, m.daysLeft)
        val none = ServerInfoParsing.meter("""{"meterId":"B","used":null,"remaining":null,"level":"ok","daysLeftInPeriod":null,"lastReadingDate":null}""")!!
        assertNull(none.used); assertNull(none.lastReadingDate)
        assertNull(ServerInfoParsing.meter("""{"level":"bogus"}"""))
        assertNull(ServerInfoParsing.meter("[]"))
    }

    @Test fun parsesPlaybook() {
        assertEquals(0.4, ServerInfoParsing.playbook("""{"items":3,"aiNeed":{"score":0.4,"reasons":[]}}""")!!.aiNeed!!, 0.0)
        assertNull(ServerInfoParsing.playbook("""{"aiNeed":{"score":7}}""")!!.aiNeed)
        assertNull(ServerInfoParsing.playbook("""{"items":0}""")!!.aiNeed)
        assertNull(ServerInfoParsing.playbook("oops"))
    }

    @Test fun wordsAreShortAndPlain() {
        assertEquals("Not set up", ServerWords.unavailable(Fetch.NotSetUp))
        assertTrue(ServerWords.aiNeed(0.1).startsWith("Low")); assertTrue(ServerWords.aiNeed(0.5).startsWith("Medium")); assertTrue(ServerWords.aiNeed(0.9).startsWith("High"))
        assertEquals("Not known yet", ServerWords.aiNeed(null))
        assertEquals("Never", ServerWords.lastSeen(null, 5)); assertEquals("Just now", ServerWords.lastSeen(1000, 5000)); assertEquals("2 min ago", ServerWords.lastSeen(0, 130_000))
        assertEquals("49.5 units", ServerWords.units(49.5)); assertEquals("50 units", ServerWords.units(50.0))
    }

    @Test fun attentionHiddenWhenAllFine() {
        val ok = Fetch.Got(BackupInfo("ok", 1)); val m = Fetch.Got(ServerInfoParsing.meter("""{"meterId":"B","level":"watch"}""")!!)
        assertTrue(ServerAttention.lines(true, ServerState.CONNECTED, ok, m).isEmpty())
        assertTrue(ServerAttention.lines(true, ServerState.CONNECTED, Fetch.NotSetUp, Fetch.NotSetUp).isEmpty())
        assertTrue(ServerAttention.lines(true, ServerState.CONNECTED, null, null).isEmpty())
        assertTrue(ServerAttention.lines(true, ServerState.CONNECTED, Fetch.Got(BackupInfo("due", 1)), m).isEmpty())
    }

    @Test fun attentionNeverShownWhenNoServerIsLinked() {
        assertTrue(ServerAttention.lines(false, ServerState.UNREACHABLE, Fetch.Got(BackupInfo("failing", null)), null).isEmpty())
    }

    @Test fun attentionShownForServerBackupAndMeter() {
        assertEquals(listOf("Server not reachable."), ServerAttention.lines(true, ServerState.UNREACHABLE, null, null))
        assertEquals(listOf("Server data is old."), ServerAttention.lines(true, ServerState.STALE, null, null))
        assertEquals(listOf("Backup is locked. Unlock the server."), ServerAttention.lines(true, ServerState.CONNECTED, Fetch.Got(BackupInfo("locked", null)), null))
        assertEquals(listOf("Backup is failing."), ServerAttention.lines(true, ServerState.CONNECTED, Fetch.Got(BackupInfo("failing", null)), null))
        assertEquals(1, ServerAttention.lines(true, ServerState.CONNECTED, null, Fetch.Got(ServerInfoParsing.meter(meterJson)!!)).size)
        for (lv in listOf("warn", "critical", "over"))
            assertTrue(ServerAttention.needed(true, ServerState.CONNECTED, null, Fetch.Got(ServerInfoParsing.meter("""{"meterId":"B","level":"$lv"}""")!!)))
        assertEquals(3, ServerAttention.lines(true, ServerState.STALE, Fetch.Got(BackupInfo("locked", null)), Fetch.Got(ServerInfoParsing.meter(meterJson)!!)).size)
    }

    @Test fun readingValidation() {
        assertEquals(ReadingCheck.Ok("2026-12-12", 1234.5), MeterReadingInput.check(" 2026-12-12 ", "1,234.5", today))
        for ((d, r) in listOf("12/12/2026" to "5", "2026-13-01" to "5", "2026-02-30" to "5", "2026-12-13" to "5", "1999-01-01" to "5",
            "2026-12-12" to "", "2026-12-12" to "abc", "2026-12-12" to "-1", "2026-12-12" to "NaN", "2026-12-12" to "1e12"))
            assertTrue("$d $r", MeterReadingInput.check(d, r, today) is ReadingCheck.Bad)
    }

    @Test fun clientReadsAndTreats404AsNotSetUp() {
        val f = Fake(mapOf(ServerInsightsClient.METER_PATH to HttpReply(200, meterJson), ServerInsightsClient.BACKUP_PATH to HttpReply(200, """{"enabled":false,"state":"disabled"}""")))
        assertEquals("warn", (client(f).meter() as Fetch.Got<MeterInfo>).value.level)
        assertEquals(Fetch.NotSetUp, client(f).backup())
        assertEquals(Fetch.NotSetUp, client(f).playbook())
        assertEquals(Fetch.Unreachable, client(Fake(fail = true)).meter())
        assertEquals(Fetch.NotLinked, client(f, null).meter())
        assertEquals(Fetch.Unavailable("http_503"), client(Fake(mapOf(ServerInsightsClient.METER_PATH to HttpReply(503, "{}")))).meter())
        assertEquals(Fetch.Unavailable("bad_answer"), client(Fake(mapOf(ServerInsightsClient.METER_PATH to HttpReply(200, "[]")))).meter())
        assertTrue(f.calls.all { it.first == "GET" && it.third == null })
    }

    @Test fun readingPostOutcomes() {
        val f = Fake(mapOf(ServerInsightsClient.READING_PATH to HttpReply(200, """{"ok":true,"duplicate":false}""")))
        assertEquals(ReadingOutcome.Saved(false), client(f).sendReading("2026-12-12", 100.0))
        assertEquals("POST", f.calls[0].first); assertTrue(f.calls[0].third!!.contains("\"date\":\"2026-12-12\"")); assertTrue(f.calls[0].third!!.contains("\"reading\":100"))
        assertEquals(ReadingOutcome.Saved(true), ReadingParsing.outcome(200, """{"ok":true,"duplicate":true}"""))
        assertEquals(ReadingOutcome.NotSetUp, ReadingParsing.outcome(404, "{}"))
        val r = ReadingParsing.outcome(400, """{"error":"reading 5 is lower than the previous reading 9"}""") as ReadingOutcome.Refused
        assertEquals("Not saved. reading 5 is lower than the previous reading 9", r.text())
        assertTrue(ReadingParsing.outcome(400, "junk") is ReadingOutcome.Refused)
        assertTrue(ReadingParsing.outcome(500, "{}") is ReadingOutcome.Failed)
        assertEquals(1, f.calls.size)
        val down = Fake(fail = true)
        assertEquals(ReadingOutcome.Unreachable, client(down).sendReading("2026-12-12", 1.0)); assertEquals(1, down.calls.size)
        assertEquals(ReadingOutcome.NotLinked, client(f, "").sendReading("2026-12-12", 1.0))
    }
}
