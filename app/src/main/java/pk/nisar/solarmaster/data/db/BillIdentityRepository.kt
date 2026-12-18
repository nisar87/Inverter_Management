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
    @Query("DELETE FROM bill_meter_identity WHERE slot=:slot") fun remove(slot:Int):Int
    @Query("SELECT EXISTS(SELECT 1 FROM confirmed_bill WHERE meter=:slot) OR EXISTS(SELECT 1 FROM meter_journal WHERE meter=:slot)")
    fun hasExistingHistory(slot:Int):Boolean
}

/** Atomic local account registration and confirmed bill save. On a linked installation only the freshly confirmed
 * controller records bills (AUD-05): there is one writer, so two phones never allocate slots independently, and the server
 * accepts shared bill records from the controller only, in exact revision order. Registration does not select the active
 * meter or create usage/reconciliation anchors: a recorded bill is history, not budget eligibility. */
object BillIdentityRepository {
    /** Who may record or correct a bill now: a never-joined phone, or the freshly confirmed controller of its installation. */
    fun mayRecord():Boolean = Store.ready && !Demo.on && Store.secureOk &&
        (!pk.nisar.solarmaster.data.DeviceLinkRepository.member || pk.nisar.solarmaster.data.DeviceLinkRepository.mayDecide())

    fun standalone():Boolean = Store.ready && !Demo.on && Store.secureOk &&
        !pk.nisar.solarmaster.data.DeviceLinkRepository.member &&
        (pk.nisar.solarmaster.data.DeviceLinkRepository.serverOff ||
            (Store.s("server_url","").isBlank() && Store.s("device_token_origin","").isBlank() && Store.deviceToken.isBlank()))

    private fun db()=History.meterDatabase() ?: error("Bill history unavailable")
    private fun occupied(database:HistoryDatabase):Set<Int> {
        val dao=database.billIdentities()
        val legacy=Store.switchLog().map{it.second}.filter{it in 0..1}.toSet()+listOf(Store.activeMeter).filter{it in 0..1}
        return (0..1).filter{dao.hasExistingHistory(it) || it in legacy}.toSet()
    }
    private fun route(database:HistoryDatabase,key:BillIdentityKey?,association:Int?):BillRoute =
        BillRouting.resolve(key,database.billIdentities().all().map{it.model()},occupied(database),association)

    fun registered():List<RegisteredBillMeter> =
        if(!mayRecord()) emptyList() else runCatching{db().billIdentities().all().map{it.model()}}.getOrDefault(emptyList())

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

    /** A linked registration requires the exact existing confirmed bill plus
     * an explicitly reviewed physical slot and all three printed identifiers.
     * No slot is allocated implicitly, no existing identity is replaced, and
     * this path never inserts or corrects historical bill rows. */
    internal data class AccountCandidate(val meter:Int,val key:BillIdentityKey,val bill:BillRecord,
        val registered:List<BillMeterIdentityRow>,val route:BillRoute)
    private fun linkedAllowed()=Store.ready && Store.secureOk && !Demo.on &&
        pk.nisar.solarmaster.data.DeviceLinkRepository.member &&
        pk.nisar.solarmaster.data.DeviceLinkRepository.mayRunAutonomous()
    private fun candidate(database:HistoryDatabase,meter:Int,key:BillIdentityKey,
        bill:BillRecord):AccountCandidate?{
        if(!linkedAllowed() || meter !in 0..1 || bill.meter!=meter ||
            database.bills().newest(meter)!=bill)return null
        val registered=database.billIdentities().all()
        if(registered.any{it.registeredAt<=0})return null
        val route=BillRouting.resolve(key,registered.map{it.model()},occupied(database),meter)
        if(route.slot!=meter || route.status !in setOf(BillRouteStatus.MATCHED,BillRouteStatus.REGISTER))return null
        return AccountCandidate(meter,key,bill,registered,route)
    }
    /** CP1-07: an explicit replacement of the account registered for [meter]: routed as if that slot were free. */
    internal fun replacementCandidate(meter:Int,key:BillIdentityKey,bill:BillRecord):AccountCandidate?=runCatching{
        val database=db()
        database.runInTransaction(Callable{
            if(!linkedAllowed() || meter !in 0..1 || bill.meter!=meter || database.bills().newest(meter)!=bill)return@Callable null
            val registered=database.billIdentities().all()
            if(registered.any{it.registeredAt<=0} || registered.none{it.slot==meter})return@Callable null
            val others=registered.filter{it.slot!=meter}
            val route=BillRouting.resolve(key,others.map{it.model()},emptySet(),meter)
            if(route.slot!=meter || route.status!=BillRouteStatus.REGISTER)return@Callable null
            AccountCandidate(meter,key,bill,registered,route)
        })
    }.getOrNull()

    /** Replaces the slot's local identity in one transaction, only after the server recorded the replacement. */
    internal fun replaceReviewedLinked(expected:AccountCandidate,current:()->Boolean,now:Long):Boolean=runCatching{
        if(!current() || !linkedAllowed())return@runCatching false
        val database=db()
        database.runInTransaction(Callable{
            require(current() && replacementCandidate(expected.meter,expected.key,expected.bill)==expected)
            database.billIdentities().remove(expected.meter)
            val k=expected.key
            database.billIdentities().insert(BillMeterIdentityRow(expected.meter,k.consumerHash,k.referenceHash,
                k.serialHash,k.consumerSuffix,k.serialSuffix,now))
            require(current() && linkedAllowed())
            true
        })
    }.getOrDefault(false)

    internal fun linkedCandidate(meter:Int,key:BillIdentityKey,bill:BillRecord):AccountCandidate?=runCatching{
        val database=db()
        database.runInTransaction(Callable{candidate(database,meter,key,bill)})
    }.getOrNull()

    /** Only after the explicitly confirmed shared binding has been checked.
     * A failure rolls back local registration, never creates a fake proof. */
    internal fun registerReviewedLinked(expected:AccountCandidate,current:()->Boolean,now:Long):Boolean=runCatching{
        if(!current() || !linkedAllowed())return@runCatching false
        val database=db()
        database.runInTransaction(Callable{
            require(current() && candidate(database,expected.meter,expected.key,expected.bill)==expected)
            if(expected.route.status==BillRouteStatus.REGISTER){
                val k=expected.key
                database.billIdentities().insert(BillMeterIdentityRow(expected.meter,k.consumerHash,k.referenceHash,
                    k.serialHash,k.consumerSuffix,k.serialSuffix,now))
            }
            require(current() && linkedAllowed())
            true
        })
    }.getOrDefault(false)

    internal fun latestReviewedBill(meter:Int):BillRecord?=runCatching{
        if(meter !in 0..1 || !linkedAllowed())return@runCatching null
        db().bills().newest(meter)?.takeIf{linkedAllowed()}
    }.getOrNull()

    fun preview(key:BillIdentityKey?,association:Int?=null):BillRoute {
        // A linked phone that is not the confirmed controller cannot record bills; the controller phone does it.
        if(!mayRecord()) return BillRoute(BillRouteStatus.SHARED_PENDING)
        return try {
            val database=db()
            database.runInTransaction(Callable{route(database,key,association)})
        } catch(e:Exception) { BillRoute(BillRouteStatus.UNAVAILABLE) }
    }

    fun save(key:BillIdentityKey,expected:BillRoute,association:Int?,confirmedAssociation:Boolean,
             details:BillDetails,source:String?,now:Long=System.currentTimeMillis()):Long {
        require(mayRecord()){"Only the controller phone can record bills for this installation."}
        details.validate(MeterAccounting.date(now))
        val database=db()
        return database.runInTransaction(Callable {
            require(mayRecord()){"This phone's role changed. Review the bill again on the controller phone."}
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
            require(mayRecord()){"This phone's role changed. Review again on the controller phone."}
            id
        })
    }
}
