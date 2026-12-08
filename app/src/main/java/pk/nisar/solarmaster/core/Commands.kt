package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.SolarApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.data.Setting
import pk.nisar.solarmaster.data.db.History
import pk.nisar.solarmaster.data.db.InverterOperation
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.data.Store

enum class Source(val auto: Boolean) { MANUAL(false), AUTOMATION(true), TUNER(true), RESTORE(false) }
enum class CmdState { REQUESTED, ACCEPTED, REJECTED, BLOCKED, CONFIRMED, UNCONFIRMED }

data class Cmd(val id: Long, val time: Long, val source: Source, val key: String, val from: String, val to: String,
               val dataAgeMin: Long, val state: CmdState, val note: String)

/**
 * The one door for inverter setting writes. Every write is recorded before it is sent, writes go one at a time,
 * and automatic sources are refused when the data is missing or old. Nothing is sent again by itself.
 */
object Commands {
    private const val SEP = '\u001f'
    private val active = Mutex()
    private var recovered = false
    /** Automatic changes need data that is both fresh from the provider and fetched recently by this app. */
    const val MAX_FETCH_AGE_MS = 10 * 60_000L

    /** Settings that protect the battery or the inverter. Even a manual change to these needs fresh, known data. */
    val PROTECTIVE = setOf("ac_charging_current", "max_charging_current", "battery_cut-off_volt")

    private fun freshProblem(status: Status?, now: Long): String? {
        if (status == null) return "No data from the inverter yet"
        if (status.updateAgeMin < 0) return "The time of the inverter's last report could not be read"
        if (status.stale) return "The inverter's data is ${status.updateAgeMin} minutes old"
        if (status.fetchedAt <= 0 || status.fetchedAt > now) return "The app has no valid recent fetch time"
        val elapsed = now - status.fetchedAt
        if (elapsed > MAX_FETCH_AGE_MS || status.updateAgeMin >= 5 || elapsed >= (5 - status.updateAgeMin) * 60_000L)
            return "The cached inverter report is too old"
        if (status.missing.isNotEmpty()) return "The provider sent no value for ${status.missing.joinToString(", ")}"
        return null
    }

    /**
     * All writes need a fresh report, valid settings and a valid profile. Unattended writes remain disabled during commissioning.
     */
    fun gate(source: Source, status: Status?, now: Long, key: String = "", value: String = "",
             options: List<String> = emptyList(), profile: SystemProfile? = null): String? {
        if (options.isNotEmpty() && value !in options) return "The inverter does not offer $value for this setting"
        if (profile != null && !Tuner.withinProfile(key, value, profile)) return "$value is outside the battery limits in Settings → Battery"
        freshProblem(status, now)?.let { return it }
        // Until a single commissioned controller exists, legacy unattended writers may only propose actions.
        if (source.auto) return "Automatic inverter setting changes are disabled during commissioning"
        return null
    }

    fun encode(c: Cmd) = listOf(c.id, c.time, c.source.name, c.key, c.from, c.to, c.dataAgeMin, c.state.name, c.note)
        .joinToString(SEP.toString()) { it.toString().replace(SEP, ' ').replace('\n', ' ') }

    fun decode(line: String): Cmd? {
        val p = line.split(SEP)
        if (p.size < 9) return null
        return try {
            Cmd(p[0].toLong(), p[1].toLong(), Source.valueOf(p[2]), p[3], p[4], p[5], p[6].toLong(), CmdState.valueOf(p[7]), p[8])
        } catch (e: Exception) { null }
    }

    fun parse(log: String): List<Cmd> = log.lines().mapNotNull { if (it.isBlank()) null else decode(it) }

    @Synchronized private fun journal(): pk.nisar.solarmaster.data.db.OperationDao {
        val dao = History.meterDatabase()?.operations() ?: error("Command history unavailable")
        if (!recovered) {
            dao.recover()
            recovered = true
        }
        return dao
    }

    fun all(): List<Cmd> {
        val recent = journal().recent().map {
            Cmd(it.id,it.time,Source.valueOf(it.source),it.setting,it.oldValue,it.requested,it.dataAge,CmdState.valueOf(it.state),it.note)
        }
        val legacy = parse(Store.s("cmd_journal","")).map {
            if (it.state in setOf(CmdState.REQUESTED,CmdState.ACCEPTED))
                it.copy(state=CmdState.UNCONFIRMED,note="Earlier session ended before confirmation") else it
        }
        return (recent+legacy).take(200)
    }

    data class Receipt(val settings: List<Setting>, val confirmed: Boolean)

    /** Refuse concurrent requests. Never queue a previously authorized write behind a newer observation. */
    suspend fun execute(source: Source, key: String, from: String, to: String, generation: String): Receipt = withContext(Dispatchers.IO) {
        check(active.tryLock()) { "Another change is awaiting confirmation." }
        try {
            val dao = journal()
            check(!source.auto && Store.secureOk && generation.isNotBlank() && generation == Store.loadGeneration()) {
                "Manual review of the current inverter is required."
            }
            val observed = SolarApi.settings(generation).singleOrNull { it.key == key }
            val status = SolarApi.status(generation)
            val now = System.currentTimeMillis()
            val block = when {
                observed == null || observed.value != from -> "The inverter setting changed. Refresh and review."
                to !in observed.options -> "The requested value is unavailable."
                else -> gate(source,status,now,key,to,observed.options,SystemProfile.current())
            }
            // Cross-phone arbitration: with a server link, only the confirmed controller holding the command lease may write.
            val shared = "c" + java.util.UUID.randomUUID().toString().replace("-", "").take(30)
            val linked = pk.nisar.solarmaster.data.DeviceLinkRepository.configured
            if (block == null) pk.nisar.solarmaster.data.DeviceLinkRepository.beginCommand(shared, key, from, to)?.let { error(it) }
            val id = dao.reserve(InverterOperation(generation=generation,time=now,source=source.name,setting=key,
                oldValue=from,requested=to,dataAge=status.updateAgeMin,state=if (block==null) "REQUESTED" else "BLOCKED",note=block.orEmpty()))
            check(block==null) { block.orEmpty() }
            var phase = "REQUESTED"
            try {
                SolarApi.setSetting(key,to,generation)
                check(dao.transition(id,phase,"ACCEPTED","") == 1)
                phase = "ACCEPTED"
                delay(4000)
                val settings = SolarApi.settings(generation)
                val confirmed = generation == Store.loadGeneration() && settings.singleOrNull { it.key==key }?.value == to
                check(dao.transition(id,phase,if (confirmed) "CONFIRMED" else "UNCONFIRMED","") == 1)
                if (linked) pk.nisar.solarmaster.data.DeviceLinkRepository.finishCommand(shared, if (confirmed) "CONFIRMED" else "UNCONFIRMED")
                Receipt(settings,confirmed)
            } catch (e: Exception) {
                dao.transition(id,phase,"UNCONFIRMED","Outcome uncertain. Check the inverter before any further change.")
                if (linked) pk.nisar.solarmaster.data.DeviceLinkRepository.finishCommand(shared, "UNCONFIRMED")
                throw e
            }
        } finally {
            active.unlock()
        }
    }
}
