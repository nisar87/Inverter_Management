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

    /** Writes queued lines to the spool now (before a batch is sealed). */
    fun flush() { (sink as? AsyncDiagSink)?.flush() }

    fun info(cat: DiagCat, code: String, msg: String = "", ctx: Map<String, Any?> = emptyMap()) = event(DiagLevel.INFO, cat, code, msg, ctx)
    fun warn(cat: DiagCat, code: String, msg: String = "", ctx: Map<String, Any?> = emptyMap(), error: Throwable? = null) = event(DiagLevel.WARN, cat, code, msg, ctx, error)
    fun error(cat: DiagCat, code: String, msg: String = "", ctx: Map<String, Any?> = emptyMap(), error: Throwable? = null) = event(DiagLevel.ERROR, cat, code, msg, ctx, error)
    fun critical(cat: DiagCat, code: String, msg: String = "", ctx: Map<String, Any?> = emptyMap(), error: Throwable? = null) = event(DiagLevel.CRITICAL, cat, code, msg, ctx, error)

    /** For a caught exception that is otherwise swallowed. Coroutine cancellation is normal control flow and is not logged. */
    fun caught(cat: DiagCat, site: String, e: Throwable, ctx: Map<String, Any?> = emptyMap()) {
        if (e is kotlinx.coroutines.CancellationException || e is InterruptedException) return
        event(DiagLevel.WARN, cat, site, "", ctx, e)
    }

    /** Times [block]; a run slower than [slowMs] is logged as PERF. A failure is rethrown unchanged (the caller reports it once). */
    inline fun <T> timed(cat: DiagCat, name: String, slowMs: Long, block: () -> T): T {   // inline: also wraps suspending work
        val t0 = System.nanoTime()
        try { return block() }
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
 * Audit item 4: diagnostics must not slow the app. Lines are queued and written by one background thread; the caller only builds
 * the event. A full queue drops the line and counts it (reported as one "diag.overflow" line). CRITICAL lines bypass the queue
 * and are written synchronously (a crash must reach the disk before the process dies), after anything still queued.
 */
class AsyncDiagSink(private val inner: DiagSink, capacity: Int = 2000) : DiagSink {
    private val queue = java.util.concurrent.LinkedBlockingQueue<DiagEvent>(capacity)
    private val writeLock = Any()
    private val overflow = java.util.concurrent.atomic.AtomicLong()
    val dropped: Long get() = overflow.get()
    private val worker = Thread({
        while (true) {
            val e = try { queue.take() } catch (_: InterruptedException) { return@Thread }
            synchronized(writeLock) { runCatching { inner.write(e) } }
        }
    }, "diag-writer").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }

    override fun write(e: DiagEvent) {
        if (e.level == DiagLevel.CRITICAL) { flush(); synchronized(writeLock) { runCatching { inner.write(e) } }; return }
        if (!queue.offer(e)) overflow.incrementAndGet()
    }

    /** Everything queued so far is written before this returns. */
    fun flush() = synchronized(writeLock) {
        while (true) { val e = queue.poll() ?: break; runCatching { inner.write(e) } }
        val lost = overflow.getAndSet(0)
        if (lost > 0) runCatching { inner.write(DiagEvent(Diag.clock(), 0, DiagLevel.WARN, DiagCat.APP, "diag.overflow", "", null, Diag.session, Diag.version, Diag.build, mapOf("count" to lost))) }
        Unit
    }
}

/**
 * The local spool, in two parts so routine volume can never push out a crash report (audit item 4):
 *  - routine/: INFO, WARN and ERROR lines, at most [maxBytes]; when full the oldest segment is dropped;
 *  - critical/: CRITICAL lines (crashes, crash loops), at most [criticalBytes], evicted only by newer critical lines.
 * Losses are counted in state.json (they survive a restart) and reported in the next batch.
 *
 * Sealing is two-phase: [snapshot] closes the current segments (new lines go to new files) and returns the closed files; they are
 * deleted only by [commit], which the uploader calls after the sealed batch is durably on disk. An interruption in between keeps
 * the lines (at worst they are sealed twice; the intake removes duplicates by session and sequence).
 * ERROR and CRITICAL lines are synced to storage as they are written; routine lines are not (that would cost a disk flush each).
 */
class DiagSpool(private val dir: File, private val segmentBytes: Long = 256 * 1024, private val maxBytes: Long = 4L * 1024 * 1024,
                private val criticalBytes: Long = 512 * 1024) : DiagSink {
    private val routine = File(dir, "routine").apply { mkdirs() }
    private val critical = File(dir, "critical").apply { mkdirs() }
    private val stateFile = File(dir, "state.json")
    private val lock = Any()
    private var counter = 0
    private val closed = HashSet<String>()             // segments handed out by snapshot: never appended to again
    private val name = Regex("seg-\\d{13}-\\d{6}\\.jsonl")

    init { dir.mkdirs(); File(dir, "routine").mkdirs(); File(dir, "critical").mkdirs() }
    private fun segments(d: File) = (d.listFiles { f -> name.matches(f.name) } ?: emptyArray()).sortedBy { it.name }

    private fun state(): JSONObject = runCatching { JSONObject(stateFile.readText()) }.getOrDefault(JSONObject())
    private fun addDropped(key: String, n: Long) { val s = state(); s.put(key, s.optLong(key) + n); durableWrite(stateFile, s.toString().toByteArray()) }

    /** Segments dropped because the spool was full: routine, critical. */
    fun dropped(): Pair<Long, Long> = synchronized(lock) { state().let { it.optLong("routine") to it.optLong("critical") } }

    override fun write(e: DiagEvent) {
        val critical = e.level == DiagLevel.CRITICAL
        append(e.json().toString(), e.ts, critical, sync = critical || e.level == DiagLevel.ERROR)
    }

    fun append(line: String, now: Long, critical: Boolean = false, sync: Boolean = false) = synchronized(lock) {
        val d = if (critical) this.critical else routine
        var cur = segments(d).lastOrNull()?.takeIf { it.name !in closed }
        if (cur == null || cur.length() + line.length + 1 > segmentBytes) cur = File(d, "seg-%013d-%06d.jsonl".format(now, (counter++ % 1_000_000)))
        java.io.FileOutputStream(cur, true).use { it.write((line + "\n").toByteArray()); if (sync) it.fd.sync() }
        val limit = if (critical) criticalBytes else maxBytes
        var all = segments(d); var total = all.sumOf { it.length() }; var lost = 0L
        while (total > limit && all.size > 1) { total -= all[0].length(); closed.remove(all[0].name); all[0].delete(); all = all.drop(1); lost++ }
        if (lost > 0) addDropped(if (critical) "critical" else "routine", lost)
        Unit
    }

    fun size(): Long = synchronized(lock) { segments(routine).sumOf { it.length() } + segments(critical).sumOf { it.length() } }

    data class Snapshot(val lines: List<String>, val files: List<File>, val droppedRoutine: Long, val droppedCritical: Long, val critical: Boolean)

    /** Closes the current segments and returns them, critical first, oldest first, up to about [maxBytes] of routine lines. */
    fun snapshot(maxBytes: Long = Long.MAX_VALUE): Snapshot = synchronized(lock) {
        val crit = segments(critical); val rout = segments(routine)
        val take = ArrayList<File>(crit); var bytes = 0L
        for (f in rout) { if (bytes > 0 && bytes + f.length() > maxBytes) break; take += f; bytes += f.length() }
        take.forEach { closed += it.name }
        val lines = take.flatMap { f -> runCatching { f.readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList()) }
        val (dr, dc) = state().let { it.optLong("routine") to it.optLong("critical") }
        Snapshot(lines, take, dr, dc, crit.isNotEmpty())
    }

    /** Deletes the snapshot's segments and forgets the losses it reported. Called only after its batch is durably stored. */
    fun commit(s: Snapshot) = synchronized(lock) {
        s.files.forEach { closed.remove(it.name); it.delete() }
        if (s.droppedRoutine > 0 || s.droppedCritical > 0) {
            val st = state(); st.put("routine", (st.optLong("routine") - s.droppedRoutine).coerceAtLeast(0)); st.put("critical", (st.optLong("critical") - s.droppedCritical).coerceAtLeast(0))
            durableWrite(stateFile, st.toString().toByteArray())
        }
        Unit
    }

    companion object {
        /** Write to a temporary file, sync it, rename over the target, sync the directory: the file is either old or new, never partial. */
        fun durableWrite(target: File, bytes: ByteArray) {
            val tmp = File(target.parentFile, target.name + ".tmp")
            java.io.FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            check(tmp.renameTo(target)) { "rename failed" }
            runCatching { java.nio.channels.FileChannel.open(target.parentFile!!.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) } }
        }
    }
}
