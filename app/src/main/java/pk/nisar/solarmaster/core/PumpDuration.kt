package pk.nisar.solarmaster.core

/** One pump-like episode as observed (a lower bound on the true run: only sampled intervals count). */
data class EpisodeSpan(val fromMs: Long, val throughMs: Long) {
    val minutes: Int get() = ((throughMs - fromMs) / 60_000L).toInt()
}

/** A run that is much longer than this installation's own earlier runs. */
data class DurationAlert(val fromMs: Long, val throughMs: Long, val observedMin: Int, val typicalMin: Int,
                         val thresholdMin: Int, val referenceEpisodes: Int, val acknowledged: Boolean = false)

/**
 * Flags pump-like runs that exceed the installation's own history. It never says the pump is faulty or off: a long run
 * can be a large tank, a leak, or something else drawing similar power. Needs enough earlier runs to mean something.
 */
object PumpDuration {
    const val MIN_REFERENCE = 5
    const val MAX_REFERENCE = 30
    const val LOOKBACK_MS = 3L * 86_400_000L
    const val MIN_EXCESS_MIN = 10
    const val RATIO = 2.0
    const val ONGOING_GAP_MS = 3 * 60_000L
    const val KEEP = 40

    private fun percentile(sorted: List<Int>, p: Double) = sorted[(Math.ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)]

    /** Episodes may be passed in any order. Only runs from the last three days are reported; each is judged against earlier ordinary runs. */
    fun assess(all: List<EpisodeSpan>, nowMs: Long): List<DurationAlert> {
        val valid = all.filter { it.throughMs > it.fromMs && it.fromMs in 1..nowMs }.sortedBy { it.fromMs }
        val flagged = HashSet<Long>()
        val out = ArrayList<DurationAlert>()
        valid.forEachIndexed { i, e ->
            // Reference: completed earlier runs that were not themselves unusual, so one long run neither judges itself
            // nor raises the bar for the next one.
            val ref = valid.take(i).filter { it.throughMs <= e.fromMs && it.fromMs !in flagged }.takeLast(MAX_REFERENCE).map { it.minutes }.sorted()
            if (ref.size < MIN_REFERENCE) return@forEachIndexed
            val median = percentile(ref, 0.5); val p90 = percentile(ref, 0.9)
            val threshold = maxOf((median * RATIO).toInt(), (p90 * 1.25).toInt(), median + MIN_EXCESS_MIN)
            if (e.minutes > threshold) {
                flagged += e.fromMs
                if (nowMs - e.throughMs <= LOOKBACK_MS) out += DurationAlert(e.fromMs, e.throughMs, e.minutes, median, threshold, ref.size)
            }
        }
        return out
    }
}

/** Alerts that stay until the owner acknowledges them, stored as text lines: from|through|observed|typical|threshold|refs|ack. */
object PumpDurationAlerts {
    fun encode(a: DurationAlert) = "${a.fromMs}|${a.throughMs}|${a.observedMin}|${a.typicalMin}|${a.thresholdMin}|${a.referenceEpisodes}|${if (a.acknowledged) 1 else 0}"
    fun decode(line: String): DurationAlert? {
        val p = line.split("|"); if (p.size != 7) return null
        return try {
            val a = DurationAlert(p[0].toLong(), p[1].toLong(), p[2].toInt(), p[3].toInt(), p[4].toInt(), p[5].toInt(), p[6] == "1")
            a.takeIf { it.throughMs > it.fromMs && it.fromMs > 0 && it.observedMin >= 0 && p[6] in setOf("0", "1") }
        } catch (e: Exception) { null }
    }
    fun parse(text: String) = text.lines().mapNotNull { if (it.isBlank()) null else decode(it) }
    fun serialize(list: List<DurationAlert>) = list.joinToString("\n") { encode(it) }

    /** New findings are added, an extended run updates its entry, and an acknowledgement is never undone by a refresh. */
    fun merge(stored: List<DurationAlert>, found: List<DurationAlert>): List<DurationAlert> {
        val byStart = stored.associateBy { it.fromMs }.toMutableMap()
        for (f in found) {
            val old = byStart[f.fromMs]
            byStart[f.fromMs] = if (old == null) f else f.copy(acknowledged = old.acknowledged)
        }
        return byStart.values.sortedBy { it.fromMs }.takeLast(PumpDuration.KEEP)
    }

    fun acknowledge(stored: List<DurationAlert>, fromMs: Long) = stored.map { if (it.fromMs == fromMs) it.copy(acknowledged = true) else it }
    fun unacknowledged(stored: List<DurationAlert>) = stored.filter { !it.acknowledged }.sortedByDescending { it.fromMs }
}
