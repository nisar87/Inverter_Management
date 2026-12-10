package pk.nisar.solarmaster.core

/** Request times of the last minute, kept on disk so a restart cannot reset the provider's 30-a-minute limit. */
object RateWindow {
    fun encode(stamps: List<Long>): String = stamps.joinToString(",")
    fun parse(text: String, now: Long): List<Long> =
        text.split(",").mapNotNull { it.trim().toLongOrNull() }.filter { it in (now - 60_000)..now }.sorted()
}

/**
 * Provider budget rules that no clock change can weaken (AUD-07, CP1-06). Pure: callers pass the clocks.
 *
 * Elapsed time is always a LOWER BOUND derived from the monotonic clock alone, so neither a wall-clock jump nor a reboot can make the
 * app believe more time has passed than really has:
 * - same boot: elapsed = now − stamp, exact;
 * - after a reboot (detected because the monotonic clock is below the last value recorded before it): elapsed ≥ time since boot plus
 *   the time already recorded before the reboot; the downtime itself is not credited.
 * Persisted stamps are monotonic values plus a progress mark (the last monotonic reading recorded), never wall times.
 * The wall clock may only lengthen a pause, and only within the pause's own length.
 */
object ProviderBudget {
    const val WINDOW_MS = 60_000L
    const val MIN_PAUSE_MS = 60_000L
    const val MAX_PAUSE_MS = 65 * 60_000L

    /** Lower bound on time elapsed since monotonic [at], recorded in a boot whose last known monotonic reading was [mark] (≥ at). */
    fun elapsedAtLeast(at: Long, mark: Long, monoNow: Long): Long {
        val m = maxOf(mark, at)
        return if (monoNow >= m) monoNow - at else monoNow + (m - at)
    }

    data class Pause(val wallUntil: Long, val monoSetAt: Long, val monoUntil: Long) {
        private val length get() = (monoUntil - monoSetAt).coerceIn(0L, MAX_PAUSE_MS)
        private fun monoLeft(monoNow: Long, mark: Long) = length - elapsedAtLeast(monoSetAt, mark, monoNow)
        /** A wall deadline only counts while it is plausible (within the pause's own length); it can never shorten the pause. */
        private fun wallLeft(wallNow: Long) = (wallUntil - wallNow).takeIf { it in 1..length } ?: 0L
        fun active(wallNow: Long, monoNow: Long, mark: Long = monoSetAt): Boolean = monoLeft(monoNow, mark) > 0 || wallLeft(wallNow) > 0
        /** Remaining time by the more conservative reading, for display and for sharing with the installation. */
        fun remainingMs(wallNow: Long, monoNow: Long, mark: Long = monoSetAt): Long =
            maxOf(monoLeft(monoNow, mark), wallLeft(wallNow)).coerceIn(0L, MAX_PAUSE_MS)
    }

    fun pause(wallNow: Long, monoNow: Long, durationMs: Long): Pause {
        val d = durationMs.coerceIn(MIN_PAUSE_MS, MAX_PAUSE_MS)
        return Pause(wallNow + d, monoNow, monoNow + d)
    }

    /** Seconds or an HTTP date; anything unusable means the full pause. */
    fun retryAfterMs(header: String?, wallNow: Long): Long {
        val h = header?.trim().orEmpty()
        val ms = h.toLongOrNull()?.let { it * 1000 }
            ?: runCatching { java.time.ZonedDateTime.parse(h, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - wallNow }.getOrNull()
        return (ms ?: MAX_PAUSE_MS).coerceIn(MIN_PAUSE_MS, MAX_PAUSE_MS)
    }

    /**
     * Persisted monotonic stamps → stamps for the current process, using the lower bound of elapsed time: after a reboot a stamp is
     * credited only with the time since boot, so the window can only be over-counted, never reset.
     */
    fun restoreMono(monoStamps: List<Long>, mark: Long, monoNow: Long): List<Long> =
        monoStamps.map { monoNow - elapsedAtLeast(it, mark, monoNow) }.filter { monoNow - it < WINDOW_MS }.sorted()

    /** Legacy (wall-time) stamps from earlier versions; read once on upgrade. A future stamp counts as "just now". */
    fun restore(wallStamps: List<Long>, wallNow: Long, monoNow: Long): List<Long> =
        wallStamps.filter { it >= wallNow - WINDOW_MS }.map { monoNow - (wallNow - it).coerceAtLeast(0L) }.sorted()

    /** Monotonic stamps still inside the window. */
    fun live(monoStamps: List<Long>, monoNow: Long): List<Long> = monoStamps.filter { monoNow - it in 0 until WINDOW_MS }
}
