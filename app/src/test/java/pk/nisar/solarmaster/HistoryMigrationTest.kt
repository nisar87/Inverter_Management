package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.data.db.HistoryMigrations
import java.sql.DriverManager

/** Runs the real version 1 to 2 migration statements on a real SQLite database that already holds version 1 data. */
class HistoryMigrationTest {
    // CREATE statements exactly as Room generated them in CI for schema version 2 (table name filled in).
    private val roomSql = mapOf(
        "telemetry" to "CREATE TABLE IF NOT EXISTS `telemetry` (`minute` INTEGER NOT NULL, `source` TEXT NOT NULL, `acV` REAL, `acHz` REAL, `outV` REAL, `loadVA` REAL, `loadW` REAL, `loadPct` REAL, `battV` REAL, `chargeA` REAL, `dischargeA` REAL, `reportedSoc` REAL, `pvV` REAL, `pvW` REAL, `temps` TEXT NOT NULL, `mode` TEXT NOT NULL, `faultCode` TEXT NOT NULL, PRIMARY KEY(`minute`))",
        "breaker" to "CREATE TABLE IF NOT EXISTS `breaker` (`epochSec` INTEGER NOT NULL, `importRaw` INTEGER, `closed` INTEGER, `watts` REAL, `volts` REAL, `amps` REAL, `powerFactor` REAL, `faultBits` INTEGER, `prepaidDeci` INTEGER, `quality` TEXT NOT NULL, PRIMARY KEY(`epochSec`))",
        "decision" to "CREATE TABLE IF NOT EXISTS `decision` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `time` INTEGER NOT NULL, `intent` TEXT NOT NULL, `action` TEXT NOT NULL, `reasons` TEXT NOT NULL, `actuate` INTEGER NOT NULL, `commissioning` TEXT NOT NULL, `inputs` TEXT NOT NULL)"
    )

    @Test fun migrationMatchesRoomAndKeepsOldData() {
        assertEquals(roomSql.values.toSet(), HistoryMigrations.V1_V2.toSet())
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            val st = c.createStatement()
            st.execute("CREATE TABLE IF NOT EXISTS `day_usage` (`date` TEXT NOT NULL, `pv` REAL NOT NULL, `pvBatt` REAL NOT NULL, `gridBatt` REAL NOT NULL, `battLoad` REAL NOT NULL, `gridLoad` REAL NOT NULL, `outLoad` REAL NOT NULL, `peakPv` REAL NOT NULL, `peakLoad` REAL NOT NULL, PRIMARY KEY(`date`))")
            st.execute("INSERT INTO day_usage VALUES ('2026-11-29', 12.5, 1, 2, 3, 4, 5, 6, 7)")
            for (q in HistoryMigrations.V1_V2) st.execute(q)
            val rs = st.executeQuery("SELECT pv FROM day_usage WHERE date = '2026-11-29'")
            assertTrue(rs.next()); assertEquals(12.5, rs.getDouble(1), 0.0)
            val names = mutableSetOf<String>()
            val t = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'")
            while (t.next()) names.add(t.getString(1))
            assertTrue(names.containsAll(listOf("day_usage", "telemetry", "breaker", "decision")))
            // Running it twice is harmless.
            for (q in HistoryMigrations.V1_V2) st.execute(q)
        }
    }

    @Test fun migrationToV3PreservesV2AndKeepsFullMeterJournal() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            val st = c.createStatement()
            HistoryMigrations.V1_V2.forEach { st.execute(it) }
            st.execute("INSERT INTO breaker(epochSec,quality,importRaw) VALUES (100,'FRESH',123)")
            HistoryMigrations.V2_V3.forEach { st.execute(it) }
            st.execute("INSERT INTO meter_journal(atMs,kind,meter,value,generation,periodStart,uncertainty) VALUES (1,'selection',0,0,0,'',0)")
            c.autoCommit = false
            c.prepareStatement("INSERT INTO meter_journal(atMs,kind,meter,value,generation,periodStart,uncertainty) VALUES (?,'observation',0,?,1,'',0)").use { ins ->
                for (i in 1..7000) { ins.setInt(1,i+1); ins.setInt(2,i); ins.addBatch() }
                ins.executeBatch()
            }
            c.commit()
            st.executeQuery("SELECT COUNT(*) FROM meter_journal").use { rs -> assertTrue(rs.next()); assertEquals(7001, rs.getInt(1)) }
            st.executeQuery("SELECT importRaw FROM breaker").use { rs -> assertTrue(rs.next()); assertEquals(123, rs.getInt(1)) }
        }
    }

    @Test fun maintenanceMigrationKeepsMeterHistoryAndInspectionRecords() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            val st = c.createStatement()
            HistoryMigrations.V2_V3.forEach { st.execute(it) }
            st.execute("INSERT INTO meter_journal(atMs,kind,meter,value,generation,periodStart,uncertainty) VALUES (1,'observation',0,100,1,'',0)")
            HistoryMigrations.V3_V4.forEach { st.execute(it) }
            st.execute("INSERT INTO maintenance_event(task,atMs,kind,dueDate,intervalDays,lastChecked,outcome,reason,note,profile) VALUES ('WATER',100,'inspection','2026-12-17',7,'2026-12-10','CHECKED','actual inspection','','battery')")
            st.executeQuery("SELECT value FROM meter_journal").use { rs -> assertTrue(rs.next()); assertEquals(100,rs.getInt(1)) }
            st.executeQuery("SELECT lastChecked FROM maintenance_event").use { rs -> assertTrue(rs.next()); assertEquals("2026-12-10",rs.getString(1)) }
        }
    }

    @Test fun loadMigrationPreservesLegacyAndSeparatesConfigurationGenerations() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { st ->
                (HistoryMigrations.V1_V2 + HistoryMigrations.V2_V3 + HistoryMigrations.V3_V4).forEach { st.execute(it) }
                st.execute("INSERT INTO breaker(epochSec,quality) VALUES(100,'UNKNOWN')")
                HistoryMigrations.V4_V5.forEach { st.execute(it) }
                fun count(table: String) = st.executeQuery("SELECT count(*) FROM $table").use { it.next(); it.getInt(1) }
                assertEquals(1, count("breaker"))
                assertEquals(0, count("load_sample"))
                fun record(source: String) = st.executeUpdate("INSERT OR IGNORE INTO load_sample(source,atMs,localHour,quality) VALUES('$source',100,12,'UNKNOWN')")
                assertEquals(1, record("first"))
                assertEquals(0, record("first"))
                assertEquals(1, record("replacement"))
                assertEquals(2, count("load_sample"))
            }
        }
    }

    @Test fun billIdentityMigrationPreservesExistingBillsAndEnforcesUniqueAccounts() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            val st=c.createStatement()
            HistoryMigrations.V8_V9.forEach{st.execute(it)}
            st.execute("INSERT INTO confirmed_bill(meter,revision,savedAt,provenance,readingDate,units,amount,classification) VALUES(1,1,100,'confirmed_entry','2026-11-01',100,200,'Unknown')")
            HistoryMigrations.V9_V10.forEach{st.execute(it)}
            st.execute("INSERT INTO bill_meter_identity VALUES(0,'consumer','reference','serial','1234','5678',100)")
            assertTrue(runCatching{st.execute("INSERT INTO bill_meter_identity VALUES(1,'consumer','reference2','serial2','1234','5679',100)")}.isFailure)
            st.executeQuery("SELECT meter,units FROM confirmed_bill").use{assertTrue(it.next());assertEquals(1,it.getInt(1));assertEquals(100,it.getInt(2))}
        }
    }

    @Test fun equipmentBookMigrationPreservesMeterIdentityAndRetiredRecords() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use{c->
            val st=c.createStatement()
            st.execute("PRAGMA foreign_keys=ON")
            HistoryMigrations.V9_V10.forEach{st.execute(it)}
            st.execute("INSERT INTO bill_meter_identity VALUES(0,'consumer','reference','serial','1234','5678',100)")
            HistoryMigrations.V10_V11.forEach{st.execute(it)}
            st.execute("INSERT INTO equipment_asset(assetId,kind,activeKind,label,createdAt,revision) VALUES('old','BATTERY','BATTERY','Old bank',100,1)")
            st.execute("INSERT INTO equipment_record(id,assetId,type,date,note,recordedAt) VALUES('issue','old','ISSUE','2026-12-01','Observed issue',100)")
            assertTrue(runCatching{st.execute("INSERT INTO equipment_asset(assetId,kind,activeKind,label,createdAt,revision) VALUES('new','BATTERY','BATTERY','New bank',200,1)")}.isFailure)
            st.execute("UPDATE equipment_asset SET activeKind=NULL,retiredOn='2026-12-09',replacedById='new' WHERE assetId='old'")
            st.execute("INSERT INTO equipment_asset(assetId,kind,activeKind,label,createdAt,revision) VALUES('new','BATTERY','BATTERY','New bank',200,1)")
            assertTrue(runCatching{st.execute("DELETE FROM equipment_asset WHERE assetId='old'")}.isFailure)
            st.executeQuery("SELECT COUNT(*) FROM equipment_record WHERE assetId='old'").use{assertTrue(it.next());assertEquals(1,it.getInt(1))}
            st.executeQuery("SELECT COUNT(*) FROM bill_meter_identity").use{assertTrue(it.next());assertEquals(1,it.getInt(1))}
        }
    }

    @Test fun sameMinuteIsStoredOnce() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            val st = c.createStatement()
            st.execute(HistoryMigrations.V1_V2[0])
            val ins = "INSERT OR IGNORE INTO telemetry (minute, source, temps, mode, faultCode) VALUES (100, 'import', '', 'L', '0')"
            assertEquals(1, st.executeUpdate(ins)); assertEquals(0, st.executeUpdate(ins))
        }
    }

    @Test fun operationIdentityMigrationKeepsEveryEarlierOperation() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            val st = c.createStatement()
            st.execute(HistoryMigrations.V6_V7)
            st.execute("INSERT INTO inverter_operation(generation,time,source,setting,oldValue,requested,dataAge,state,note) VALUES('g',1,'MANUAL','k','a','b',0,'CONFIRMED','')")
            HistoryMigrations.V11_V12.forEach { st.execute(it) }
            val rs = st.executeQuery("SELECT setting,state,opId,scope,authorityGen FROM inverter_operation")
            assertTrue(rs.next()); assertEquals("k", rs.getString(1)); assertEquals("CONFIRMED", rs.getString(2))
            assertNull("an earlier operation has no invented identity", rs.getString(3)); assertNull(rs.getString(4)); rs.getLong(5); assertTrue(rs.wasNull())
            val cols = mutableListOf<String>(); val info = st.executeQuery("PRAGMA table_info(inverter_operation)")
            while (info.next()) cols += info.getString("name")
            assertTrue(cols.containsAll(listOf("opId", "scope", "authorityGen")))
        }
    }
}
