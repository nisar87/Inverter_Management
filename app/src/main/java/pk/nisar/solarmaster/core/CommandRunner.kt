package pk.nisar.solarmaster.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import pk.nisar.solarmaster.data.Setting
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.data.db.InverterOperation
import pk.nisar.solarmaster.data.db.OperationDao

/** Result of one setting write: the settings read back and whether this run's own read-back confirmed the change. */
data class Receipt(val settings: List<Setting>, val confirmed: Boolean)

/**
 * Everything one inverter operation is bound to (CP1-02): installation, authority generation, installation scope and equipment
 * identity, captured once. [current] turns false as soon as any of them changes.
 */
interface OperationSession {
    val standalone: Boolean
    val generation: Long?
    val scope: String
    val equipment: String?
    fun current(): Boolean
}

/** The inverter provider. Every call is checked by the provider client against the configuration generation. */
interface InverterPort {
    fun settings(generation: String): List<Setting>
    fun status(generation: String): Status
    fun write(key: String, value: String, generation: String)
    /** True when the whole command (settings, status, write, read-back) fits in the rolling-minute request budget (audit NEW-03). */
    fun hasBudget(calls: Int): Boolean = true
}

/** The installation link and equipment identity, as the command door needs them. */
interface CommandLinkPort {
    val member: Boolean
    fun equipmentEnsure(): String?
    fun equipmentCurrent(): String?
    fun session(equipment: String?): OperationSession?
    /** Takes the server's single command lease; null when allowed, otherwise a plain refusal. Standalone sessions always get null. */
    fun begin(s: OperationSession, id: String, key: String, from: String, to: String): String?
    /** Reports the result under the same session; publishes nothing when the session is no longer current. */
    fun finish(s: OperationSession, id: String, outcome: String)
    fun review(s: OperationSession, id: String, observed: String, alreadyReviewedIsOk: Boolean): String?
}

/**
 * The one door for inverter setting writes (AUD-03, CP1-02). Phases are durable and ordered: PREPARED (recorded, nothing leased or
 * sent) → lease → REQUESTED (about to send) → ACCEPTED (provider answered) → CONFIRMED / UNCONFIRMED. NOT_SENT and BLOCKED are
 * definitive. Nothing is ever retried, and an operation's result is published only under the session it was captured with.
 */
class CommandRunner(
    private val dao: OperationDao,
    private val inverter: InverterPort,
    private val link: CommandLinkPort,
    private val now: () -> Long,
    private val loadGeneration: () -> String,
    private val secureOk: () -> Boolean,
    private val profile: () -> SystemProfile?,
    private val readbackDelayMs: Long = 4000,
    private val newId: () -> String = { "c" + java.util.UUID.randomUUID().toString().replace("-", "").take(30) },
    /** Where lease releases after a restart run; production uses a background thread, tests run them inline. */
    private val background: (() -> Unit) -> Unit = { Thread(it).start() }
) {
    private val active = Mutex()

    /**
     * After a restart: an operation that never reached REQUESTED was not sent; anything later is uncertain. The server lease of an
     * unsent operation is released only under the exact installation scope and authority generation it was recorded with; anything
     * else is left for the server to lapse into "needs review".
     */
    fun recover() {
        val unsent = dao.prepared()
        dao.recover()
        if (unsent.isEmpty() || !link.member) return
        background {
            val session = link.session(null)
            if (session != null) unsent.filter { it.opId != null && it.scope == session.scope && it.authorityGen == session.generation }
                .forEach { link.finish(session, it.opId!!, "REJECTED") }
        }
    }

    suspend fun execute(source: Source, key: String, from: String, to: String, generation: String): Receipt {
        check(active.tryLock()) { "Another change is awaiting confirmation." }
        try {
            check(!source.auto && secureOk() && generation.isNotBlank() && generation == loadGeneration()) {
                "Manual review of the current inverter is required."
            }
            // No new write to a setting whose earlier write is still uncertain: the owner reviews it first (Activity → Changes).
            check(dao.unconfirmed(key) == 0) { "An earlier change to this setting was never confirmed. Review it in Activity → Changes first." }
            // The whole command needs four requests; if they do not fit, nothing starts, so the read-back can never be refused after a write.
            check(inverter.hasBudget(5)) { "Too many requests just now. Wait a minute and try again. Nothing was sent." }
            val observed = inverter.settings(generation).singleOrNull { it.key == key }
            val status = inverter.status(generation)
            val t = now()
            val block = when {
                observed == null || observed.value != from -> "The inverter setting changed. Refresh and review."
                to !in observed.options -> "The requested value is unavailable."
                else -> Commands.gate(source, status, t, key, to, observed.options, profile())
            }
            val linked = link.member
            // 0. One captured session binds the record, lease, send, read-back and result.
            val equipment = link.equipmentEnsure()
            val session = link.session(equipment) ?: error("This phone is not the confirmed controller right now. Nothing was sent.")
            val opId = newId()
            // 1. The durable record comes first.
            val id = dao.reserve(InverterOperation(generation = generation, time = t, source = source.name, setting = key,
                oldValue = from, requested = to, dataAge = status.updateAgeMin, state = if (block == null) "PREPARED" else "BLOCKED", note = block.orEmpty(),
                opId = opId, scope = session.scope, authorityGen = session.generation, equipmentId = equipment))
            check(block == null) { block.orEmpty() }
            fun notSent(why: String, releaseLease: Boolean): Nothing {
                dao.transition(id, "PREPARED", "NOT_SENT", why.take(200))
                if (linked && releaseLease) link.finish(session, opId, "REJECTED")
                error("$why Nothing was sent.")
            }
            if (linked && equipment == null) notSent("The installation's equipment identity is not known yet.", releaseLease = false)
            // 2. Lease. A refusal means nothing was sent; a lost reply may leave a lease, released best effort.
            link.begin(session, opId, key, from, to)?.let { notSent(it, releaseLease = true) }
            // 3. About to send: still the very session the lease was taken under, and the same configuration.
            if (!session.current() || generation != loadGeneration()) notSent("This phone's authority or the inverter configuration changed.", releaseLease = true)
            check(dao.transition(id, "PREPARED", "REQUESTED", "") == 1) { "The change record moved unexpectedly. Nothing was sent." }
            var phase = "REQUESTED"
            try {
                inverter.write(key, to, generation)
                check(dao.transition(id, phase, "ACCEPTED", "") == 1)
                phase = "ACCEPTED"
                delay(readbackDelayMs)
                val settings = inverter.settings(generation)
                // Confirmed only by this run's own read-back under the same session and configuration; otherwise uncertain.
                val confirmed = generation == loadGeneration() && session.current() && settings.singleOrNull { it.key == key }?.value == to
                check(dao.transition(id, phase, if (confirmed) "CONFIRMED" else "UNCONFIRMED", "") == 1)
                if (linked) link.finish(session, opId, if (confirmed) "CONFIRMED" else "UNCONFIRMED")
                return Receipt(settings, confirmed)
            } catch (e: Exception) {
                val next = CommandOutcome.afterFailure(phase, e)
                dao.transition(id, phase, next, if (next == "NOT_SENT") "Not sent: ${e.message.orEmpty()}".take(200)
                    else "Outcome uncertain. Check the inverter before any further change.")
                if (linked) link.finish(session, opId, if (next == "NOT_SENT") "REJECTED" else "UNCONFIRMED")
                throw e
            }
        } finally {
            active.unlock()
        }
    }

    /**
     * Evidence-based recovery of an uncertain write. The current controller (or a standalone phone) reads the setting fresh and
     * records what it shows. Nothing is sent to the inverter, nothing is retried, and the result is REVIEWED, never CONFIRMED.
     * A write aimed at earlier equipment is never checked against replacement equipment. [aimedAt] is the equipment a shared
     * operation was aimed at when this phone has no record of its own.
     */
    suspend fun review(localId: Long?, commandId: String?, key: String, requested: String, generation: String, aimedAt: String?): String {
        check(active.tryLock()) { "Another change is awaiting confirmation." }
        try {
            check(secureOk() && generation.isNotBlank() && generation == loadGeneration()) { "Manual review of the current inverter is required." }
            val equipment = link.equipmentCurrent()
            val session = link.session(equipment) ?: error("Only the controller phone can review a change.")
            val target = localId?.let { dao.byId(it)?.equipmentId } ?: aimedAt
            check(target == null || target == equipment) { "This change was aimed at equipment that has since been replaced. It cannot be checked against the new equipment." }
            check(equipment != null || !link.member) { "The installation's equipment identity is not known yet. Try again shortly." }
            val observed = inverter.settings(generation).singleOrNull { it.key == key }?.value
                ?: error("The inverter did not report this setting. Nothing was recorded.")
            check(generation == loadGeneration() && session.current()) { "The inverter configuration or this phone's authority changed. Nothing was recorded." }
            if (commandId != null && link.member) link.review(session, commandId, observed, alreadyReviewedIsOk = localId != null)?.let { error(it) }
            val note = CommandOutcome.reviewNote(requested, observed)
            if (localId != null) check(dao.transition(localId, "UNCONFIRMED", "REVIEWED", note) == 1) { "This change was already reviewed." }
            return note
        } finally {
            active.unlock()
        }
    }
}
