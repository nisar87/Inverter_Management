package pk.nisar.solarmaster

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.data.db.*
import pk.nisar.solarmaster.core.*

class UpgradeTest {
    private val all = with(HistoryMigrations) { arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7,
        MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, HistoryMigrations.MIGRATION_15_16, HistoryMigrations.MIGRATION_16_17) }

    /** The released v1.0.37 app shipped schema 1 (day_usage only). Every migration since then runs on a real Android database. */
    @Test fun releasedV1DatabaseUpgradesThroughEveryMigrationAndKeepsItsHistory() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "upgrade-v1-fixture.db"
        ctx.deleteDatabase(name)
        try {
            ctx.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
                old.execSQL("CREATE TABLE IF NOT EXISTS `day_usage` (`date` TEXT NOT NULL, `pv` REAL NOT NULL, `pvBatt` REAL NOT NULL, `gridBatt` REAL NOT NULL, `battLoad` REAL NOT NULL, `gridLoad` REAL NOT NULL, `outLoad` REAL NOT NULL, `peakPv` REAL NOT NULL, `peakLoad` REAL NOT NULL, PRIMARY KEY(`date`))")
                old.execSQL("INSERT INTO day_usage VALUES('2026-11-29',12.5,1,2,3,4,5,6,7)")
                old.version = 1
            }
            repeat(2) {
                val db = Room.databaseBuilder(ctx, HistoryDatabase::class.java, name).addMigrations(*all).build()
                try {
                    assertEquals(12.5, db.days().all().single { it.date == "2026-11-29" }.pv, 0.0)
                    val sources = db.sources().all().associateBy { it.sourceKey }
                    assertEquals(setOf("legacy-inverter", "legacy-breaker"), sources.keys)
                    assertTrue(sources.values.all { it.continuity == "UNVERIFIED" && it.origin == "legacy" })
                    assertTrue(db.telemetry().perSource().isEmpty())
                } finally { db.close() }
            }
        } finally { ctx.deleteDatabase(name) }
    }

    /** AUD-04: readings already stored keep their values under a legacy source; same-instant readings from other equipment do not collide. */
    @Test fun v12HistoryMovesToALegacySourceAndSameInstantReadingsFromOtherEquipmentCoexist() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "upgrade-v12-identity.db"
        ctx.deleteDatabase(name)
        try {
            ctx.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
                old.execSQL("CREATE TABLE IF NOT EXISTS `day_usage` (`date` TEXT NOT NULL, `pv` REAL NOT NULL, `pvBatt` REAL NOT NULL, `gridBatt` REAL NOT NULL, `battLoad` REAL NOT NULL, `gridLoad` REAL NOT NULL, `outLoad` REAL NOT NULL, `peakPv` REAL NOT NULL, `peakLoad` REAL NOT NULL, PRIMARY KEY(`date`))")
                with(HistoryMigrations) { (V1_V2 + V2_V3 + V3_V4 + V4_V5 + listOf(V5_V6, V6_V7) + V7_V8 + V8_V9 + V9_V10 + V10_V11 + V11_V12).forEach { old.execSQL(it) } }
                old.execSQL("INSERT INTO telemetry(minute,source,pvW,temps,mode,faultCode) VALUES(100,'live_verified_v3',1234.0,'','L','0')")
                old.execSQL("INSERT INTO breaker(epochSec,quality,importRaw) VALUES(6000,'FRESH',82957)")
                old.version = 12
            }
            val db = Room.databaseBuilder(ctx, HistoryDatabase::class.java, name).addMigrations(HistoryMigrations.MIGRATION_12_13, HistoryMigrations.MIGRATION_13_14, HistoryMigrations.MIGRATION_14_15, HistoryMigrations.MIGRATION_15_16, HistoryMigrations.MIGRATION_16_17).build()
            try {
                val legacy = db.telemetry().rangeFor(listOf("legacy-inverter"), 0, 1_000)
                assertEquals(1234.0, legacy.single().pvW!!, 0.0)
                assertEquals(82957L, db.breaker().latest(5).single { it.sourceKey == "legacy-breaker" }.importRaw)
                val other = legacy.single().copy(sourceKey = "inverter-replacement", pvW = 10.0)
                assertEquals(1, db.telemetry().insert(listOf(other)).count { it != -1L })
                assertEquals("the legacy reading is untouched", 1234.0, db.telemetry().rangeFor(listOf("legacy-inverter"), 0, 1_000).single().pvW!!, 0.0)
                assertEquals(2, db.telemetry().rangeFor(listOf("legacy-inverter", "inverter-replacement"), 100, 101).size)
                assertTrue("an unlisted source is never read", db.telemetry().rangeFor(listOf("inverter-replacement"), 0, 1_000).none { it.sourceKey == "legacy-inverter" })
            } finally { db.close() }
        } finally { ctx.deleteDatabase(name) }
    }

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
                    .addMigrations(HistoryMigrations.MIGRATION_4_5,HistoryMigrations.MIGRATION_5_6,HistoryMigrations.MIGRATION_6_7,HistoryMigrations.MIGRATION_7_8,HistoryMigrations.MIGRATION_8_9,HistoryMigrations.MIGRATION_9_10,HistoryMigrations.MIGRATION_10_11,HistoryMigrations.MIGRATION_11_12,HistoryMigrations.MIGRATION_12_13,HistoryMigrations.MIGRATION_13_14, HistoryMigrations.MIGRATION_14_15, HistoryMigrations.MIGRATION_15_16, HistoryMigrations.MIGRATION_16_17).build()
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
                .addMigrations(HistoryMigrations.MIGRATION_10_11,HistoryMigrations.MIGRATION_11_12,HistoryMigrations.MIGRATION_12_13,HistoryMigrations.MIGRATION_13_14, HistoryMigrations.MIGRATION_14_15, HistoryMigrations.MIGRATION_15_16, HistoryMigrations.MIGRATION_16_17).build()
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
