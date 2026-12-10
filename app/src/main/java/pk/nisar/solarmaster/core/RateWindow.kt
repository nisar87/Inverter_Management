package pk.nisar.solarmaster.core

/** Request times of the last minute, kept on disk so a restart cannot reset the provider's 30-a-minute limit. */
object RateWindow {
    fun encode(stamps: List<Long>): String = stamps.joinToString(",")
    fun parse(text: String, now: Long): List<Long> =
        text.split(",").mapNotNull { it.trim().toLongOrNull() }.filter { it in (now - 60_000)..now }.sorted()
}

/**
 * Provider budget rules that a wall-clock change cannot weaken (AUD-07). Pure: callers pass both clocks.
 *
 * - The request window runs on the monotonic clock. Stamps persisted for restarts are wall times; on load they are mapped back
 *   conservatively (a stamp in the future counts as "just now").
 * - A pause holds while EITHER clock says it should: a forward wall-clock jump cannot end it early, and after a reboot (the
 *   monotonic clock restarts) the wall-clock deadline still holds.
 * - Retry-After is honoured within bounds: never shorter than a minute, never longer than the provider's documented hour plus
 *   margin; without a usable header the full hour applies.
 */
object ProviderBudget {
    const val WINDOW_MS = 60_000L
    const val MIN_PAUSE_MS = 60_000L
    const val MAX_PAUSE_MS = 65 * 60_000L

    data class Pause(val wallUntil: Long, val monoSetAt: Long, val monoUntil: Long) {
        fun active(wallNow: Long, monoNow: Long): Boolean =
            wallNow < wallUntil || (monoNow >= monoSetAt && monoNow < monoUntil)
        /** Remaining time by the more conservative clock, for display. */
        fun remainingMs(wallNow: Long, monoNow: Long): Long = maxOf(wallUntil - wallNow,
            if (monoNow >= monoSetAt) monoUntil - monoNow else 0L).coerceAtLeast(0L)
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

    /** Persisted wall stamps → monotonic stamps for the current process, conservatively. */
    fun restore(wallStamps: List<Long>, wallNow: Long, monoNow: Long): List<Long> =
        wallStamps.filter { it >= wallNow - WINDOW_MS }.map { monoNow - (wallNow - it).coerceAtLeast(0L) }.sorted()

    /** Monotonic stamps still inside the window. */
    fun live(monoStamps: List<Long>, monoNow: Long): List<Long> = monoStamps.filter { monoNow - it in 0 until WINDOW_MS }
}
