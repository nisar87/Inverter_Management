package pk.nisar.solarmaster.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Insert
import pk.nisar.solarmaster.data.DayUsage
import java.util.concurrent.Executors

@Entity(tableName = "day_usage")
data class DayRow(
    @PrimaryKey val date: String,
    val pv: Double, val pvBatt: Double, val gridBatt: Double, val battLoad: Double,
    val gridLoad: Double, val outLoad: Double, val peakPv: Double, val peakLoad: Double
) {
    fun toUsage() = DayUsage(date, pv, pvBatt, gridBatt, battLoad, gridLoad, outLoad, peakPv, peakLoad)
}

fun DayUsage.toRow() = DayRow(date, pv, pvBatt, gridBatt, battLoad, gridLoad, outLoad, peakPv, peakLoad)

@Dao
interface DayDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(rows: List<DayRow>)

    @Query("SELECT * FROM day_usage ORDER BY date DESC")
    fun all(): List<DayRow>

    @Query("SELECT COUNT(*) FROM day_usage")
    fun count(): Int
}

@Database(entities = [DayRow::class], version = 1, exportSchema = false)
abstract class HistoryDatabase : RoomDatabase() {
    abstract fun days(): DayDao
}

/**
 * Long-term history of daily energy figures. The provider only keeps recent days; this keeps everything the app has seen. */
object History {
    private var db: HistoryDatabase? = null
    private val io = Executors.newSingleThreadExecutor()

    @Synchronized
    fun init(ctx: Context) {
        if (db == null) db = Room.databaseBuilder(ctx.applicationContext, HistoryDatabase::class.java, "history.db").fallbackToDestructiveMigration().build()
    }

    /** Saves in the background so callers are never slowed down. */
    fun save(list: List<DayUsage>) {
        val d = db ?: return
        if (list.isEmpty()) return
        io.execute { try { d.days().upsert(list.map { it.toRow() }) } catch (e: Exception) { } }
    }

    /** Must be called off the main thread. */
    fun all(): List<DayUsage> = try { db?.days()?.all()?.map { it.toUsage() } ?: emptyList() } catch (e: Exception) { emptyList() }
}
