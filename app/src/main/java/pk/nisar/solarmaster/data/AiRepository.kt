package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import pk.nisar.solarmaster.core.*

/**
 * FINAL-07: the optional AI on the phone, on top of the existing advisor client ([DeviceLinkRepository.refreshAi] and
 * [DeviceLinkRepository.requestReport]). Off until the owner turns it on for this installation. Only the controller phone requests
 * the automatic daily report (the server refuses other phones), from complete measured days only; every phone reads the shared,
 * cached reports and may ask read-only questions answered from the controller's shared snapshot on the server. The central monthly
 * budget (US$0.50 by default) is enforced by the server for all phones together.
 */
object AiRepository {
    data class State(val last: AiText? = null, val note: String? = null)
    val state = MutableStateFlow(State())
    private fun key() = "ai_opt_in_" + DeviceLinkRepository.evidenceScope()
    var optedIn: Boolean
        get() = Store.s(key(), "") == "1"
        set(v) { Store.quiet(key(), if (v) "1" else ""); if (!v) state.value = State() }

    /** Free: status and cached reports. The controller also places recent report text in its shared snapshot for other phones. */
    fun refresh() {
        if (!optedIn) return
        DeviceLinkRepository.refreshAi()
        if (DeviceLinkRepository.state.value.status?.youAreController == true) DeviceLinkRepository.state.value.reports.take(3).forEach { r ->
            val kind = r.key.substringBefore(':'); val period = r.key.substringAfter(':')
            if (kind in SharedIntelligenceCodec.REPORT_KINDS) runCatching {
                ReportShare.put(SharedReport(kind, period.take(32), (r.summary + r.findings.joinToString("") { "\n• " + it.first }).take(4000), "ai", System.currentTimeMillis() - 1)) }
        }
    }

    /** Controller only, once per finished day: yesterday's report through the existing qualified-evidence path. */
    fun dailyReport(now: Long = System.currentTimeMillis()): String? {
        if (!optedIn || !DeviceLinkRepository.mayRunAutonomous() || DeviceLinkRepository.state.value.status?.youAreController != true) return null
        val status=DeviceLinkRepository.currentAiStatus() ?: return null
        // Do not mark the ordinary report day complete while the intensive provider owns the schedule.
        if(!status.enabled || status.intensive?.normalAllowed==false)return null
        val yesterday = MeterAccounting.date(now).minusDays(1).toString()
        val doneKey = "ai_daily_done_" + DeviceLinkRepository.evidenceScope()
        if (Store.s(doneKey, "") == yesterday) return null
        // Marked first: a request that may have been charged is never repeated automatically (the server cache answers any later one).
        Store.quiet(doneKey, yesterday)
        return DeviceLinkRepository.requestReport(ReportRequest("daily", yesterday))
    }

    fun ask(question: String): AiText? {
        if (!optedIn) { state.value = state.value.copy(note = "Turn on AI first."); return null }
        val r = DeviceLinkRepository.liveSession()?.link?.aiQuestion(question.trim().take(300))
            ?: run { state.value = state.value.copy(note = "This phone is not linked to an installation."); return null }
        val answer = r.value?.second
        state.value = State(answer, if (answer != null) null else AiCodec.reason(r.value?.first ?: if (r.unreachable) "unreachable" else r.reason))
        return answer
    }
}
