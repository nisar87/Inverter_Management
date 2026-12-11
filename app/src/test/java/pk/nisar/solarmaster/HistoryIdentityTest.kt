package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.HistoryMigrations
import java.sql.DriverManager

/** AUD-04: readings are bound to the equipment that produced them; unverified history never enters learning silently. */
class HistoryIdentityTest {
    private fun src(key: String, origin: SourceOrigin, epoch: Long = 1, c: Continuity = Continuity.VERIFIED, ref: String? = "r1", kind: String = "inverter") =
        HistorySource(key, kind, origin, epoch, c, ref)
    private val legacy = src("legacy-inverter", SourceOrigin.LEGACY, c = Continuity.UNVERIFIED, ref = null)

    @Test fun afterUpgradeOnlyTheFirstLiveSourceIsTrustedAndLegacyWaitsForTheOwner() {
        val first = HistoryIdentity.forLiveWrite(listOf(legacy), "inverter", null, "r1", 1)
        assertEquals("the first live source of an epoch is verified", HistoryIdentity.Decision.Create(true), first)
        val live = src("inverter-a", SourceOrigin.LIVE)
        assertEquals(listOf("inverter-a"), HistoryIdentity.trusted(listOf(legacy, live), "inverter", "inverter-a", 1))
        val confirmed = legacy.copy(continuity = Continuity.VERIFIED)
        assertEquals(setOf("inverter-a", "legacy-inverter"), HistoryIdentity.trusted(listOf(confirmed, live), "inverter", "inverter-a", 1).toSet())
    }

    @Test fun theSameCredentialKeepsWritingToTheSameSourceAcrossRestarts() {
        val live = src("inverter-a", SourceOrigin.LIVE)
        assertEquals(HistoryIdentity.Decision.Use("inverter-a"), HistoryIdentity.forLiveWrite(listOf(legacy, live), "inverter", "inverter-a", "r1", 1))
    }

    @Test fun aCredentialRotationStartsAProvisionalSourceThatIsNotMixedWithEarlierReadings() {
        val a = src("inverter-a", SourceOrigin.LIVE)
        assertEquals(HistoryIdentity.Decision.Create(false), HistoryIdentity.forLiveWrite(listOf(a), "inverter", "inverter-a", "r2", 1))
        val b = src("inverter-b", SourceOrigin.LIVE, c = Continuity.UNVERIFIED, ref = "r2")
        assertEquals("unconfirmed rotation: the new source stands alone", listOf("inverter-b"), HistoryIdentity.trusted(listOf(a, b), "inverter", "inverter-b", 1))
        assertEquals("owner confirmed the same inverter", setOf("inverter-a", "inverter-b"),
            HistoryIdentity.trusted(listOf(a, b.copy(continuity = Continuity.VERIFIED)), "inverter", "inverter-b", 1).toSet())
    }

    @Test fun aRecordedReplacementStartsANewEpochAndEarlierSourcesNeverCount() {
        val a = src("inverter-a", SourceOrigin.LIVE)
        val decision = HistoryIdentity.forLiveWrite(listOf(a), "inverter", null, "r1", 2)
        assertEquals("first live source of the new epoch, even with the same credential", HistoryIdentity.Decision.Create(true), decision)
        val c = src("inverter-c", SourceOrigin.LIVE, epoch = 2)
        assertEquals(listOf("inverter-c"), HistoryIdentity.trusted(listOf(a, c, legacy.copy(continuity = Continuity.VERIFIED)), "inverter", "inverter-c", 2))
    }

    @Test fun aControllerTransferIsNotAnIdentityEvent() {
        // Sources depend on equipment and credential, not on which phone polls: the same inputs give the same source.
        val a = src("inverter-a", SourceOrigin.LIVE)
        assertEquals(HistoryIdentity.Decision.Use("inverter-a"), HistoryIdentity.forLiveWrite(listOf(a), "inverter", "inverter-a", "r1", 1))
    }

    @Test fun importsAreTheirOwnUnverifiedSourceAndBreakerSourcesAreSeparate() {
        val live = src("inverter-a", SourceOrigin.LIVE)
        val imp = src("import-1", SourceOrigin.IMPORT, c = Continuity.UNVERIFIED, ref = null)
        val br = src("breaker-a", SourceOrigin.LIVE, kind = "breaker")
        assertEquals(listOf("inverter-a"), HistoryIdentity.trusted(listOf(live, imp, br), "inverter", "inverter-a", 1))
        assertEquals(listOf("breaker-a"), HistoryIdentity.trusted(listOf(live, imp, br), "breaker", "breaker-a", 1))
    }

    @Test fun theSameInstantFromSeveralTrustedSourcesKeepsTheMostDirectReading() {
        data class R(val t: Long, val o: SourceOrigin, val v: Int)
        val rows = listOf(R(2, SourceOrigin.LEGACY, 1), R(1, SourceOrigin.IMPORT, 2), R(1, SourceOrigin.LIVE, 3), R(1, SourceOrigin.LEGACY, 4), R(3, SourceOrigin.IMPORT, 5))
        assertEquals(listOf(3, 1, 5), HistoryIdentity.dedupe(rows, { it.t }, { it.o }).map { it.v })
    }

    @Test fun migrationKeepsEveryReadingUnderUnverifiedLegacySources() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            val st = c.createStatement()
            HistoryMigrations.V1_V2.forEach { st.execute(it) }
            HistoryMigrations.V2_V3.forEach { st.execute(it) }
            st.execute("INSERT INTO telemetry(minute,source,pvW,temps,mode,faultCode) VALUES(100,'import',900.0,'','L','0')")
            st.execute("INSERT INTO telemetry(minute,source,pvW,temps,mode,faultCode) VALUES(101,'live_verified_v3',950.0,'','L','0')")
            st.execute("INSERT INTO breaker(epochSec,quality,importRaw) VALUES(6000,'FRESH',82957)")
            HistoryMigrations.V12_V13.forEach { st.execute(it) }
            val rs = st.executeQuery("SELECT sourceKey,minute,source,pvW FROM telemetry ORDER BY minute")
            val rows = ArrayList<List<Any>>()
            while (rs.next()) rows += listOf(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getDouble(4))
            assertEquals(listOf(listOf("legacy-inverter", 100L, "import", 900.0), listOf("legacy-inverter", 101L, "live_verified_v3", 950.0)), rows)
            val b = st.executeQuery("SELECT sourceKey,importRaw FROM breaker"); assertTrue(b.next())
            assertEquals("legacy-breaker", b.getString(1)); assertEquals(82957L, b.getLong(2))
            val s = st.executeQuery("SELECT sourceKey,continuity,equipmentEpoch FROM history_source ORDER BY sourceKey")
            val srcs = ArrayList<String>(); while (s.next()) srcs += s.getString(1) + ":" + s.getString(2) + ":" + s.getLong(3)
            assertEquals(listOf("legacy-breaker:UNVERIFIED:1", "legacy-inverter:UNVERIFIED:1"), srcs)
            // Same minute, different equipment: both kept.
            st.execute("INSERT INTO telemetry(sourceKey,minute,source,pvW,temps,mode,faultCode) VALUES('inverter-x',100,'live_verified_v3',10.0,'','L','0')")
            val n = st.executeQuery("SELECT COUNT(*) FROM telemetry WHERE minute=100"); n.next(); assertEquals(2, n.getInt(1))
            val dup = runCatching { st.execute("INSERT INTO telemetry(sourceKey,minute,source,temps,mode,faultCode) VALUES('inverter-x',100,'live_verified_v3','','L','0')") }
            assertTrue("the same source and minute is still stored once", dup.isFailure)
        }
    }
}
