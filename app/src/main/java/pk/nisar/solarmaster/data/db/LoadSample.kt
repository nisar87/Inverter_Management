package pk.nisar.solarmaster.data.db

import androidx.room.*
import pk.nisar.solarmaster.core.GridPowerPoint

@Entity(tableName = "load_sample", primaryKeys = ["source", "atMs"],
    indices = [Index(value = ["source", "localHour", "atMs"])])
data class LoadSample(val source: String, val atMs: Long, val localHour: Int, val quality: String,
    val gridW: Double?, val volts: Double?, val amps: Double?, val pf: Double?,
    val inputAt: Long?, val inputW: Double?, val inputV: Double?, val residualW: Double?, val toleranceW: Double?) {
    // Only qualified observations carry watts. Invalid attempts remain explicit gaps.
    fun gridPoint() = GridPowerPoint(atMs, gridW, volts, amps, pf,
        if (gridW != null) true else null, if (gridW != null) 0L else null, gridW != null)
}

@Entity(tableName = "pump_training", primaryKeys = ["source", "label"])
data class PumpTraining(val source: String, val label: String, val fromMs: Long, val throughMs: Long)

@Dao
interface LoadSampleDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(sample: LoadSample): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun label(session: PumpTraining)

    @Query("SELECT * FROM pump_training WHERE source = :source")
    fun sessions(source: String): List<PumpTraining>

    @Query("SELECT * FROM load_sample WHERE source = :source AND atMs BETWEEN :start AND :end ORDER BY atMs LIMIT 2048")
    fun interval(source: String, start: Long, end: Long): List<LoadSample>

    @Query("DELETE FROM pump_training WHERE source = :source")
    fun forget(source: String)

    @Query("SELECT MAX(atMs) FROM load_sample WHERE source = :source")
    fun latest(source: String): Long?

    @Query("SELECT * FROM load_sample WHERE source = :source AND localHour = :hour AND atMs BETWEEN :start AND :end ORDER BY atMs DESC LIMIT 4096")
    fun comparableHour(source: String, hour: Int, start: Long, end: Long): List<LoadSample>
}
