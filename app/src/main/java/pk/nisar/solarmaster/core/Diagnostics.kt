package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * M01: structured diagnostic events. One JSON object per line (JSONL), written to a bounded local spool and later sealed into
 * encrypted batches for the owner's Drive (M02). Every line carries the time, app version/build, a per-process session id, a
 * correlation id linking the steps of one operation, a category, a stable code and a redacted context.
 *
 * Privacy: nothing passes to a line without [DiagRedact]. Credentials registered at runtime (inverter key, Tuya key/id, tokens)
 * are replaced wherever they appear; values under credential-like field names are dropped; tokens, e-mail addresses, phone
 * numbers, URL queries, long hexadecimal/base64 strings and coordinates are masked. Only frames and exception class names are
 * kept from stack traces, plus a redacted message. No telemetry values are logged by the hooks — only codes, counts, durations.
 */
enum class DiagLevel { INFO, WARN, ERROR, CRITICAL }
enum class DiagCat { CRASH, EXCEPTION, PERF, NET, DB, SYNC, INVERTER, TUYA, AI, BACKUP, DECISION, UPDATE, APP }

object DiagRedact {
    const val MASK = "[redacted]"
    private val secrets = java.util.concurrent.CopyOnWriteArraySet<String>()
    /** A credential value known to this process (never logged); replaced wherever it appears. Values under 10 characters are ignored. */
    fun register(value: String?) { val v = value?.trim().orEmpty(); if (v.length >= 10) secrets += v }
    fun forget() = secrets.clear()

    private val sensitiveTokens = setOf("pass", "password", "passwd", "secret", "token", "auth", "authorization", "cookie", "credential", "credentials",
        "key", "private", "signature", "passcode", "pin", "otp", "email", "mail", "phone", "mobile", "address", "addr", "lat", "latitude", "lon", "lng",
        "longitude", "location", "account", "serial", "imei", "mac", "ssid", "bssid", "ip", "host", "reference", "consumer", "iban", "card", "tuya", "owner", "name")
    /** Field names are split into words (camelCase, snake_case) so "description" is not mistaken for "ip". */
    fun sensitiveKey(key: String): Boolean {
        val words = key.split(Regex("(?<=[a-z0-9])(?=[A-Z])|[_\\-. ]+")).map { it.lowercase() }.filter { it.isNotEmpty() }
        return words.any { it in sensitiveTokens } || ("device" in words && "id" in words)
    }
    private val patterns = listOf(
        Regex("(?i)bearer\\s+[A-Za-z0-9._~+/=-]+") to "bearer $MASK",
        Regex("eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}") to MASK,                     // JWT
        Regex("\\b(sk|pk|rk|ghp|gho|ghs|ghu|github_pat|xox[abpr]|AIza|ya29)[A-Za-z0-9_\\-.]{10,}") to MASK,     // provider key shapes
        Regex("-----BEGIN [A-Z ]+-----[\\s\\S]*?-----END [A-Z ]+-----") to MASK,
        Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}") to "[email]",
        Regex("\\?[^\\s\"']*") to "?[query]",                                                                 // URL query strings
        Regex("(?<![\\w.])[+]?\\d[\\d -]{9,}\\d(?![\\w.])") to "[number]",                                      // phone / account / reference numbers
        Regex("\\b-?\\d{1,3}\\.\\d{4,}\\s*,\\s*-?\\d{1,3}\\.\\d{4,}\\b") to "[coordinates]",
        Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b") to "[ip]",
        Regex("\\b[0-9a-fA-F]{16,}\\b") to "[hex]",
        Regex("[A-Za-z0-9+/_-]{32,}={0,2}") to "[blob]",
    )

    fun text(s: String?, max: Int = 300): String {
        if (s == null) return ""
        var t: String = s
        for (v in secrets) if (t.contains(v)) t = t.replace(v, MASK)
        for ((re, rep) in patterns) t = re.replace(t, rep)
        return if (t.length > max) t.take(max) + "…" else t
    }

    /** Context values: numbers and booleans pass, strings are redacted, credential-like names are dropped, nesting is bounded. */
    fun value(key: String, v: Any?, depth: Int = 0): Any? = when {
        sensitiveKey(key) -> MASK
        v == null -> JSONObject.NULL
        v is Number || v is Boolean -> v
        v is Enum<*> -> v.name
        depth >= 2 -> MASK
        v is Map<*, *> -> JSONObject().also { o -> v.entries.take(20).forEach { (k, x) -> o.put(k.toString().take(40), value(k.toString(), x, depth + 1)) } }
        v is Collection<*> -> JSONArray().also { a -> v.take(20).forEach { a.put(value(key, it, depth + 1)) } }
        else -> text(v.toString(), 200)
    }
}

data class DiagEvent(val ts: Long, val seq: Long, val level: DiagLevel, val cat: DiagCat, val code: String, val msg: String,
                     val corr: String?, val session: String, val version: String, val build: Int,
                     val ctx: Map<String, Any?> = emptyMap(), val error: JSONObject? = null) {
    /** A stable key for "the same problem" (category, code, exception type and first app frame) — the issue ledger's key. */
    val fingerprint: String get() = Diag.sha12("${cat.name}|$code|${error?.optString("type")}|${error?.optString("at")}")
    fun json(): JSONObject = JSONObject().put("v", 1).put("ts", ts).put("seq", seq).put("level", level.name).put("cat", cat.name)
        .put("code", DiagRedact.text(code, 60)).put("msg", DiagRedact.text(msg)).put("corr", corr ?: JSONObject.NULL).put("session", session)
        .put("app", version).put("build", build).put("fp", fingerprint)
        .put("ctx", JSONObject().also { o -> ctx.entries.take(24).forEach { (k, v) -> o.put(k.take(40), DiagRedact.value(k, v)) } })
        .apply { error?.let { put("error", it) } }
}

/** Where lines go. The Android app uses [DiagSpool]; tests use a list. */
fun interface DiagSink { fun write(e: DiagEvent) }

object Diag {
    private val random = SecureRandom()
    @Volatile var sink: DiagSink? = null
    @Volatile var version: String = "?"; @Volatile var build: Int = 0
    @Volatile var clock: () -> Long = System::currentTimeMillis
    /** Called for each CRITICAL event (the app asks for an immediate upload). */
    @Volatile var onCritical: (DiagEvent) -> Unit = {}
    val session: String = hex(6)
    private val seq = java.util.concurrent.atomic.AtomicLong()
    private val current = ThreadLocal<String?>()

    /** Per-fingerprint rate limit: after [BURST] lines an hour only a count is kept, flushed as one summary line. */
    const val BURST = 20
    private val window = HashMap<String, IntArray>()   // fp -> [hourIndex, count]

    fun hex(bytes: Int) = ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    fun sha12(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
    fun newCorrelation(prefix: String = "op"): String = "$prefix-${hex(5)}"
    val correlation: String? get() = current.get()

    /** Runs [block] under a correlation id (kept if one is already active), so its events can be traced together. */
    fun <T> correlate(prefix: String, block: (String) -> T): T {
        val outer = current.get(); val id = outer ?: newCorrelation(prefix); current.set(id)
        try { return block(id) } finally { current.set(outer) }
    }

    fun event(level: DiagLevel, cat: DiagCat, code: String, msg: String = "", ctx: Map<String, Any?> = emptyMap(), error: Throwable? = null, corr: String? = correlation) {
        val s = sink ?: return
        try {
            val e = DiagEvent(clock(), seq.incrementAndGet(), level, cat, code, msg, corr, session, version, build, ctx, error?.let(::describe))
            val pass = synchronized(window) {
                val hour = (e.ts / 3_600_000L).toInt(); val w = window.getOrPut(e.fingerprint) { intArrayOf(hour, 0) }
                if (w[0] != hour) {
                    val dropped = w[1] - BURST; w[0] = hour; w[1] = 0
                    if (dropped > 0) s.write(e.copy(level = DiagLevel.INFO, code = "suppressed", msg = "", ctx = mapOf("of" to code, "count" to dropped), error = null))
                }
                if (window.size > 2000) window.clear()
                ++w[1] <= BURST || level == DiagLevel.CRITICAL
            }
            if (!pass) return
            s.write(e)
            if (level == DiagLevel.CRITICAL) runCatching { onCritical(e) }
        } catch (_: Throwable) { /* diagnostics never break the app */ }
    }

    fun info(cat: DiagCat, code: String, msg: String = "", ctx: Map<String, Any?> = emptyMap()) = event(DiagLevel.INFO, cat, code, msg, ctx)
    fun warn(cat: DiagCat, code: String, msg: String = "", ctx: Map<String, Any?> = emptyMap(), error: Throwable? = null) = event(DiagLevel.WARN, cat, code, msg, ctx, error)
    fun error(cat: DiagCat, code: String, msg: String = "", ctx: Map<String, Any?> = emptyMap(), error: Throwable? = null) = event(DiagLevel.ERROR, cat, code, msg, ctx, error)
    fun critical(cat: DiagCat, code: String, msg: String = "", ctx: Map<String, Any?> = emptyMap(), error: Throwable? = null) = event(DiagLevel.CRITICAL, cat, code, msg, ctx, error)

    /** For a caught exception that is otherwise swallowed. Coroutine cancellation is normal control flow and is not logged. */
    fun caught(cat: DiagCat, site: String, e: Throwable, ctx: Map<String, Any?> = emptyMap()) {
        if (e is kotlinx.coroutines.CancellationException || e is InterruptedException) return
        event(DiagLevel.WARN, cat, site, "", ctx, e)
    }

    /** Times [block]; a run slower than [slowMs] is logged as PERF, a failure as an exception, and the failure is rethrown. */
    fun <T> timed(cat: DiagCat, name: String, slowMs: Long, block: () -> T): T {
        val t0 = System.nanoTime()
        try { return block() }
        catch (e: Throwable) { caught(cat, "$name.failed", e); throw e }
        finally { val ms = (System.nanoTime() - t0) / 1_000_000; if (ms >= slowMs) event(DiagLevel.WARN, DiagCat.PERF, "$name.slow", "", mapOf("ms" to ms, "limitMs" to slowMs, "area" to cat.name)) }
    }

    /** Exception type chain, redacted messages and the first frames (our package first), never local variables or arguments. */
    fun describe(t: Throwable): JSONObject {
        val chain = JSONArray(); var c: Throwable? = t; var n = 0
        while (c != null && n < 4) { chain.put(JSONObject().put("type", c.javaClass.name).put("msg", DiagRedact.text(c.message, 200))); c = c.cause.takeIf { it !== c }; n++ }
        val frames = t.stackTrace
        val ours = frames.firstOrNull { it.className.startsWith("pk.nisar.solarmaster") }
        return JSONObject().put("type", t.javaClass.name).put("at", ours?.let { "${it.className}.${it.methodName}:${it.lineNumber}" } ?: JSONObject.NULL)
            .put("chain", chain).put("stack", JSONArray(frames.take(12).map { "${it.className}.${it.methodName}:${it.lineNumber}" }))
    }
}

/**
 * The local spool: JSONL segments in [dir], each at most [segmentBytes]; the whole spool at most [maxBytes] — when full the oldest
 * segment is dropped (and the loss recorded), so diagnostics can never fill the phone. Writes are appended and flushed per line.
 */
class DiagSpool(private val dir: File, private val segmentBytes: Long = 256 * 1024, private val maxBytes: Long = 4L * 1024 * 1024) : DiagSink {
    init { dir.mkdirs() }
    private val lock = Any()
    private fun segments() = (dir.listFiles { f -> f.name.matches(Regex("seg-\\d{13}-\\d{6}\\.jsonl")) } ?: emptyArray()).sortedBy { it.name }
    private var counter = 0
    /** Segments dropped because the spool was full (reported in the next batch). */
    @Volatile var dropped = 0L; private set

    override fun write(e: DiagEvent) { append(e.json().toString(), e.ts) }

    fun append(line: String, now: Long) = synchronized(lock) {
        var cur = segments().lastOrNull()
        if (cur == null || cur.length() + line.length + 1 > segmentBytes) cur = File(dir, "seg-%013d-%06d.jsonl".format(now, (counter++ % 1_000_000)))
        java.io.FileOutputStream(cur, true).use { it.write((line + "\n").toByteArray()); it.fd.sync() }
        var all = segments(); var total = all.sumOf { it.length() }
        while (total > maxBytes && all.size > 1) { total -= all[0].length(); dropped++; all[0].delete(); all = all.drop(1) }
    }

    fun size(): Long = synchronized(lock) { segments().sumOf { it.length() } }

    /**
     * Takes every spooled line out of the spool atomically (appends wait), oldest first, at most [maxBytes] of them; the caller
     * seals them into a batch that is itself persisted before anything is uploaded, so nothing is lost if the upload fails.
     */
    fun drain(maxBytes: Long = Long.MAX_VALUE): Pair<List<String>, Long> = synchronized(lock) {
        val out = ArrayList<String>(); var bytes = 0L
        for (f in segments()) {
            if (bytes > 0 && bytes + f.length() > maxBytes) break
            runCatching { f.readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList()).let { out += it }
            bytes += f.length(); f.delete()
        }
        val d = dropped; dropped = 0
        out to d
    }
}
