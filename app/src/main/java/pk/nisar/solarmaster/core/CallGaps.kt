package pk.nisar.solarmaster.core

/** Measures whether the checks keep running while the phone sleeps. */
object CallGaps {
    /** Longest time between two neighbouring call times, in whole minutes; null with fewer than two calls. */
    fun longestMinutes(times: List<Long>): Long? {
        if (times.size < 2) return null
        val s = times.sorted()
        return s.zipWithNext { a, b -> (b - a) / 60_000L }.max()
    }
}
