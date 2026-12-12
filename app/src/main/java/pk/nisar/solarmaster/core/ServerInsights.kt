package pk.nisar.solarmaster.core

import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate
import java.time.format.DateTimeParseException

/*
 * Read-only server facts for the phone (backup state, meter, AI need) and the meter reading entry.
 * Nothing here switches equipment or touches electrical settings. A 404 means "not set up on the server" and is never an error.
 */

/** Answer of one read. [NotSetUp] (HTTP 404, or the feature is switched off) is quiet: no banner, no error text. */
sealed class Fetch<out T> {
    data class Got<T>(val value: T) : Fetch<T>()
    object NotSetUp : Fetch<Nothing>()
    object NotLinked : Fetch<Nothing>()
    object Unreachable : Fetch<Nothing>()
    data class Unavailable(val reason: String) : Fetch<Nothing>()
}

/** [state] is one of ok, due, locked, failing, disabled (anything else is kept as "unknown"). */
data class BackupInfo(val state: String, val lastSuccessAt: Long?)

data class MeterInfo(val meterId: String, val used: Double?, val remaining: Double?, val level: String, val daysLeft: Int?, val lastReadingDate: String?)

/** [aiNeed] is 0..1; 1 means the app still needs the paid AI fully. */
data class PlaybookInfo(val aiNeed: Double?)

object ServerInfoParsing {
    private val BACKUP_STATES = setOf("ok", "due", "locked", "failing", "disabled")
    private val LEVELS = setOf("ok", "watch", "warn", "critical", "over")

    private fun num(j: JSONObject, k: String): Double? = if (j.isNull(k)) null else (j.opt(k) as? Number)?.toDouble()?.takeIf { it.isFinite() }

    fun backup(text: String): BackupInfo? = try {
        val j = JSONObject(text)
        val s = j.optString("state", "")
        val state = if (s in BACKUP_STATES) s else "unknown"
        BackupInfo(state, num(j, "lastSuccessAt")?.toLong())
    } catch (e: Exception) { null }

    fun meter(text: String): MeterInfo? = try {
        val j = JSONObject(text)
        val level = j.optString("level", "")
        if (level !in LEVELS) null
        else MeterInfo(j.optString("meterId", "").take(40), num(j, "used"), num(j, "remaining"), level,
            num(j, "daysLeftInPeriod")?.toInt(), if (j.isNull("lastReadingDate")) null else j.optString("lastReadingDate", "").take(10).ifEmpty { null })
    } catch (e: Exception) { null }

    /** Accepts {aiNeed:{score}}. A missing or out-of-range score is "not known", not an error. */
    fun playbook(text: String): PlaybookInfo? = try {
        val j = JSONObject(text)
        val score = j.optJSONObject("aiNeed")?.let { num(it, "score") }?.takeIf { it in 0.0..1.0 }
        PlaybookInfo(score)
    } catch (e: Exception) { null }
}

/** Plain-words text for the screens. Pure. */
object ServerWords {
    fun backup(f: Fetch<BackupInfo>?): String = when (f) {
        null -> "Checking..."
        is Fetch.Got<BackupInfo> -> when (f.value.state) {
            "ok" -> "OK"
            "due" -> "OK, next backup is due"
            "locked" -> "Locked. The server needs to be unlocked."
            "failing" -> "Failing. Last backup did not work."
            "disabled" -> "Not set up"
            else -> "Unknown"
        }
        else -> unavailable(f)
    }

    fun level(level: String): String = when (level) {
        "ok" -> "OK"
        "watch" -> "Watch"
        "warn" -> "Warning, use is high"
        "critical" -> "Critical, near the limit"
        "over" -> "Over the limit"
        else -> "Unknown"
    }

    fun units(x: Double?): String = if (x == null) "Not known yet" else (if (x % 1.0 == 0.0) x.toLong().toString() else String.format(java.util.Locale.ENGLISH, "%.1f", x)) + " units"

    fun aiNeed(score: Double?): String = when {
        score == null -> "Not known yet"
        score < 0.34 -> "Low. The app has learned most of what it needs."
        score < 0.67 -> "Medium. The app still learns from the AI."
        else -> "High. The app still needs the AI often."
    }

    /** Quiet wording for non-answers. 404 reads "Not set up", not an error. */
    fun unavailable(f: Fetch<*>): String = when (f) {
        is Fetch.NotSetUp -> "Not set up"
        is Fetch.NotLinked -> "This phone is not linked to a server"
        is Fetch.Unreachable -> "Server not reachable"
        is Fetch.Unavailable -> "Not available now"
        else -> "Not available"
    }

    fun lastSeen(lastOkMs: Long?, nowMs: Long): String {
        if (lastOkMs == null) return "Never"
        val s = (nowMs - lastOkMs) / 1000
        return when {
            s < 0 -> "Unknown"
            s < 60 -> "Just now"
            s < 3600 -> "${s / 60} min ago"
            else -> "${s / 3600} h ago"
        }
    }
}

/** What needs the owner's attention on the front page. Empty list means: show nothing. Pure. */
object ServerAttention {
    /**
     * [linked]: this phone is set up for a server at all. If not, nothing is shown (the owner never asked for one).
     * Backup and meter answers that are not [Fetch.Got] (404, unreachable) add no extra line: server state covers reachability.
     */
    fun lines(linked: Boolean, state: ServerState, backup: Fetch<BackupInfo>?, meter: Fetch<MeterInfo>?): List<String> {
        if (!linked) return emptyList()
        val out = ArrayList<String>()
        if (state == ServerState.UNREACHABLE) out += "Server not reachable."
        else if (state == ServerState.STALE) out += "Server data is old."
        (backup as? Fetch.Got<BackupInfo>)?.value?.let {
            if (it.state == "locked") out += "Backup is locked. Unlock the server."
            else if (it.state == "failing") out += "Backup is failing."
        }
        (meter as? Fetch.Got<MeterInfo>)?.value?.let {
            val name = it.meterId.ifEmpty { "B" }
            when (it.level) {
                "warn" -> out += "Meter $name use is high" + left(it)
                "critical" -> out += "Meter $name is near the limit" + left(it)
                "over" -> out += "Meter $name is over the limit."
            }
        }
        return out
    }
    private fun left(m: MeterInfo): String = if (m.remaining != null) ". ${ServerWords.units(m.remaining)} left." else "."
    fun needed(linked: Boolean, state: ServerState, backup: Fetch<BackupInfo>?, meter: Fetch<MeterInfo>?) = lines(linked, state, backup, meter).isNotEmpty()
}

/** Meter reading entry checks, done on the phone before anything is sent. */
sealed class ReadingCheck {
    data class Ok(val date: String, val reading: Double) : ReadingCheck()
    data class Bad(val message: String) : ReadingCheck()
}

object MeterReadingInput {
    private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")
    const val MAX_READING = 99_999_999.0

    fun check(dateText: String, readingText: String, today: LocalDate): ReadingCheck {
        val d = dateText.trim()
        if (!DATE.matches(d)) return ReadingCheck.Bad("Write the date like 2026-12-31.")
        val date = try { LocalDate.parse(d) } catch (e: DateTimeParseException) { return ReadingCheck.Bad("This date is not real. Write it like 2026-12-31.") }
        if (date.isAfter(today)) return ReadingCheck.Bad("The date is in the future.")
        if (date.year < 2000) return ReadingCheck.Bad("The date is too old.")
        val r = readingText.trim().replace(",", "").toDoubleOrNull()
        if (r == null || !r.isFinite()) return ReadingCheck.Bad("Write the meter reading as a number, for example 12345.")
        if (r < 0) return ReadingCheck.Bad("The reading cannot be below 0.")
        if (r > MAX_READING) return ReadingCheck.Bad("The reading is too big. Check the number.")
        return ReadingCheck.Ok(d, r)
    }

    fun body(date: String, reading: Double): String = JSONObject().put("date", date).put("reading", reading).toString()
}

sealed class ReadingOutcome {
    data class Saved(val duplicate: Boolean) : ReadingOutcome()
    /** The server said no. [message] is short plain text for the owner. */
    data class Refused(val message: String) : ReadingOutcome()
    object NotSetUp : ReadingOutcome()
    object NotLinked : ReadingOutcome()
    object Unreachable : ReadingOutcome()
    data class Failed(val message: String) : ReadingOutcome()

    fun text(): String = when (this) {
        is Saved -> if (duplicate) "This reading was already saved." else "Reading saved."
        is Refused -> "Not saved. $message"
        is NotSetUp -> "Meter tracking is not set up on the server."
        is NotLinked -> "This phone is not linked to a server."
        is Unreachable -> "Not saved. The server could not be reached. Try again."
        is Failed -> "Not saved. $message"
    }
}

object ReadingParsing {
    fun outcome(code: Int, body: String): ReadingOutcome = when {
        code == 404 -> ReadingOutcome.NotSetUp
        code in 200..299 -> try { ReadingOutcome.Saved(JSONObject(body).optBoolean("duplicate", false)) } catch (e: Exception) { ReadingOutcome.Failed("The server answer was not clear. Check the meter page.") }
        code == 400 -> {
            val why = try { JSONObject(body).optString("error", "").trim().take(160) } catch (e: Exception) { "" }
            ReadingOutcome.Refused(why.ifEmpty { "The server did not accept this reading." })
        }
        code == 401 -> ReadingOutcome.Failed("This phone is no longer enrolled.")
        else -> ReadingOutcome.Failed("The server had a problem (code $code). Try again later.")
    }
}

/** Read-only GETs and the one reading POST. Same token and timeouts as [ServerStatusClient]. */
class ServerInsightsClient(private val transport: Transport, private val token: () -> String?) {
    companion object {
        const val BACKUP_PATH = "/api/device/backup-status"
        const val METER_PATH = "/api/device/meter"
        const val PLAYBOOK_PATH = "/api/device/playbook"
        const val READING_PATH = "/api/device/meter-reading"
    }

    private fun <T> read(path: String, parse: (String) -> T?): Fetch<T> {
        val t = token()
        if (t.isNullOrEmpty()) return Fetch.NotLinked
        val reply = try { transport.call("GET", path, t, null) } catch (e: IOException) { return Fetch.Unreachable }
        return when {
            reply.code == 404 -> Fetch.NotSetUp
            reply.code !in 200..299 -> Fetch.Unavailable("http_${reply.code}")
            else -> parse(reply.body)?.let { Fetch.Got(it) } ?: Fetch.Unavailable("bad_answer")
        }
    }

    fun backup(): Fetch<BackupInfo> = read(BACKUP_PATH, ServerInfoParsing::backup).let {
        if (it is Fetch.Got<BackupInfo> && it.value.state == "disabled") Fetch.NotSetUp else it
    }
    fun meter(): Fetch<MeterInfo> = read(METER_PATH, ServerInfoParsing::meter)
    fun playbook(): Fetch<PlaybookInfo> = read(PLAYBOOK_PATH, ServerInfoParsing::playbook)

    /** Sent once, never retried: the owner sees the answer and decides. */
    fun sendReading(date: String, reading: Double): ReadingOutcome {
        val t = token()
        if (t.isNullOrEmpty()) return ReadingOutcome.NotLinked
        val reply = try { transport.call("POST", READING_PATH, t, MeterReadingInput.body(date, reading)) } catch (e: IOException) { return ReadingOutcome.Unreachable }
        return ReadingParsing.outcome(reply.code, reply.body)
    }
}
