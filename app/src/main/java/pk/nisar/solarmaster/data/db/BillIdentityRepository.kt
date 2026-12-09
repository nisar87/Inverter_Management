package pk.nisar.solarmaster.data.db

import androidx.room.*
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.ui.Demo
import java.util.concurrent.Callable

@Entity(tableName="bill_meter_identity",indices=[
    Index(value=["consumerHash"],unique=true),Index(value=["referenceHash"],unique=true),
    Index(value=["serialHash"],unique=true)])
data class BillMeterIdentityRow(@PrimaryKey val slot:Int,val consumerHash:String,val referenceHash:String,
    val serialHash:String,val consumerSuffix:String,val serialSuffix:String,val registeredAt:Long) {
    fun model()=RegisteredBillMeter(slot,BillIdentityKey(consumerHash,referenceHash,serialHash,consumerSuffix,serialSuffix))
}

@Dao
interface BillMeterIdentityDao {
    @Query("SELECT * FROM bill_meter_identity ORDER BY slot")
    fun all():List<BillMeterIdentityRow>
    @Insert fun insert(row:BillMeterIdentityRow)
    @Query("SELECT EXISTS(SELECT 1 FROM confirmed_bill WHERE meter=:slot) OR EXISTS(SELECT 1 FROM meter_journal WHERE meter=:slot)")
    fun hasExistingHistory(slot:Int):Boolean
}

/** Atomic local account registration and confirmed bill save. Linked installations must use the
 * forthcoming authoritative shared registry; never independently allocate slots on two phones.
 * Registration does not select the active meter or create usage/reconciliation anchors. */
object BillIdentityRepository {
    fun standalone():Boolean = Store.ready && !Demo.on && Store.secureOk &&
        !pk.nisar.solarmaster.data.DeviceLinkRepository.member &&
        Store.s("server_url","").isBlank() && Store.s("device_token_origin","").isBlank() && Store.deviceToken.isBlank()

    private fun db()=History.meterDatabase() ?: error("Bill history unavailable")
    private fun occupied(database:HistoryDatabase):Set<Int> {
        val dao=database.billIdentities()
        val legacy=Store.switchLog().map{it.second}.filter{it in 0..1}.toSet()+listOf(Store.activeMeter).filter{it in 0..1}
        return (0..1).filter{dao.hasExistingHistory(it) || it in legacy}.toSet()
    }
    private fun route(database:HistoryDatabase,key:BillIdentityKey?,association:Int?):BillRoute =
        BillRouting.resolve(key,database.billIdentities().all().map{it.model()},occupied(database),association)

    fun registered():List<RegisteredBillMeter> =
        if(!standalone()) emptyList() else runCatching{db().billIdentities().all().map{it.model()}}.getOrDefault(emptyList())

    /** Read-only input to the combined lead-owned account review flow.
     * The caller must supply the current authoritative controller permit,
     * not a display role, stale link, or unconditional true. Until the
     * architecture branch is integrated, there is no production caller.
     * No new registration, slot assignment or raw identity is exposed. */
    internal fun reviewedIdentityDigest(slot:Int,controllerPermitted:()->Boolean):String?{
        if(slot !in 0..1)return null
        fun allowed()=Store.ready && Store.secureOk && !Demo.on &&
            pk.nisar.solarmaster.data.DeviceLinkRepository.configured && controllerPermitted()
        return runCatching{
            if(!allowed())return@runCatching null
            val database=db()
            val digest=database.runInTransaction(Callable{
                if(!allowed())return@Callable null
                val rows=database.billIdentities().all()
                if(rows.any{it.registeredAt<=0})return@Callable null
                BillRouting.reviewedDigest(slot,rows.map{it.model()})
            })
            digest?.takeIf{allowed()}
        }.getOrNull()
    }

    fun preview(key:BillIdentityKey?,association:Int?=null):BillRoute {
        if(!standalone()) return BillRoute(BillRouteStatus.SHARED_PENDING)
        return try {
            val database=db()
            database.runInTransaction(Callable{route(database,key,association)})
        } catch(e:Exception) { BillRoute(BillRouteStatus.UNAVAILABLE) }
    }

    fun save(key:BillIdentityKey,expected:BillRoute,association:Int?,confirmedAssociation:Boolean,
             details:BillDetails,source:String?,now:Long=System.currentTimeMillis()):Long {
        require(standalone()){"Shared meter identification is not available on this linked installation yet."}
        details.validate(MeterAccounting.date(now))
        val database=db()
        return database.runInTransaction(Callable {
            require(standalone()){"Installation changed. Review the bill again."}
            val actual=route(database,key,association)
            require(actual==expected){"Meter registration or history changed. Review the bill again."}
            require(actual.status in setOf(BillRouteStatus.MATCHED,BillRouteStatus.REGISTER))
            val slot=actual.slot ?: error("Meter identity unavailable")
            if(actual.status==BillRouteStatus.REGISTER) {
                require(!actual.existingHistory || (association==slot && confirmedAssociation)) {
                    "Verify the bill belongs to the existing physical meter before registering it."
                }
                database.billIdentities().insert(BillMeterIdentityRow(slot,key.consumerHash,key.referenceHash,
                    key.serialHash,key.consumerSuffix,key.serialSuffix,now))
            }
            // Nested Room transaction shares this transaction. Failure rolls back both enrollment and bill.
            val id=BillRepository.save(slot,details,null,source!=null,now,source)
            require(standalone()){"Installation changed. Review again."}
            id
        })
    }
}
