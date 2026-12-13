package pk.nisar.solarmaster.core

/** Shows a problem only after it has lasted [holdMs]. A good reading clears it at once. Display only. */
class ProblemHold(private val holdMs: Long = 60_000L) {
    private var since: Long? = null
    fun shown(problem: Boolean, now: Long): Boolean {
        if (!problem) { since = null; return false }
        val s = since ?: now.also { since = it }
        return now - s >= holdMs
    }
}
