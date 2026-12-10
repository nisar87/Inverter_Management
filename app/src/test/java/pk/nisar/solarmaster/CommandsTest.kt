package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Status

class CommandsTest {
    private fun status(stale: Boolean, fetched: Long): Status = Status(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
        0.0, 0.0, 0.0, 0.0, "", "", "", "", if (stale) 30 else 1, fetched)

    @Test fun automaticWritesNeedFreshData() {
        val now = 1_000_000_000L
        assertNotNull(Commands.gate(Source.AUTOMATION, null, now))
        assertNotNull(Commands.gate(Source.TUNER, status(true, now), now))
        assertNotNull(Commands.gate(Source.AUTOMATION, status(false, now - 11 * 60_000L), now))
        assertNotNull(Commands.gate(Source.AUTOMATION, status(false, now - 60_000L), now))
    }

    @Test fun allManualWritesNeedKnownFreshData() {
        assertNotNull(Commands.gate(Source.MANUAL, null, 1L, "output_source_priority", "SBU First"))
        assertNotNull(Commands.gate(Source.MANUAL, null, 1L, "battery_cut-off_volt", "21.0"))
        assertNotNull(Commands.gate(Source.MANUAL, status(true, 1L), 1L, "ac_charging_current", "10"))
        assertNull(Commands.gate(Source.MANUAL, status(false, 1L), 1L, "ac_charging_current", "10"))
    }

    @Test fun manualValueMustBeOfferedAndInsideTheProfile() {
        assertNotNull(Commands.gate(Source.MANUAL, null, 1L, "x", "9", listOf("1", "2")))
        assertNull(Commands.gate(Source.MANUAL, status(false, 1L), 1L, "x", "2", listOf("1", "2")))
        val p = SystemProfile()
        assertNotNull(Commands.gate(Source.MANUAL, status(false, 1L), 1L, "ac_charging_current", (p.maxChgA + 10).toString(), emptyList(), p))
    }

    @Test fun unreadableReportTimeIsStaleAndMissingFieldsBlockAutomation() {
        val unknownAge = Status(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0, "", "", "", "", -1, 1L)
        assertTrue(unknownAge.stale)
        assertNotNull(Commands.gate(Source.AUTOMATION, unknownAge, 1L))
        val missing = status(false, 1L).copy(missing = listOf("PV_Watt"))
        assertNotNull(Commands.gate(Source.TUNER, missing, 1L))
    }

    @Test fun unattendedWritesBlockedEvenWithFreshValidData() {
        val now = 1_000_000_000L
        val fresh = status(false, now)
        for (source in listOf(Source.AUTOMATION, Source.TUNER)) {
            assertEquals("Automatic inverter setting changes are disabled during commissioning",
                Commands.gate(source, fresh, now, "ac_charging_current", "10", listOf("10")))
        }
        assertNull(Commands.gate(Source.MANUAL, fresh, now, "ac_charging_current", "10", listOf("10")))
    }

    @Test fun cachedAndFutureFetchTimesAreBlocked() {
        val now = 1_000_000_000L
        val old = status(false, now - 4 * 60_000L)
        assertNotNull(Commands.gate(Source.MANUAL, old, now))
        assertNotNull(Commands.gate(Source.RESTORE, null, now))
        assertNotNull(Commands.gate(Source.RESTORE, status(false, now + 1), now))
        assertNull(Commands.gate(Source.RESTORE, status(false, now - 30_000L), now))
    }

    @Test fun journalLineSurvivesStorage() {
        val c = Cmd(5, 6, Source.TUNER, "k", "a b", "c", 2, CmdState.ACCEPTED, "note\nwith newline")
        val back = Commands.decode(Commands.encode(c))!!
        assertEquals("note with newline", back.note); assertEquals(Source.TUNER, back.source)
        assertNull(Commands.decode("junk"))
    }

    @Test fun confirmationUsesOperationIdAndExpectedPhaseAcrossRestart() {
        java.sql.DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            val st = db.createStatement()
            st.execute(pk.nisar.solarmaster.data.db.HistoryMigrations.V6_V7)
            val sql = "INSERT INTO inverter_operation(generation,time,source,setting,oldValue,requested,dataAge,state,note) VALUES('sample',1,'MANUAL','same','a','b',0,'ACCEPTED','')"
            st.execute(sql)
            st.execute(sql)
            fun confirm(id: Long) = db.prepareStatement(pk.nisar.solarmaster.data.db.OPERATION_TRANSITION).use {
                it.setString(1,"CONFIRMED"); it.setString(2,""); it.setLong(3,id); it.setString(4,"ACCEPTED")
                it.executeUpdate()
            }
            assertEquals(1,confirm(1))
            assertEquals(0,confirm(1))
            assertEquals(1,st.executeUpdate(pk.nisar.solarmaster.data.db.OPERATION_RECOVERY))
            assertEquals(0,confirm(2))
            assertEquals(0,st.executeUpdate(pk.nisar.solarmaster.data.db.OPERATION_RECOVERY))
        }
    }

    // --- AUD-03: durable record before lease or send; definitive "not sent" versus uncertain ---

    @Test fun onlyTheAppsOwnPreSendRefusalsCountAsDefinitelyNotSent() {
        fun ex(code: Int) = pk.nisar.solarmaster.data.ApiException(code, "x")
        for (code in listOf(-1, -2, -3, -4)) assertTrue(CommandOutcome.definitelyNotSent(ex(code)))
        for (code in listOf(200, 401, 403, 429, 500)) assertFalse("code $code may have reached the inverter", CommandOutcome.definitelyNotSent(ex(code)))
        assertFalse(CommandOutcome.definitelyNotSent(java.net.SocketTimeoutException()))
        assertFalse(CommandOutcome.definitelyNotSent(java.io.IOException("reset")))
        assertEquals("NOT_SENT", CommandOutcome.afterFailure("REQUESTED", ex(-1)))
        assertEquals("UNCONFIRMED", CommandOutcome.afterFailure("REQUESTED", java.net.SocketTimeoutException()))
        assertEquals("after the provider answered, nothing is definitive", "UNCONFIRMED", CommandOutcome.afterFailure("ACCEPTED", ex(-1)))
    }

    @Test fun aReviewIsEvidenceNotAConfirmation() {
        val n = CommandOutcome.reviewNote("30", "20")
        assertTrue(n.contains("showed 20")); assertTrue(n.contains("requested 30")); assertTrue(n.contains("Not counted as confirmed"))
        val n2 = CommandOutcome.reviewNote("30", "30")
        assertTrue("even a match is not promoted to confirmed", n2.contains("Not counted as confirmed"))
    }

    @Test fun recoveryMarksUnsentPreparationsNotSentAndEverythingLaterUncertain() {
        java.sql.DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            val st = db.createStatement()
            st.execute(pk.nisar.solarmaster.data.db.HistoryMigrations.V6_V7)
            pk.nisar.solarmaster.data.db.HistoryMigrations.V11_V12.forEach { st.execute(it) }
            for ((i, state) in listOf("PREPARED", "REQUESTED", "ACCEPTED", "CONFIRMED", "NOT_SENT", "BLOCKED", "REVIEWED").withIndex())
                st.execute("INSERT INTO inverter_operation(generation,time,source,setting,oldValue,requested,dataAge,state,note,opId,scope,authorityGen) " +
                    "VALUES('g',$i,'MANUAL','k','a','b',0,'$state','','op$i','standalone',NULL)")
            assertEquals(3, st.executeUpdate(pk.nisar.solarmaster.data.db.OPERATION_RECOVERY))
            val rs = st.executeQuery("SELECT opId,state,note FROM inverter_operation ORDER BY time")
            val got = ArrayList<Triple<String, String, String>>()
            while (rs.next()) got += Triple(rs.getString(1), rs.getString(2), rs.getString(3))
            assertEquals(listOf("NOT_SENT", "UNCONFIRMED", "UNCONFIRMED", "CONFIRMED", "NOT_SENT", "BLOCKED", "REVIEWED"), got.map { it.second })
            assertTrue(got[0].third.contains("Nothing was sent"))
            assertTrue("identity survives recovery", got.map { it.first } == (0..6).map { "op$it" })
            val pending = db.prepareStatement("SELECT COUNT(*) FROM inverter_operation WHERE setting=? AND state='UNCONFIRMED'").use {
                it.setString(1, "k"); it.executeQuery().let { r -> r.next(); r.getInt(1) }
            }
            assertEquals("two uncertain writes now block a new write of this setting until reviewed", 2, pending)
            assertEquals(0, st.executeUpdate(pk.nisar.solarmaster.data.db.OPERATION_RECOVERY))
        }
    }
}
