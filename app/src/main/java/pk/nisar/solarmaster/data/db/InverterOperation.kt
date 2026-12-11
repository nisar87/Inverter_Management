package pk.nisar.solarmaster.data.db

import androidx.room.*

/**
 * One inverter-setting operation, written before anything leaves the phone.
 *
 * Phases: PREPARED (recorded; no lease, nothing sent) → REQUESTED (lease held, about to send) → ACCEPTED (the provider answered)
 * → CONFIRMED / UNCONFIRMED. BLOCKED and NOT_SENT are definitive "nothing was sent". REVIEWED means the owner checked an uncertain
 * outcome against a fresh reading; it never becomes CONFIRMED.
 *
 * [opId] is the operation identity shared with the server lease; [scope] names the installation it was captured under
 * ("standalone" or an opaque installation scope); [authorityGen] is the controller generation it was captured under.
 */
@Entity(tableName = "inverter_operation")
data class InverterOperation(@PrimaryKey(autoGenerate=true) val id: Long = 0, val generation: String,
    val time: Long, val source: String, val setting: String, val oldValue: String,
    val requested: String, val dataAge: Long, val state: String, val note: String,
    val opId: String? = null, val scope: String? = null, val authorityGen: Long? = null,
    /** The installation-wide equipment identity the write was aimed at (CP1-02). */
    val equipmentId: String? = null)

const val OPERATION_TRANSITION = "UPDATE inverter_operation SET state=:next, note=:note WHERE id=:id AND state=:expected"
/** After a restart: an operation that never reached REQUESTED was definitively not sent; anything later is uncertain. */
const val OPERATION_RECOVERY = "UPDATE inverter_operation SET " +
    "state = CASE state WHEN 'PREPARED' THEN 'NOT_SENT' ELSE 'UNCONFIRMED' END, " +
    "note = CASE state WHEN 'PREPARED' THEN 'Stopped before sending. Nothing was sent.' ELSE 'Process stopped before confirmation' END " +
    "WHERE state IN ('PREPARED','REQUESTED','ACCEPTED')"

@Dao
interface OperationDao {
    @Insert fun reserve(operation: InverterOperation): Long

    @Query(OPERATION_TRANSITION)
    fun transition(id: Long, expected: String, next: String, note: String): Int

    @Query(OPERATION_RECOVERY)
    fun recover()

    /** Operations that a restart will mark NOT_SENT; their server lease, if any, is released afterwards. */
    @Query("SELECT * FROM inverter_operation WHERE state='PREPARED' AND opId IS NOT NULL")
    fun prepared(): List<InverterOperation>

    @Query("SELECT COUNT(*) FROM inverter_operation WHERE setting=:setting AND state='UNCONFIRMED'")
    fun unconfirmed(setting: String): Int

    @Query("SELECT * FROM inverter_operation WHERE id=:id")
    fun byId(id: Long): InverterOperation?

    @Query("SELECT * FROM inverter_operation ORDER BY id DESC LIMIT 200")
    fun recent(): List<InverterOperation>
}
