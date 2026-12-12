package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.SolarApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.data.Setting
import pk.nisar.solarmaster.data.db.History
import pk.nisar.solarmaster.data.db.InverterOperation
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.data.Store

enum class Source(val auto: Boolean) { MANUAL(false), AUTOMATION(true), TUNER(true), RESTORE(false) }
enum class CmdState { PREPARED, REQUESTED, ACCEPTED, REJECTED, BLOCKED, NOT_SENT, CONFIRMED, UNCONFIRMED, REVIEWED }

/** Pure outcome rules for a failed setting write (AUD-03). */
object CommandOutcome {
    /**
     * True only when the failure happened before anything left the phone: the app's own refusals (rate window, safety pause,
     * changed configuration, lost master permission) carry negative codes and are raised before the request is built.
     * Every other failure, including a timeout or a provider error, may have reached the inverter and is uncertain.
     */
    fun definitelyNotSent(e: Throwable): Boolean = e is pk.nisar.solarmaster.data.ApiException && e.code < 0

    /** The phase a failure moves an operation to, given the phase it was in. */
    fun afterFailure(phase: String, e: Throwable): String = if (phase == "REQUESTED" && definitelyNotSent(e)) "NOT_SENT" else "UNCONFIRMED"

    /** A review records what a fresh reading showed. It is evidence for the owner, never a confirmation. */
    fun reviewNote(requested: String, observed: String): String =
        "Reviewed: the inverter showed $observed (requested $requested). Not counted as confirmed."
}

data class Cmd(val id: Long, val time: Long, val source: Source, val key: String, val from: String, val to: String,
               val dataAgeMin: Long, val state: CmdState, val note: String, val opId: String? = null)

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
        if (!recovered) { runner(dao).recover(); recovered = true }
        return dao
    }

    @Volatile private var production: CommandRunner? = null
    @Synchronized private fun runner(dao: pk.nisar.solarmaster.data.db.OperationDao): CommandRunner =
        production ?: CommandRunner(dao, ProductionInverter, ProductionLink, System::currentTimeMillis, { Store.loadGeneration() },
            { Store.secureOk }, { SystemProfile.current() }).also { production = it }

    fun all(): List<Cmd> {
        val recent = journal().recent().map {
            Cmd(it.id,it.time,Source.valueOf(it.source),it.setting,it.oldValue,it.requested,it.dataAge,CmdState.valueOf(it.state),it.note,it.opId)
        }
        val legacy = parse(Store.s("cmd_journal","")).map {
            if (it.state in setOf(CmdState.REQUESTED,CmdState.ACCEPTED))
                it.copy(state=CmdState.UNCONFIRMED,note="Earlier session ended before confirmation") else it
        }
        return (recent+legacy).take(200)
    }


    /** See [CommandRunner.review]. */
    suspend fun review(localId: Long?, commandId: String?, key: String, requested: String, generation: String,
                       aimedAt: String? = null): String = withContext(Dispatchers.IO) { runner(journal()).review(localId, commandId, key, requested, generation, aimedAt) }

    /** See [CommandRunner.execute]. Refuse concurrent requests. Never queue a previously authorized write behind a newer observation. */
    suspend fun execute(source: Source, key: String, from: String, to: String, generation: String): Receipt =
        withContext(Dispatchers.IO) { runner(journal()).execute(source, key, from, to, generation) }
}

/** The inverter provider, as the command door uses it. */
object ProductionInverter : InverterPort {
    override fun settings(generation: String) = SolarApi.settings(generation)
    override fun status(generation: String) = SolarApi.status(generation)
    override fun write(key: String, value: String, generation: String) { SolarApi.setSetting(key, value, generation) }
    override fun hasBudget(calls: Int) = SolarApi.hasBudget(calls)
}

/** The installation link and equipment identity, as the command door uses them. */
object ProductionLink : CommandLinkPort {
    private val repo get() = pk.nisar.solarmaster.data.DeviceLinkRepository
    private val inverter = pk.nisar.solarmaster.data.EquipmentIdentity.INVERTER
    override val member: Boolean get() = repo.member
    override fun equipmentEnsure() = pk.nisar.solarmaster.data.EquipmentIdentity.ensure(inverter)
    override fun equipmentCurrent() = pk.nisar.solarmaster.data.EquipmentIdentity.current(inverter)
    override fun session(equipment: String?): OperationSession? = repo.commandSession(equipment)
    override fun begin(s: OperationSession, id: String, key: String, from: String, to: String) =
        repo.beginCommand(s as pk.nisar.solarmaster.data.DeviceLinkRepository.CommandSession, id, key, from, to)
    override fun finish(s: OperationSession, id: String, outcome: String) =
        repo.finishCommand(s as pk.nisar.solarmaster.data.DeviceLinkRepository.CommandSession, id, outcome)
    override fun review(s: OperationSession, id: String, observed: String, alreadyReviewedIsOk: Boolean) =
        repo.reviewCommand(s as pk.nisar.solarmaster.data.DeviceLinkRepository.CommandSession, id, observed, alreadyReviewedIsOk)
}
