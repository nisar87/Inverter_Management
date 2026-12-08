package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.SolarApi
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
    private const val KEEP = 200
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

    /** Marks the newest accepted entry for [key] as confirmed or unconfirmed. */
    fun withResult(log: List<Cmd>, key: String, confirmed: Boolean): List<Cmd> {
        val i = log.indexOfFirst { it.key == key && it.state == CmdState.ACCEPTED }
        if (i < 0) return log
        return log.toMutableList().also { it[i] = it[i].copy(state = if (confirmed) CmdState.CONFIRMED else CmdState.UNCONFIRMED) }
    }

    fun all(): List<Cmd> = parse(Store.s("cmd_journal", ""))
    private fun save(l: List<Cmd>) = Store.quiet("cmd_journal", l.take(KEEP).joinToString("\n") { encode(it) })

    /** After a crash, an entry still marked REQUESTED means the app does not know whether the inverter got it. */
    @Synchronized fun reconcileAfterRestart() {
        if (!Store.ready) return
        val l = all()
        val pending = setOf(CmdState.REQUESTED, CmdState.ACCEPTED)
        if (l.none { it.state in pending }) return
        save(l.map { if (it.state in pending) it.copy(state = CmdState.UNCONFIRMED, note = "App stopped before confirmation") else it })
    }

    /** Records, sends and records the answer. Throws what the provider threw. Never retries. */
    @Synchronized fun send(source: Source, key: String, from: String, to: String, status: Status?, options: List<String> = emptyList()): String {
        val now = System.currentTimeMillis()
        val age = status?.updateAgeMin ?: -1
        val id = now
        val st = status ?: pk.nisar.solarmaster.service.Engine.status.value
        val block = gate(source, st, now, key, to, options, if (Store.ready) SystemProfile.current() else null)
            ?: if (options.isEmpty()) "No verified setting options are available" else null
        if (block != null) {
            save(listOf(Cmd(id, now, source, key, from, to, age, CmdState.BLOCKED, block)) + all())
            throw pk.nisar.solarmaster.data.ApiException(-3, "Not sent: $block")
        }
        save(listOf(Cmd(id, now, source, key, from, to, age, CmdState.REQUESTED, "")) + all())
        try {
            val msg = SolarApi.setSetting(key, to)
            save(all().map { if (it.id == id) it.copy(state = CmdState.ACCEPTED, note = msg) else it })
            return msg
        } catch (e: Exception) {
            // A transport failure can happen after the device accepted a POST. Never replay blindly.
            save(all().map { if (it.id == id) it.copy(state = CmdState.UNCONFIRMED, note = "Write outcome unknown; verify the actual setting") else it })
            throw e
        }
    }

    /**
     * Reads the setting back up to [attempts] times, waiting [waitMs] before each, and returns what the inverter shows (or null).
     * At most three requests per change, so the provider's limit is never at risk.
     */
    suspend fun readBack(key: String, expected: String, attempts: Int = 3, waitMs: Long = 4000): String? {
        var shown: String? = null
        for (i in 1..attempts.coerceIn(1, 3)) {
            kotlinx.coroutines.delay(waitMs)
            shown = try { SolarApi.settings().firstOrNull { it.key == key }?.value } catch (e: Exception) { null }
            if (shown == expected) break
        }
        return shown
    }

    @Synchronized fun result(key: String, confirmed: Boolean) { if (Store.ready) save(withResult(all(), key, confirmed)) }
}
