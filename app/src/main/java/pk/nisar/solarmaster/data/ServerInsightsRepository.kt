package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.core.*

/** Latest read-only server facts. Refreshed by the screens that show them (off the main thread). Nothing here changes equipment. */
object ServerInsightsRepository {
    val backup = MutableStateFlow<Fetch<BackupInfo>?>(null)
    val meter = MutableStateFlow<Fetch<MeterInfo>?>(null)
    val playbook = MutableStateFlow<Fetch<PlaybookInfo>?>(null)

    /** Blocking: call from Dispatchers.IO. With no server set up, all three stay quiet ([Fetch.NotLinked]). */
    fun refresh(withPlaybook: Boolean = false) {
        val c = DeviceLinkRepository.insightsClient()
        if (c == null) { backup.value = Fetch.NotLinked; meter.value = Fetch.NotLinked; playbook.value = Fetch.NotLinked; return }
        backup.value = c.backup()
        meter.value = c.meter()
        if (withPlaybook) playbook.value = c.playbook()
    }

    /** Blocking: call from Dispatchers.IO. The result is shown to the owner as is. */
    fun sendReading(date: String, reading: Double): ReadingOutcome {
        val c = DeviceLinkRepository.insightsClient() ?: return ReadingOutcome.NotLinked
        val r = c.sendReading(date, reading)
        if (r is ReadingOutcome.Saved) refresh()
        return r
    }
}
