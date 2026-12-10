package pk.nisar.solarmaster.data.db

import androidx.room.*
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.ui.Demo
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable

@Entity(tableName="equipment_asset",indices=[Index(value=["activeKind"],unique=true)])
data class EquipmentAssetRow(@PrimaryKey val assetId:String,val kind:String,val activeKind:String?,
    @Embedded val details:EquipmentDetails,val createdAt:Long,val revision:Long,
    val retiredOn:String?,val replacedById:String?) {
    val active:Boolean get()=retiredOn==null
}

@Entity(tableName="equipment_record",
    foreignKeys=[ForeignKey(entity=EquipmentAssetRow::class,parentColumns=["assetId"],childColumns=["assetId"],onDelete=ForeignKey.RESTRICT)],
    indices=[Index(value=["assetId"]),Index(value=["relatedIssueId"],unique=true)])
data class EquipmentRecordRow(@PrimaryKey val id:String,val assetId:String,val type:String,val date:String,
    val note:String,val cost:Long?,val relatedIssueId:String?,val recordedAt:Long) {
    fun model()=EquipmentRecord(id,assetId,EquipmentRecordKind.valueOf(type),date,note,cost,relatedIssueId)
}

@Dao
interface EquipmentBookDao {
    @Query("SELECT * FROM equipment_asset ORDER BY createdAt DESC, assetId") fun assets():List<EquipmentAssetRow>
    @Query("SELECT * FROM equipment_asset WHERE assetId=:id") fun asset(id:String):EquipmentAssetRow?
    @Query("SELECT * FROM equipment_asset WHERE activeKind=:kind") fun active(kind:String):EquipmentAssetRow?
    @Query("SELECT * FROM equipment_record ORDER BY date DESC, recordedAt DESC, id") fun records():List<EquipmentRecordRow>
    @Query("SELECT * FROM equipment_record WHERE assetId=:id ORDER BY date DESC, recordedAt DESC, id") fun recordsFor(id:String):List<EquipmentRecordRow>
    @Insert fun insertAsset(asset:EquipmentAssetRow)
    @Update fun updateAsset(asset:EquipmentAssetRow):Int
    @Insert fun insertRecord(record:EquipmentRecordRow)
}
data class EquipmentBookSnapshot(val assets:List<EquipmentAssetRow>,val records:List<EquipmentRecordRow>) {
    fun recordsFor(id:String)=records.filter{it.assetId==id}
    fun openIssues(id:String)=EquipmentBookPolicy.outstanding(recordsFor(id).map{it.model()})
}

/** Standalone durable service book. Shared installations require a server-authoritative event
 * implementation; never create divergent records independently on paired phones. All writes are
 * revision-checked transactions. Replacement preserves the entire retired asset and its issues.
 */
object EquipmentBookRepository {
    fun available():Boolean=Store.ready && Store.secureOk && !Demo.on &&
        Store.s("server_url","").isBlank() && Store.s("device_token_origin","").isBlank() && Store.deviceToken.isBlank()

    private fun verifyAvailable()=require(available()){"Shared equipment records await synchronization. No local record was written."}
    private fun db()=History.meterDatabase() ?: error("Equipment history unavailable.")
    private fun <T> transaction(block:(EquipmentBookDao)->T):T {
        verifyAvailable()
        val database=db()
        return database.runInTransaction(Callable{
            verifyAvailable()
            val result=block(database.equipmentBook())
            verifyAvailable()
            result
        })
    }

    fun read():EquipmentBookSnapshot=transaction{EquipmentBookSnapshot(it.assets(),it.records())}
    private fun newAsset(kind:EquipmentKind,details:EquipmentDetails,now:Long)=EquipmentAssetRow(
        UUID.randomUUID().toString(),kind.name,kind.name,details,now,1,null,null)
    private fun current(dao:EquipmentBookDao,id:String,expected:Long):EquipmentAssetRow {
        val row=dao.asset(id) ?: error("Equipment no longer available.")
        require(row.active && row.activeKind==row.kind && row.revision==expected){"Equipment record changed. Refresh and review."}
        return row
    }
    fun register(kind:EquipmentKind,details:EquipmentDetails,now:Long=System.currentTimeMillis()) {
        details.validate(MeterAccounting.date(now))
        transaction{dao->
            require(dao.active(kind.name)==null){"An active equipment record already exists."}
            dao.insertAsset(newAsset(kind,details,now))
        }
    }
    fun amend(id:String,expected:Long,details:EquipmentDetails,now:Long=System.currentTimeMillis()) {
        val today=MeterAccounting.date(now);details.validate(today)
        transaction{dao->
            val old=current(dao,id,expected)
            // A corrected purchase or installation date must not contradict retained service records.
            dao.recordsFor(id).forEach{it.model().validate(details,today)}
            if(old.details!=details)check(dao.updateAsset(old.copy(details=details,revision=old.revision+1))==1)
        }
    }
    fun record(assetId:String,expected:Long,kind:EquipmentRecordKind,date:LocalDate,note:String,cost:Long?,
               relatedIssueId:String?=null,now:Long=System.currentTimeMillis()) {
        transaction{dao->
            val asset=current(dao,assetId,expected)
            val r=EquipmentRecord(UUID.randomUUID().toString(),assetId,kind,date.toString(),note.trim(),cost,relatedIssueId)
            EquipmentBookPolicy.validateAppend(r,dao.recordsFor(assetId).map{it.model()},asset.details,MeterAccounting.date(now))
            dao.insertRecord(EquipmentRecordRow(r.id,r.assetId,r.type.name,r.date,r.note,r.cost,r.relatedIssueId,now))
            check(dao.updateAsset(asset.copy(revision=asset.revision+1))==1)
        }
    }
    fun replace(id:String,expected:Long,newDetails:EquipmentDetails,now:Long=System.currentTimeMillis()) {
        val today=MeterAccounting.date(now)
        newDetails.validate(today)
        var replacedKind:String?=null
        transaction{dao->
            val old=current(dao,id,expected)
            replacedKind=old.kind
            val dates=dao.recordsFor(id).map{EquipmentBookPolicy.date(it.date)}+
                listOfNotNull(old.details.installedOn,old.details.purchasedOn).map{EquipmentBookPolicy.date(it)}
            require(dates.none{it>today}){"Device date predates existing equipment history."}
            require(newDetails.installedOn==null || newDetails.installedOn==today.toString()) {
                "Replacement records describe today's confirmed replacement. Leave installation date unknown if uncertain."
            }
            val next=newAsset(EquipmentKind.valueOf(old.kind),newDetails,now)
            check(dao.updateAsset(old.copy(activeKind=null,retiredOn=today.toString(),
                replacedById=next.assetId,revision=old.revision+1))==1)
            dao.insertAsset(next)
        }
        // The book is committed first and is the source of truth; the equipment identity follows it now and again on every
        // reconciliation, so a crash here cannot leave new equipment under the old identity (CP1-04).
        if(replacedKind==EquipmentKind.INVERTER.name || replacedKind==EquipmentKind.BREAKER.name) reconcileIdentity()
    }

    /** Brings the installation's equipment identity in line with the book's active inverter and breaker (see [EquipmentIdentity]). */
    fun reconcileIdentity() {
        val database=History.meterDatabase() ?: return
        runCatching { pk.nisar.solarmaster.data.EquipmentIdentity.reconcileWithBook { k -> database.equipmentBook().active(k.name)?.assetId } }
    }
}
