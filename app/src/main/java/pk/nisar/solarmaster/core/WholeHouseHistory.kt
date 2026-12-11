package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.LocalDate
import java.time.YearMonth

/**
 * T03 (FINAL-07): the owner's historical WHOLE-HOUSE consumption from the Tuya breaker, imported from a file the owner exported
 * themselves or entered by hand. Nothing is fetched from Tuya. Each value keeps its provenance (file fingerprint or manual), a
 * value already recorded is never duplicated, a different value for the same period is a conflict until the owner corrects it,
 * and a correction keeps the earlier value as history. Consumption is the whole house — both meters and the pump together — and is
 * never split between the meters: no allocation is made without physical evidence.
 */
data class WholeHouseEntry(val period: String, val daily: Boolean, val kwh: Double, val source: String, val fingerprint: String?,
                           val recordedAt: Long, val revision: Int, val superseded: Boolean = false)

data class WholeHouseImport(val accepted: List<WholeHouseEntry>, val duplicates: Int, val conflicts: List<Pair<String, Double>>,
                            val rejected: List<String>)

data class WholeHouseCoverage(val from: LocalDate, val to: LocalDate, val daysCovered: Int, val daysInRange: Int, val monthsCovered: Int,
                              val missing: List<LocalDate>) {
    val pct: Double get() = if (daysInRange == 0) 0.0 else daysCovered * 100.0 / daysInRange
}

object WholeHouseHistory {
    const val MAX_DAY_KWH = 500.0
    const val MAX_MONTH_KWH = 15_000.0
    const val MAX_ROWS = 5_000
    val EARLIEST: LocalDate = LocalDate.of(2015, 1, 1)
    private val DAY = Regex("^(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})$")
    private val MONTH = Regex("^(\\d{4})[-/](\\d{1,2})$")

    fun fingerprint(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).take(8).joinToString("") { "%02x".format(it) }

    /** A period key: "YYYY-MM-DD" for a day, "YYYY-MM" for a month; null when not a real, past, plausible period. */
    fun period(raw: String, today: LocalDate): Pair<String, Boolean>? {
        val t = raw.trim().trim('"')
        DAY.matchEntire(t)?.let { m -> return runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
            ?.takeIf { !it.isBefore(EARLIEST) && it.isBefore(today) }?.let { it.toString() to true } }
        MONTH.matchEntire(t)?.let { m -> return runCatching { YearMonth.of(m.groupValues[1].toInt(), m.groupValues[2].toInt()) }.getOrNull()
            ?.takeIf { !it.atDay(1).isBefore(EARLIEST) && it.isBefore(YearMonth.from(today)) }?.let { it.toString() to false } }
        return null
    }

    private fun kwh(raw: String, daily: Boolean): Double? = raw.trim().trim('"').removeSuffix("kWh").removeSuffix("kwh").trim().toDoubleOrNull()
        ?.takeIf { it.isFinite() && it >= 0 && it <= if (daily) MAX_DAY_KWH else MAX_MONTH_KWH }

    /** Parses "period,kWh" lines (comma, semicolon or tab). A header and blank lines are ignored; every other bad line is reported. */
    fun parse(text: String, today: LocalDate): Pair<List<Triple<String, Boolean, Double>>, List<String>> {
        val ok = ArrayList<Triple<String, Boolean, Double>>(); val bad = ArrayList<String>()
        text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEachIndexed { i, line ->
            if (ok.size + bad.size >= MAX_ROWS) { if (bad.lastOrNull() != "more than $MAX_ROWS rows") bad += "more than $MAX_ROWS rows"; return@forEachIndexed }
            val cells = line.split(',', ';', '\t')
            if (cells.size < 2) { if (i > 0) bad += "line ${i + 1}: needs a date and a kWh value"; return@forEachIndexed }
            val p = period(cells[0], today)
            if (p == null) { if (i > 0 || cells[0].any { it.isDigit() }) bad += "line ${i + 1}: not a past date or month"; return@forEachIndexed }
            val v = kwh(cells[1], p.second) ?: run { bad += "line ${i + 1}: kWh missing or implausible"; return@forEachIndexed }
            ok += Triple(p.first, p.second, v)
        }
        return ok to bad
    }

    private fun same(a: Double, b: Double) = kotlin.math.abs(a - b) < 0.005

    /** Merges new values into [existing]. Duplicates are skipped; a different value for a recorded period is a conflict, not a change. */
    fun merge(existing: List<WholeHouseEntry>, values: List<Triple<String, Boolean, Double>>, source: String, fingerprint: String?, now: Long,
              rejected: List<String> = emptyList()): WholeHouseImport {
        val current = existing.filter { !it.superseded }.associateBy { it.period }
        val accepted = ArrayList<WholeHouseEntry>(); var dup = 0; val conflicts = ArrayList<Pair<String, Double>>()
        val seenInFile = HashMap<String, Double>()
        for ((p, daily, v) in values) {
            val prev = seenInFile[p]
            if (prev != null) { if (same(prev, v)) dup++ else conflicts += p to v; continue }
            seenInFile[p] = v
            val c = current[p]
            when {
                c == null -> accepted += WholeHouseEntry(p, daily, v, source, fingerprint, now, 1)
                same(c.kwh, v) -> dup++
                else -> conflicts += p to v
            }
        }
        return WholeHouseImport(accepted, dup, conflicts, rejected)
    }

    /** The owner's correction of one period: the earlier value stays as superseded history. */
    fun correct(existing: List<WholeHouseEntry>, period: String, kwh: Double, now: Long, today: LocalDate): List<WholeHouseEntry>? {
        val (p, daily) = period(period, today) ?: return null
        if (!kwh.isFinite() || kwh < 0 || kwh > (if (daily) MAX_DAY_KWH else MAX_MONTH_KWH)) return null
        val prev = existing.filter { it.period == p && !it.superseded }.maxByOrNull { it.revision }
        if (prev != null && same(prev.kwh, kwh)) return existing
        return existing.map { if (it.period == p && !it.superseded) it.copy(superseded = true) else it } +
            WholeHouseEntry(p, daily, kwh, "manual", null, now, (prev?.revision ?: 0) + 1)
    }

    /** Coverage of [from]..[to]: days with a daily value, plus whole months recorded only as a month total. Unavailable days are listed. */
    fun coverage(entries: List<WholeHouseEntry>, from: LocalDate, to: LocalDate): WholeHouseCoverage {
        val live = entries.filter { !it.superseded }
        val days = live.filter { it.daily }.map { LocalDate.parse(it.period) }.toSet()
        val months = live.filter { !it.daily }.map { YearMonth.parse(it.period) }.toSet()
        val all = generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.toList()
        val covered = all.filter { it in days || YearMonth.from(it) in months }
        return WholeHouseCoverage(from, to, covered.size, all.size, months.count { m -> !m.atDay(1).isAfter(to) && !m.atEndOfMonth().isBefore(from) },
            all.filter { it !in covered }.take(400))
    }

    fun encode(list: List<WholeHouseEntry>): String = JSONArray(list.map { e -> JSONObject().put("p", e.period).put("d", e.daily).put("k", e.kwh)
        .put("s", e.source).put("f", e.fingerprint ?: JSONObject.NULL).put("at", e.recordedAt).put("r", e.revision).put("x", e.superseded) }).toString()

    fun decode(s: String): List<WholeHouseEntry> = runCatching { JSONArray(s).let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
        WholeHouseEntry(o.getString("p"), o.getBoolean("d"), o.getDouble("k"), o.getString("s"), if (o.isNull("f")) null else o.getString("f"), o.getLong("at"),
            o.getInt("r"), o.optBoolean("x", false)) } } }.getOrDefault(emptyList())
}
