package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException

/*
 * Phone side of the optional server's status and non-secret settings sync. Nothing here switches equipment, and nothing here is
 * called by the existing control paths. The Transport supplies the timeouts (see OkHttpTransport).
 * Owner rule: manual controls always win (see OfflineFallback).
 */

/** What the phone may say about the server. Anything that is not clearly fresh is not "connected". */
enum class ServerState { CONNECTED, STALE, UNREACHABLE }

object ServerStateRules {
    const val FRESH_MS = DeviceRoles.MAX_STATE_AGE_MS
    const val STALE_UNTIL_MS = 300_000L

    /** [lastOkMs] is the monotonic time of the last good status answer; [lastAttemptOk] is false when the newest attempt failed. */
    fun classify(lastOkMs: Long?, lastAttemptOk: Boolean, serverFault: Boolean, nowMs: Long): ServerState {
        if (lastOkMs == null) return ServerState.UNREACHABLE
        val age = nowMs - lastOkMs
        return when {
            age < 0 || age > STALE_UNTIL_MS -> ServerState.UNREACHABLE
            serverFault || !lastAttemptOk || age > FRESH_MS -> ServerState.STALE
            else -> ServerState.CONNECTED
        }
    }
}

object Backoff {
    /** 1 s, 2 s, 4 s, 8 s ... capped at 30 s. [attempt] counts from 0. */
    fun delayMs(attempt: Int): Long = (1000L shl attempt.coerceIn(0, 5)).coerceAtMost(30_000L)
}

/** Runs [block] up to [maxAttempts] times while it reports "retry". [sleep] is injected so tests do not wait. */
fun <T> retryWithBackoff(maxAttempts: Int, sleep: (Long) -> Unit, retry: (T) -> Boolean, block: () -> T): T {
    var last = block()
    var attempt = 1
    while (attempt < maxAttempts && retry(last)) {
        sleep(Backoff.delayMs(attempt - 1))
        last = block()
        attempt++
    }
    return last
}

/** Secrets never enter this app through settings sync: only these keys are carried, and any secret-looking key is dropped. */
object SyncSchema {
    val ALLOWED_KEYS = setOf("maxChargeA", "baseChargeA", "reservePct", "runwayFloorPct", "minRunwayMin", "solarOnW", "solarOffW",
        "heavyExternalW", "dwellMin", "unitsTargets", "schedules")
    private val SECRETISH = Regex("key|token|secret|pass|pwd|hash|credential|auth|cert|seed|pin$", RegexOption.IGNORE_CASE)

    fun looksSecret(name: String): Boolean = SECRETISH.containsMatchIn(name)

    /** True when any object key, at any depth, looks like a secret. */
    fun containsSecretKey(v: Any?): Boolean = when (v) {
        is JSONObject -> v.keys().asSequence().any { looksSecret(it) || containsSecretKey(v.opt(it)) }
        is JSONArray -> (0 until v.length()).any { containsSecretKey(v.opt(it)) }
        else -> false
    }

    fun mayCarry(key: String, value: Any?): Boolean = key in ALLOWED_KEYS && !looksSecret(key) && !containsSecretKey(value)
}

/** Settings as the server holds them. [values] maps an allowed key to its JSON text ("null" when the owner must still set it). */
data class ConfigSnapshot(val version: Long, val values: Map<String, String>, val ownerMustSet: List<String>, val droppedKeys: Int = 0)

sealed class PushOutcome {
    data class Applied(val version: Long) : PushOutcome()
    /** The server moved on. Nothing was written; the owner must look at [latest] and decide. */
    data class Conflict(val latest: ConfigSnapshot?) : PushOutcome()
    data class Rejected(val reason: String) : PushOutcome()
    object Unreachable : PushOutcome()
    object NotLinked : PushOutcome()
}

sealed class PullOutcome {
    data class Got(val snapshot: ConfigSnapshot) : PullOutcome()
    object Unreachable : PullOutcome()
    object NotLinked : PullOutcome()
    data class Failed(val reason: String) : PullOutcome()
}

/** Result of one status read, for [ServerStateRules]. */
data class StatusReading(val ok: Boolean, val serverFault: Boolean, val reason: String?)

/**
 * Reads server status and versioned non-secret settings. GETs are retried with backoff; the settings write is sent once,
 * because a repeated write after a lost answer would come back as a conflict and must be looked at by the owner anyway.
 * The endpoint paths for settings are [CONFIG_PATH]; the server module exists but its HTTP route may not be wired yet, in
 * which case pulls report Failed("http_404") and the phone simply keeps its local settings.
 */
class ServerStatusClient(
    private val transport: Transport,
    private val token: () -> String?,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val attempts: Int = 3,
) {
    companion object {
        const val STATUS_PATH = "/api/device/status"
        const val CONFIG_PATH = "/api/device/config"
    }

    private class Raw(val reply: HttpReply?, val notLinked: Boolean)

    private fun once(method: String, path: String, body: String?): Raw {
        val t = token()
        if (t.isNullOrEmpty()) return Raw(null, true)
        return try { Raw(transport.call(method, path, t, body), false) } catch (e: IOException) { Raw(null, false) }
    }

    private fun get(path: String): Raw = retryWithBackoff(attempts, sleep, { r -> !r.notLinked && (r.reply == null || r.reply.code >= 500) }) { once("GET", path, null) }

    fun readStatus(): StatusReading {
        val r = get(STATUS_PATH)
        val reply = r.reply ?: return StatusReading(false, false, if (r.notLinked) "not_linked" else "unreachable")
        if (reply.code !in 200..299) return StatusReading(false, false, "http_${reply.code}")
        return try {
            val state = JSONObject(reply.body).getString("state")
            StatusReading(true, state == "journal_corrupt" || state == "journal_fault", null)
        } catch (e: Exception) { StatusReading(false, false, "bad_answer") }
    }

    fun pullSettings(): PullOutcome {
        val r = get(CONFIG_PATH)
        val reply = r.reply ?: return if (r.notLinked) PullOutcome.NotLinked else PullOutcome.Unreachable
        if (reply.code !in 200..299) return PullOutcome.Failed("http_${reply.code}")
        return ConfigParsing.snapshot(reply.body)?.let { PullOutcome.Got(it) } ?: PullOutcome.Failed("bad_answer")
    }

    /** [patch] maps allowed keys to JSON text. [expectedVersion] is the version the owner edited from. */
    fun pushSettings(expectedVersion: Long, patch: Map<String, String>): PushOutcome {
        val body = ConfigParsing.patchBody(expectedVersion, patch) ?: return PushOutcome.Rejected("not_allowed")
        val r = once("POST", CONFIG_PATH, body)
        if (r.notLinked) return PushOutcome.NotLinked
        val reply = r.reply ?: return PushOutcome.Unreachable
        return when {
            reply.code in 200..299 -> try { PushOutcome.Applied(JSONObject(reply.body).getLong("version")) } catch (e: Exception) { PushOutcome.Rejected("bad_answer") }
            reply.code == 409 -> PushOutcome.Conflict(ConfigParsing.snapshot(reply.body))
            else -> {
                val why = try { JSONObject(reply.body).optString("reason", "") } catch (e: Exception) { "" }
                PushOutcome.Rejected(why.ifEmpty { "http_${reply.code}" })
            }
        }
    }
}

object ConfigParsing {
    private fun jsonText(v: Any?): String = if (v == null || v == JSONObject.NULL) "null" else v.toString()

    /** Accepts {version, values:{...}, ownerMustSet:[...]}. Keys that are not allowed or look secret are dropped and counted. */
    fun snapshot(text: String): ConfigSnapshot? = try {
        val j = JSONObject(text)
        val version = j.getLong("version")
        val vals = j.getJSONObject("values")
        val out = LinkedHashMap<String, String>()
        var dropped = 0
        for (k in vals.keys().asSequence().toList().sorted()) {
            val v = vals.opt(k)
            if (SyncSchema.mayCarry(k, v)) out[k] = jsonText(v) else dropped++
        }
        val must = j.optJSONArray("ownerMustSet")
        val mustList = if (must == null) emptyList() else (0 until must.length()).map { must.getString(it) }.filter { it in SyncSchema.ALLOWED_KEYS }
        if (version >= 0) ConfigSnapshot(version, out, mustList, dropped) else null
    } catch (e: Exception) { null }

    /** null when any key is not allowed or any value is malformed or carries a secret-looking key. */
    fun patchBody(expectedVersion: Long, patch: Map<String, String>): String? {
        if (patch.isEmpty() || expectedVersion < 0) return null
        val p = JSONObject()
        try {
            for ((k, text) in patch) {
                val v = JSONTokener(text).nextValue()
                if (!SyncSchema.mayCarry(k, v)) return null
                p.put(k, v)
            }
        } catch (e: Exception) { return null }
        return JSONObject().put("expectedVersion", expectedVersion).put("patch", p).toString()
    }
}

/** Which settings version this phone has applied, and whether the server has a newer one. Pure. */
object SettingsVersionView {
    fun label(applied: Long?, server: Long?): String = when {
        applied == null && server == null -> "Settings: not synced"
        applied == null -> "Settings: server v$server not applied yet"
        server == null -> "Settings: applied v$applied (server not checked)"
        server > applied -> "Settings: applied v$applied, server has v$server"
        server < applied -> "Settings: applied v$applied is newer than server v$server, check the server"
        else -> "Settings: applied v$applied (up to date)"
    }
}

/** What the phone does about the grid breaker, given the server state. */
enum class FallbackAction {
    /** The owner pressed a control: it is carried out whatever the server says. Manual controls always win. */
    MANUAL_WINS,
    /** The server is fine: the existing logic decides exactly as before. */
    NO_RESTRICTION,
    /** The server is gone or old and nothing was asked: keep doing what the phone does locally. No new breaker action. */
    KEEP_LOCAL,
    /** An automatic breaker change was wanted but the situation is not clear: do nothing and alert the owner. */
    HOLD_AND_ALERT,
}

data class FallbackDecision(val action: FallbackAction, val showBanner: Boolean) {
    /** Never true because the server is gone. */
    val mayAutoSwitchBreaker: Boolean get() = action == FallbackAction.NO_RESTRICTION
}

object OfflineFallback {
    /**
     * [manualCommand]: the owner explicitly asked for this change just now.
     * [autoWantsBreakerChange]: some automatic logic would like to switch the grid breaker.
     * [localStateKnown]: the phone has a fresh, trusted reading of the inverter and breaker.
     */
    fun decide(server: ServerState, manualCommand: Boolean, autoWantsBreakerChange: Boolean, localStateKnown: Boolean): FallbackDecision {
        val banner = server != ServerState.CONNECTED
        return when {
            manualCommand -> FallbackDecision(FallbackAction.MANUAL_WINS, banner)
            autoWantsBreakerChange && (server != ServerState.CONNECTED || !localStateKnown) -> FallbackDecision(FallbackAction.HOLD_AND_ALERT, true)
            server == ServerState.CONNECTED -> FallbackDecision(FallbackAction.NO_RESTRICTION, false)
            else -> FallbackDecision(FallbackAction.KEEP_LOCAL, true)
        }
    }
}

/** Banner wording, kept pure so it can be tested. Null means show nothing. */
object ServerBannerText {
    fun of(state: ServerState, decision: FallbackDecision?): String? = when {
        decision?.action == FallbackAction.HOLD_AND_ALERT -> "Server not confirmed. Automatic breaker change is on hold; nothing was switched. Use manual controls if needed."
        state == ServerState.CONNECTED -> null
        state == ServerState.STALE -> "Server data is old. This phone keeps its current local behaviour and will not switch the breaker on its own."
        else -> "Server unreachable. This phone keeps its current local behaviour and will not switch the breaker on its own."
    }
}
