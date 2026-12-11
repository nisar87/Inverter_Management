package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.core.*

/**
 * The synchronized list of actual breaker changes, as the master recorded them after its own read-back. It holds nothing else:
 * simulated decisions are kept separately and never appear here.
 */
object SwitchTimeline {
    data class State(val entries: List<SwitchEntry> = emptyList(), val changes: List<SharedChange> = emptyList(), val loaded: Boolean = false, val error: String? = null)
    val state = MutableStateFlow(State())
    @Volatile private var lastMono = 0L
    private val types = listOf("grid.switch", "command.begin", "command.finish", "command.review")

    fun refresh(mono: Long = DeviceLinkRepository.monoClock(), force: Boolean = false) {
        if (!force && mono - lastMono in 0..29_999L) return
        val l = DeviceLinkRepository.linkOrNull() ?: run { state.value = State(); return }
        lastMono = mono
        val all = ArrayList<SharedEvent>(); var since = 0L
        while (true) {
            val page = l.sharedState(since, types).value ?: run { state.value = state.value.copy(error = "The switching history could not be loaded."); return }
            all += page.events
            if (!page.more) break
            since = page.upTo
        }
        state.value = State(SharedProjection.timeline(all), SharedProjection.changes(all), true, null)
    }
}
