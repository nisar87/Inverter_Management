package pk.nisar.solarmaster

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.data.db.*
import pk.nisar.solarmaster.core.*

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
                    .addMigrations(HistoryMigrations.MIGRATION_4_5,HistoryMigrations.MIGRATION_5_6,HistoryMigrations.MIGRATION_6_7,HistoryMigrations.MIGRATION_7_8,HistoryMigrations.MIGRATION_8_9,HistoryMigrations.MIGRATION_9_10,HistoryMigrations.MIGRATION_10_11,HistoryMigrations.MIGRATION_11_12).build()
                try {
                    assertEquals(250L,db.breaker().latest(1).single().importRaw!!)
                    assertNull(db.loads().latest("synthetic"))
                    assertTrue(db.operations().recent().isEmpty())
                    assertTrue(db.billIdentities().all().isEmpty())
                    assertTrue(db.equipmentBook().assets().isEmpty())
                } finally { db.close() }
            }
        } finally { ctx.deleteDatabase(name) }
    }

    @Test fun v10MeterIdentitySurvivesAndEquipmentRecordsRemainAfterReplacement() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val name="equipment-upgrade-fixture.db"
        ctx.deleteDatabase(name)
        try {
            ctx.openOrCreateDatabase(name,Context.MODE_PRIVATE,null).use{old->
                old.execSQL("CREATE TABLE day_usage (date TEXT NOT NULL PRIMARY KEY,pv REAL NOT NULL,pvBatt REAL NOT NULL,gridBatt REAL NOT NULL,battLoad REAL NOT NULL,gridLoad REAL NOT NULL,outLoad REAL NOT NULL,peakPv REAL NOT NULL,peakLoad REAL NOT NULL)")
                (HistoryMigrations.V1_V2 + HistoryMigrations.V2_V3 + HistoryMigrations.V3_V4 +
                    HistoryMigrations.V4_V5 + listOf(HistoryMigrations.V5_V6,HistoryMigrations.V6_V7) +
                    HistoryMigrations.V7_V8 + HistoryMigrations.V8_V9 + HistoryMigrations.V9_V10).forEach{old.execSQL(it)}
                old.execSQL("INSERT INTO bill_meter_identity VALUES(0,?,?,?,?,?,?)",arrayOf("a".repeat(64),"b".repeat(64),"c".repeat(64),"1234","5678",100))
                old.version=10
            }
            fun open()=Room.databaseBuilder(ctx,HistoryDatabase::class.java,name)
                .addMigrations(HistoryMigrations.MIGRATION_10_11,HistoryMigrations.MIGRATION_11_12).build()
            val details=EquipmentDetails("Synthetic battery",null,null,null,null)
            val oldAsset=EquipmentAssetRow("old","BATTERY","BATTERY",details,100,1,null,null)
            val next=EquipmentAssetRow("new","BATTERY","BATTERY",details.copy(label="Replacement"),200,1,null,null)
            val issue=EquipmentRecordRow("issue","old","ISSUE","2026-12-01","Synthetic issue",null,null,101)
            val db=open()
            try {
                assertEquals("1234",db.billIdentities().all().single().consumerSuffix)
                val dao=db.equipmentBook()
                dao.insertAsset(oldAsset)
                dao.insertRecord(issue)
                assertTrue(runCatching{dao.insertAsset(next)}.isFailure)
                db.runInTransaction(Runnable{
                    assertEquals(1,dao.updateAsset(oldAsset.copy(activeKind=null,retiredOn="2026-12-09",replacedById="new",revision=2)))
                    dao.insertAsset(next)
                })
                assertEquals("new",dao.active("BATTERY")?.assetId)
                assertEquals("issue",dao.recordsFor("old").single().id)
            }finally{db.close()}
            val reopened=open()
            try{
                val dao=reopened.equipmentBook()
                assertEquals(2,dao.assets().size)
                assertEquals("new",dao.asset("old")?.replacedById)
                assertEquals("issue",EquipmentBookPolicy.outstanding(dao.recordsFor("old").map{it.model()}).single().id)
                assertEquals("5678",reopened.billIdentities().all().single().serialSuffix)
            }finally{reopened.close()}
        }finally{ctx.deleteDatabase(name)}
    }
}
