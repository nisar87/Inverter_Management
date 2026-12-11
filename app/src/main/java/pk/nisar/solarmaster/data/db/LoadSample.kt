package pk.nisar.solarmaster.data.db

import androidx.room.*
import pk.nisar.solarmaster.core.*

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

@Entity(tableName = "pump_episode", primaryKeys = ["source", "fromMs"])
data class PumpEpisode(val source: String, val fromMs: Long, val throughMs: Long, val revision: String,
    val lastW: Double, val energyWh: Double, val samples: Int, val toleranceW: Double? = null) {
    fun costAt(rate: Double?): ClosedFloatingPointRange<Double>? {
        val spread = toleranceW ?: return null
        if (rate == null || !rate.isFinite() || rate <= 0) return null
        val uncertaintyWh = spread * (throughMs-fromMs) / 3_600_000.0
        return (energyWh-uncertaintyWh).coerceAtLeast(0.0)*rate/1000..(energyWh+uncertaintyWh)*rate/1000
    }

    companion object {
        fun observe(source: String, revision: String, signature: PumpSignature, point: ExternalPower,
                    previousSampleMs: Long?, previous: PumpEpisode?): PumpEpisode? {
            if (LoadIntelligence.possiblePump(point,signature) != true) return null
            if (previous != null && previous.source == source && previous.revision == revision &&
                previous.throughMs == previousSampleMs && point.atMs-previous.throughMs in 1..LoadIntelligence.MAX_GAP_MS) {
                val extra = LoadIntelligence.incrementalWh(previous.lastW,point.watts,signature.offW,point.atMs-previous.throughMs)
                return previous.copy(throughMs=point.atMs,lastW=point.watts,energyWh=previous.energyWh+extra,samples=previous.samples+1,
                    toleranceW=previous.toleranceW?.let { maxOf(it,signature.toleranceW + point.toleranceW) })
            }
            return PumpEpisode(source,point.atMs,point.atMs,revision,point.watts,0.0,1,signature.toleranceW + point.toleranceW)
        }
    }
}

@Entity(tableName = "demand_event", primaryKeys = ["source","fromMs"])
data class DemandEvent(val source: String, val fromMs: Long, val throughMs: Long, val peakW: Double,
    val referenceW: Double, val referenceDays: Int, val acknowledged: Boolean = false)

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

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveEpisode(episode: PumpEpisode)

    @Query("SELECT * FROM pump_episode WHERE source = :source ORDER BY fromMs DESC LIMIT 1")
    fun latestEpisode(source: String): PumpEpisode?

    @Query("SELECT * FROM pump_episode WHERE source = :source AND throughMs-fromMs >= 120000 ORDER BY fromMs DESC LIMIT 5")
    fun recentEpisodes(source: String): List<PumpEpisode>

    @Query("SELECT * FROM pump_episode WHERE source = :source AND throughMs-fromMs >= 120000 AND fromMs >= :since ORDER BY fromMs DESC LIMIT 80")
    fun episodesSince(source: String, since: Long): List<PumpEpisode>

    @Query("SELECT * FROM demand_event WHERE source=:source ORDER BY fromMs DESC LIMIT 5")
    fun demandEvents(source: String): List<DemandEvent>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveDemand(event: DemandEvent)

    @Query("UPDATE demand_event SET acknowledged=1 WHERE source=:source AND fromMs=:fromMs")
    fun acknowledge(source: String, fromMs: Long)

    @Query("DELETE FROM pump_training WHERE source = :source")
    fun forget(source: String)

    @Query("SELECT MAX(atMs) FROM load_sample WHERE source = :source")
    fun latest(source: String): Long?

    @Query("SELECT * FROM load_sample WHERE source = :source AND localHour = :hour AND atMs BETWEEN :start AND :end ORDER BY atMs DESC LIMIT 4096")
    fun comparableHour(source: String, hour: Int, start: Long, end: Long): List<LoadSample>
}
