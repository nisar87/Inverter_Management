package pk.nisar.solarmaster

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.data.db.*

class UpgradeTest {
    @Test fun installedV4DatabaseKeepsLegacyReadingAndReopensAtCurrentVersion() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "upgrade-fixture.db"
        ctx.deleteDatabase(name)
        try {
            ctx.openOrCreateDatabase(name,Context.MODE_PRIVATE,null).use { old ->
                old.execSQL("CREATE TABLE day_usage (date TEXT NOT NULL PRIMARY KEY,pv REAL NOT NULL,pvBatt REAL NOT NULL,gridBatt REAL NOT NULL,battLoad REAL NOT NULL,gridLoad REAL NOT NULL,outLoad REAL NOT NULL,peakPv REAL NOT NULL,peakLoad REAL NOT NULL)")
                (HistoryMigrations.V1_V2 + HistoryMigrations.V2_V3 + HistoryMigrations.V3_V4).forEach { old.execSQL(it) }
                old.execSQL("INSERT INTO breaker(epochSec,quality,importRaw) VALUES(123,'UNKNOWN',250)")
                old.version = 4
            }
            repeat(2) {
                val db = Room.databaseBuilder(ctx,HistoryDatabase::class.java,name)
                    .addMigrations(HistoryMigrations.MIGRATION_4_5,HistoryMigrations.MIGRATION_5_6,HistoryMigrations.MIGRATION_6_7,HistoryMigrations.MIGRATION_7_8,HistoryMigrations.MIGRATION_8_9).build()
                try {
                    assertEquals(250L,db.breaker().latest(1).single().importRaw!!)
                    assertNull(db.loads().latest("synthetic"))
                    assertTrue(db.operations().recent().isEmpty())
                } finally { db.close() }
            }
        } finally { ctx.deleteDatabase(name) }
    }
}
