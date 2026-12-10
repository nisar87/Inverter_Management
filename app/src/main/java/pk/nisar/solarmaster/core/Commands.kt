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
        if (!recovered) {
            // Operations that never reached REQUESTED were not sent; release their server lease so the setting is not left waiting
            // for a review of a write that never happened. Best effort: an unreleased lease lapses to "needs review" on the server.
            val unsent = dao.prepared().mapNotNull { it.opId }
            dao.recover()
            recovered = true
            if (unsent.isNotEmpty() && pk.nisar.solarmaster.data.DeviceLinkRepository.member)
                Thread { unsent.forEach { pk.nisar.solarmaster.data.DeviceLinkRepository.finishCommand(it, "REJECTED") } }.start()
        }
        return dao
    }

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

    data class Receipt(val settings: List<Setting>, val confirmed: Boolean)

    /**
     * Evidence-based recovery of an uncertain write (AUD-03). The current controller (or a standalone phone) reads the setting
     * fresh from the inverter and records what it shows. Nothing is sent to the inverter, nothing is retried, and the result is
     * REVIEWED, never CONFIRMED. A linked phone also records the review on the server, which accepts it only from the current
     * controller; this is also how a new controller clears a change left uncertain by a controller that is gone for good.
     * [localId] is this phone's record, if it has one; [commandId] the shared operation id, if the write was linked.
     */
    suspend fun review(localId: Long?, commandId: String?, key: String, requested: String, generation: String): String = withContext(Dispatchers.IO) {
        check(active.tryLock()) { "Another change is awaiting confirmation." }
        try {
            val dao = journal()
            check(Store.secureOk && generation.isNotBlank() && generation == Store.loadGeneration()) { "Manual review of the current inverter is required." }
            val repo = pk.nisar.solarmaster.data.DeviceLinkRepository
            check(repo.mayDecide()) { "Only the controller phone can review a change." }
            val observed = SolarApi.settings(generation).singleOrNull { it.key == key }?.value
                ?: error("The inverter did not report this setting. Nothing was recorded.")
            check(generation == Store.loadGeneration()) { "The inverter configuration changed. Nothing was recorded." }
            if (commandId != null && repo.member) repo.reviewCommand(commandId, observed, alreadyReviewedIsOk = localId != null)?.let { error(it) }
            val note = CommandOutcome.reviewNote(requested, observed)
            if (localId != null) check(dao.transition(localId, "UNCONFIRMED", "REVIEWED", note) == 1) { "This change was already reviewed." }
            note
        } finally {
            active.unlock()
        }
    }

    /** Refuse concurrent requests. Never queue a previously authorized write behind a newer observation. */
    suspend fun execute(source: Source, key: String, from: String, to: String, generation: String): Receipt = withContext(Dispatchers.IO) {
        check(active.tryLock()) { "Another change is awaiting confirmation." }
        try {
            val dao = journal()
            check(!source.auto && Store.secureOk && generation.isNotBlank() && generation == Store.loadGeneration()) {
                "Manual review of the current inverter is required."
            }
            // No new write to a setting whose earlier write is still uncertain: the owner reviews it first (Activity → Changes).
            check(dao.unconfirmed(key) == 0) { "An earlier change to this setting was never confirmed. Review it in Activity → Changes first." }
            val observed = SolarApi.settings(generation).singleOrNull { it.key == key }
            val status = SolarApi.status(generation)
            val now = System.currentTimeMillis()
            val block = when {
                observed == null || observed.value != from -> "The inverter setting changed. Refresh and review."
                to !in observed.options -> "The requested value is unavailable."
                else -> gate(source,status,now,key,to,observed.options,SystemProfile.current())
            }
            val repo = pk.nisar.solarmaster.data.DeviceLinkRepository
            val shared = "c" + java.util.UUID.randomUUID().toString().replace("-", "").take(30)
            val linked = repo.member
            // 1. The durable record comes first: identity, installation scope, authority generation, setting and expected value.
            val id = dao.reserve(InverterOperation(generation=generation,time=now,source=source.name,setting=key,
                oldValue=from,requested=to,dataAge=status.updateAgeMin,state=if (block==null) "PREPARED" else "BLOCKED",note=block.orEmpty(),
                opId=shared,scope=repo.commandScope(),authorityGen=if (linked) repo.state.value.status?.generation else null))
            check(block==null) { block.orEmpty() }
            // 2. Cross-phone arbitration: with a server link, only the confirmed controller holding the command lease may write.
            //    A refusal means nothing was sent. If the reply was lost the server may hold a lease; it is released best effort.
            repo.beginCommand(shared, key, from, to)?.let { refusal ->
                dao.transition(id,"PREPARED","NOT_SENT",refusal)
                if (linked) repo.finishCommand(shared, "REJECTED")
                error(refusal)
            }
            // 3. About to send.
            check(dao.transition(id,"PREPARED","REQUESTED","") == 1) { "The change record moved unexpectedly. Nothing was sent." }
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
                val next = CommandOutcome.afterFailure(phase, e)
                dao.transition(id,phase,next,if (next == "NOT_SENT") "Not sent: ${e.message.orEmpty()}".take(200)
                    else "Outcome uncertain. Check the inverter before any further change.")
                if (linked) repo.finishCommand(shared, if (next == "NOT_SENT") "REJECTED" else "UNCONFIRMED")
                throw e
            }
        } finally {
            active.unlock()
        }
    }
}
