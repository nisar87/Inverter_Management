package pk.nisar.solarmaster

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.data.db.*

/**
 * CP1-04: a migration that fails leaves the database exactly as it was (version and data), and nothing ever falls back to deleting
 * history: a failed or impossible upgrade is an error the app reports, never a fresh empty database.
 */
class MigrationFailureTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val all = with(HistoryMigrations) { arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7,
        MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, HistoryMigrations.MIGRATION_15_16, HistoryMigrations.MIGRATION_16_17) }
    private val day = "CREATE TABLE IF NOT EXISTS `day_usage` (`date` TEXT NOT NULL, `pv` REAL NOT NULL, `pvBatt` REAL NOT NULL, `gridBatt` REAL NOT NULL, " +
        "`battLoad` REAL NOT NULL, `gridLoad` REAL NOT NULL, `outLoad` REAL NOT NULL, `peakPv` REAL NOT NULL, `peakLoad` REAL NOT NULL, PRIMARY KEY(`date`))"

    private fun fixture(name: String, version: Int, prepare: (SQLiteDatabase) -> Unit) {
        ctx.deleteDatabase(name)
        ctx.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old -> old.execSQL(day); prepare(old); old.version = version }
    }
    private fun raw(name: String) = SQLiteDatabase.openDatabase(ctx.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READONLY)
    private fun tryOpen(name: String): Throwable? {
        val db = Room.databaseBuilder(ctx, HistoryDatabase::class.java, name).addMigrations(*all).build()
        return try { db.openHelper.writableDatabase; db.days().all(); null } catch (t: Throwable) { t } finally { db.close() }
    }

    @Test fun aStepThatFailsHalfwayRollsBackToTheOldVersionWithEveryRowKept() {
        val name = "migration-fails-midway.db"
        try {
            fixture(name, 12) { old ->
                with(HistoryMigrations) { (V1_V2 + V2_V3 + V3_V4 + V4_V5 + listOf(V5_V6, V6_V7) + V7_V8 + V8_V9 + V9_V10 + V10_V11 + V11_V12).forEach { old.execSQL(it) } }
                old.execSQL("INSERT INTO day_usage VALUES('2026-12-01',9.5,1,2,3,4,5,6,7)")
                old.execSQL("INSERT INTO telemetry(minute,source,pvW,temps,mode,faultCode) VALUES(100,'live_verified_v3',1234.0,'','L','0')")
                // A damaged store: the breaker table that step 12→13 rebuilds is missing, so the step fails after its first statements.
                old.execSQL("DROP TABLE breaker")
            }
            assertNotNull("the upgrade must fail, not succeed on a damaged store", tryOpen(name))
            raw(name).use { db ->
                assertEquals("the version is unchanged", 12, db.version)
                db.rawQuery("SELECT pv FROM day_usage WHERE date='2026-12-01'", null).use { assertTrue(it.moveToFirst()); assertEquals(9.5, it.getDouble(0), 0.0) }
                db.rawQuery("SELECT pvW FROM telemetry", null).use { assertTrue(it.moveToFirst()); assertEquals(1234.0, it.getDouble(0), 0.0) }
                db.rawQuery("SELECT count(*) FROM sqlite_master WHERE name='history_source'", null).use { it.moveToFirst(); assertEquals("nothing of the failed step remains", 0, it.getInt(0)) }
            }
            assertNotNull("a second attempt fails the same way; it never starts over empty", tryOpen(name))
            raw(name).use { db -> db.rawQuery("SELECT count(*) FROM day_usage", null).use { it.moveToFirst(); assertEquals(1, it.getInt(0)) } }
        } finally { ctx.deleteDatabase(name) }
    }

    @Test fun aDatabaseFromANewerAppIsNeverDowngradedByDeletion() {
        val name = "migration-newer.db"
        try {
            fixture(name, 99) { old -> old.execSQL("INSERT INTO day_usage VALUES('2026-12-02',7.0,1,2,3,4,5,6,7)") }
            assertNotNull(tryOpen(name))
            raw(name).use { db ->
                assertEquals(99, db.version)
                db.rawQuery("SELECT pv FROM day_usage", null).use { assertTrue(it.moveToFirst()); assertEquals(7.0, it.getDouble(0), 0.0) }
            }
        } finally { ctx.deleteDatabase(name) }
    }

    @Test fun aVersionWithNoMigrationPathFailsInsteadOfStartingEmpty() {
        val name = "migration-gap.db"
        try {
            fixture(name, 5) { old -> old.execSQL("INSERT INTO day_usage VALUES('2026-12-03',3.0,1,2,3,4,5,6,7)") }
            val db = Room.databaseBuilder(ctx, HistoryDatabase::class.java, name).addMigrations(*all.filter { it.startVersion != 5 }.toTypedArray()).build()
            val failure = try { db.openHelper.writableDatabase; null } catch (t: Throwable) { t } finally { db.close() }
            assertNotNull(failure)
            raw(name).use { r -> assertEquals(5, r.version); r.rawQuery("SELECT count(*) FROM day_usage", null).use { it.moveToFirst(); assertEquals(1, it.getInt(0)) } }
        } finally { ctx.deleteDatabase(name) }
    }
}
