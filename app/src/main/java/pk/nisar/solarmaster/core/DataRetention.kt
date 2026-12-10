package pk.nisar.solarmaster.core

import java.time.LocalDate

/**
 * LAI-07: the retention policy. Raw minute telemetry, breaker and load measurements and routine decision traces are kept for a
 * rolling three years; summaries, episodes, knowledge, consultations, equipment, maintenance, bills, the meter ledger and
 * significant decisions are permanent (no routine deletion). Pure: it decides what MAY be pruned and why not.
 */
object DataRetention {
    const val RAW_DAYS = 3L * 365 + 1

    enum class Hold { NONE, SUMMARIES_MISSING, ARCHIVE_NOT_VERIFIED, OPEN_EPISODES, NOTHING_OLD }

    data class Plan(val cutoffDate: LocalDate, val hold: Hold, val summariseDates: List<LocalDate>)

    /**
     * [oldestRaw] is the date of the oldest raw minute; [summarised] says whether a date already has its permanent summary.
     * [archiveConfigured]/[archivedThrough]: with an archive configured, nothing is pruned past what it has verifiably stored.
     */
    fun plan(today: LocalDate, oldestRaw: LocalDate?, summarised: (LocalDate) -> Boolean, archiveConfigured: Boolean, archivedThrough: LocalDate?,
             openEpisodesBeforeCutoff: Int): Plan {
        val cutoff = today.minusDays(RAW_DAYS)
        if (oldestRaw == null || !oldestRaw.isBefore(cutoff)) return Plan(cutoff, Hold.NOTHING_OLD, emptyList())
        val days = generateSequence(oldestRaw) { it.plusDays(1) }.takeWhile { it.isBefore(cutoff) }.toList()
        val missing = days.filter { !summarised(it) }
        if (missing.isNotEmpty()) return Plan(cutoff, Hold.SUMMARIES_MISSING, missing)
        if (archiveConfigured && (archivedThrough == null || archivedThrough.isBefore(cutoff.minusDays(1)))) return Plan(cutoff, Hold.ARCHIVE_NOT_VERIFIED, emptyList())
        if (openEpisodesBeforeCutoff > 0) return Plan(cutoff, Hold.OPEN_EPISODES, emptyList())
        return Plan(cutoff, Hold.NONE, emptyList())
    }

    data class Minute(val pvW: Double?, val loadW: Double?, val chargeA: Double?, val dischargeA: Double?, val battV: Double?, val soc: Double?)

    /** A day's permanent summary from its minutes. Energy only when at least 90 % of the day is covered; otherwise null, not zero. */
    fun summarise(minutes: List<Minute>): Map<String, Double?> {
        val enough = minutes.size >= 1440 * 0.9
        fun energy(sel: (Minute) -> Double?) = if (!enough || minutes.count { sel(it) != null } < 1440 * 0.9) null else minutes.sumOf { sel(it) ?: 0.0 } / 60_000.0
        fun ah(sel: (Minute) -> Double?) = if (!enough || minutes.count { sel(it) != null } < 1440 * 0.9) null else minutes.sumOf { sel(it) ?: 0.0 } / 60.0
        return mapOf("pvKwh" to energy { it.pvW }, "loadKwh" to energy { it.loadW }, "chargeAh" to ah { it.chargeA }, "dischargeAh" to ah { it.dischargeA },
            "battMinV" to minutes.mapNotNull { it.battV }.minOrNull(), "battMaxV" to minutes.mapNotNull { it.battV }.maxOrNull(),
            "socMin" to minutes.mapNotNull { it.soc }.minOrNull(), "socMax" to minutes.mapNotNull { it.soc }.maxOrNull())
    }
}
