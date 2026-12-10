package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import pk.nisar.solarmaster.core.*

/**
 * FINAL-07: the optional AI on the phone. Off until the owner turns it on (per installation). The controller phone alone requests
 * daily reports, with its own qualified evidence (complete measured days only); every phone reads the shared, cached reports and
 * may ask read-only questions that the server answers from the controller's shared snapshot. The central monthly budget (US$0.50 by
 * default) is enforced by the server for all phones together. Fake providers only in tests; no paid call is made by this code
 * unless the owner has configured the server and opted in here.
 */
object AiRepository {
    data class State(val status: AiStatus? = null, val reports: List<AiText> = emptyList(), val last: AiText? = null, val note: String? = null)
    val state = MutableStateFlow(State())
    private fun key() = "ai_opt_in_" + DeviceLinkRepository.evidenceScope()
    var optedIn: Boolean
        get() = Store.s(key(), "") == "1"
        set(v) { Store.quiet(key(), if (v) "1" else ""); if (!v) state.value = State() }

    /** Read status and shared reports. Free: no provider call. */
    fun refresh() {
        if (!optedIn) { state.value = State(); return }
        val link = DeviceLinkRepository.liveSession()?.link ?: return
        val st = link.aiStatus().value
        val reports = link.aiReports().value.orEmpty()
        state.value = state.value.copy(status = st, reports = reports, note = if (st == null) "AI is not available on this installation." else null)
        // Share the AI text with phones through the controller's snapshot as well, so a viewer offline from AI still sees it.
        if (DeviceLinkRepository.state.value.status?.youAreController == true) reports.filter { it.kind in SharedIntelligenceCodec.REPORT_KINDS }.take(3).forEach {
            runCatching { ReportShare.put(SharedReport(it.kind, it.period.take(32), it.text.take(4000), "ai", System.currentTimeMillis() - 1)) } }
    }

    /** Evidence for a finished day from this phone's own measured totals; null unless the day is complete (qualified). */
    fun dailyEvidence(date: java.time.LocalDate): JSONObject? {
        val d = Store.daysSnapshot().firstOrNull { it.date == date.toString() } ?: return null
        val db = pk.nisar.solarmaster.data.db.History.meterDatabase() ?: return null
        val zone = MeterAccounting.zone
        val from = date.atStartOfDay(zone).toEpochSecond() / 60; val to = date.plusDays(1).atStartOfDay(zone).toEpochSecond() / 60
        val covered = pk.nisar.solarmaster.data.db.History.trusted(db, from, to).size
        if (covered < (to - from) * 0.98) return null
        return JSONObject().put("pvKwh", d.pv).put("inverterLoadKwh", d.outLoad).put("inverterGridKwh", d.gridLoad + d.gridBatt).put("dataCoveragePct", 100)
    }

    /** Controller only, once a day after it ends: yesterday's report. Returns a short note for the owner. */
    fun dailyReport(now: Long = System.currentTimeMillis()): String? {
        if (!optedIn || !DeviceLinkRepository.mayRunAutonomous() || DeviceLinkRepository.state.value.status?.youAreController != true) return null
        val yesterday = MeterAccounting.date(now).minusDays(1)
        val doneKey = "ai_daily_done_" + DeviceLinkRepository.evidenceScope()
        if (Store.s(doneKey, "") == yesterday.toString()) return null
        val ev = dailyEvidence(yesterday) ?: return "Yesterday's measurements are incomplete, so no AI report was requested."
        val r = DeviceLinkRepository.liveSession()?.link?.aiReport("daily", yesterday.toString(), ev) ?: return null
        // Marked done on any answer the server gave, including a refusal, so a refused or charged request is never repeated today.
        if (r.code in 200..499) Store.quiet(doneKey, yesterday.toString())
        r.value?.let { runCatching { ReportShare.put(SharedReport("daily", yesterday.toString(), it.text.take(4000), "ai", now - 1)) } }
        return r.value?.let { null } ?: AiCodec.reason(r.reason)
    }

    fun ask(question: String): AiText? {
        if (!optedIn) { state.value = state.value.copy(note = "Turn on AI first."); return null }
        val q = question.trim().take(300)
        val r = DeviceLinkRepository.liveSession()?.link?.aiQuestion(q) ?: run { state.value = state.value.copy(note = "This phone is not linked to an installation."); return null }
        state.value = state.value.copy(last = r.value, note = r.value?.let { null } ?: AiCodec.reason(r.reason))
        return r.value
    }
}
