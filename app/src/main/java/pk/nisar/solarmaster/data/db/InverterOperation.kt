package pk.nisar.solarmaster.data.db

import androidx.room.*

@Entity(tableName = "inverter_operation")
data class InverterOperation(@PrimaryKey(autoGenerate=true) val id: Long = 0, val generation: String,
    val time: Long, val source: String, val setting: String, val oldValue: String,
    val requested: String, val dataAge: Long, val state: String, val note: String)

const val OPERATION_TRANSITION = "UPDATE inverter_operation SET state=:next, note=:note WHERE id=:id AND state=:expected"
const val OPERATION_RECOVERY = "UPDATE inverter_operation SET state='UNCONFIRMED', note='Process stopped before confirmation' WHERE state IN ('REQUESTED','ACCEPTED')"

@Dao
interface OperationDao {
    @Insert fun reserve(operation: InverterOperation): Long

    @Query(OPERATION_TRANSITION)
    fun transition(id: Long, expected: String, next: String, note: String): Int

    @Query(OPERATION_RECOVERY)
    fun recover()

    @Query("SELECT * FROM inverter_operation ORDER BY id DESC LIMIT 200")
    fun recent(): List<InverterOperation>
}
