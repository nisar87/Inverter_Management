package pk.nisar.solarmaster.core

import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipInputStream

/** One minute of inverter data from a Smart Solar export. A missing or unreadable value is null, never zero. */
data class TelemetrySample(
    val time: LocalDateTime, val acV: Double?, val acHz: Double?, val outV: Double?, val outHz: Double?,
    val loadVA: Double?, val loadW: Double?, val loadPct: Double?, val battV: Double?, val chargeA: Double?,
    val dischargeA: Double?, val reportedSoc: Double?, val pvA: Double?, val pvV: Double?, val pvW: Double?,
    val temps: String, val mode: String, val faultCode: String
)

data class ImportReport(
    val files: Int, val rows: Int, val invalidRows: Int, val duplicates: Int, val missingMinutes: Int,
    val longestGapMin: Int, val first: LocalDateTime?, val last: LocalDateTime?, val problems: List<String>
)

/**
 * Reads the tab-delimited text that Smart Solar names ".xls". They are not workbooks.
 * Date format is dd-MM-yyyy and times are local to [zone] (default Asia/Karachi). Unknown mode and fault codes are kept as they are.
 */
object TelemetryImport {
    val zone: ZoneId = ZoneId.of("Asia/Karachi")
    private val fmt = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm")
    private val expected = listOf("S.No.", "Date", "Time", "Ac Volt", "Ac Hz", "Output Volt", "Output Hz", "Output Load Va", "Output Load W",
        "Output Load P", "Battery Volt", "Battery Charging", "Battery Discharging", "Battery Status", "Pv Amp", "Pv Volt", "Pv Watt",
        "Inv Temp", "In Mode", "In Fault")

    const val MAX_ENTRIES = 400
    const val MAX_ENTRY_BYTES = 50L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 300L * 1024 * 1024

    fun headerOk(line: String): Boolean {
        val p = line.trimEnd('\r', '\n', '\t').split('\t').map { it.trim() }
        return p.size >= expected.size && expected.indices.all { p[it].equals(expected[it], true) }
    }

    private fun d(s: String): Double? = s.trim().takeIf { it.isNotEmpty() }?.toDoubleOrNull()?.takeIf { it.isFinite() }

    /** Null when the row cannot be read (wrong column count or date). */
    fun parseRow(line: String): TelemetrySample? {
        val p = line.trimEnd('\r', '\n').split('\t')
        if (p.size < 19) return null
        val t = try { LocalDateTime.parse(p[1].trim() + " " + p[2].trim(), fmt) } catch (e: Exception) { return null }
        return TelemetrySample(t, d(p[3]), d(p[4]), d(p[5]), d(p[6]), d(p[7]), d(p[8]), d(p[9]), d(p[10]), d(p[11]), d(p[12]), d(p[13]),
            d(p[14]), d(p[15]), d(p[16]), p[17].trim(), p[18].trim(), p.getOrElse(19) { "" }.trim())
    }

    /** Parses the text of one or more files and reports coverage. Rows with the same minute are counted once (the first wins). */
    fun parse(texts: List<String>): Pair<List<TelemetrySample>, ImportReport> {
        val seen = HashMap<LocalDateTime, TelemetrySample>()
        var invalid = 0; var dupes = 0; var rows = 0
        val problems = ArrayList<String>()
        for ((fi, text) in texts.withIndex()) {
            val lines = text.lineSequence().filter { it.isNotBlank() }.iterator()
            if (!lines.hasNext()) { problems.add("File ${fi + 1} is empty"); continue }
            if (!headerOk(lines.next())) { problems.add("File ${fi + 1} does not have the expected columns"); continue }
            var n = 1
            while (lines.hasNext()) {
                val l = lines.next(); n++
                val s = parseRow(l)
                if (s == null) { invalid++; if (problems.size < 20) problems.add("File ${fi + 1}, line $n cannot be read"); continue }
                rows++
                if (seen.containsKey(s.time)) dupes++ else seen[s.time] = s
            }
        }
        val list = seen.values.sortedBy { it.time }
        var missing = 0; var longest = 0
        for (i in 1 until list.size) {
            val gap = java.time.Duration.between(list[i - 1].time, list[i].time).toMinutes().toInt() - 1
            if (gap > 0) { missing += gap; if (gap > longest) longest = gap }
        }
        return list to ImportReport(texts.size, rows, invalid, dupes, missing, longest, list.firstOrNull()?.time, list.lastOrNull()?.time, problems)
    }

    /** How often each mode and fault code appears. Codes are kept as the provider wrote them; none is given a meaning here. */
    fun codeCounts(samples: List<TelemetrySample>): Pair<Map<String, Int>, Map<String, Int>> =
        samples.groupingBy { it.mode }.eachCount() to samples.groupingBy { it.faultCode }.eachCount()

    /** Reads a zip stream into texts without writing any file. Entry names are never used as paths. Limits stop zip bombs. */
    fun readZip(input: InputStream): List<String> {
        val out = ArrayList<String>()
        var total = 0L
        ZipInputStream(input).use { z ->
            var e = z.nextEntry
            while (e != null) {
                if (out.size >= MAX_ENTRIES) throw IllegalArgumentException("Too many files in the archive")
                if (!e.isDirectory) {
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(16 * 1024)
                    var size = 0L
                    while (true) {
                        val r = z.read(chunk); if (r < 0) break
                        size += r; total += r
                        if (size > MAX_ENTRY_BYTES || total > MAX_TOTAL_BYTES) throw IllegalArgumentException("Archive is too large")
                        buf.write(chunk, 0, r)
                    }
                    out.add(buf.toString(Charsets.UTF_8.name()))
                }
                z.closeEntry(); e = z.nextEntry
            }
        }
        return out
    }
}

/**
 * Battery charge from current, kept apart from the inverter's own percentage.
 * The reported percentage can jump (it showed 0 % at 21.1 V under load and 42 % a minute later on grid power), so a jump is
 * never counted as energy that went into the battery. Only measured current over a known interval counts.
 */
object ChargeCounter {
    /** Net amp-hours between two samples, using only measured currents. Null when the gap is too long to trust. */
    fun netAh(a: TelemetrySample, b: TelemetrySample, maxGapMin: Int = 3): Double? {
        val min = java.time.Duration.between(a.time, b.time).toMinutes()
        if (min <= 0 || min > maxGapMin) return null
        val ia = (a.chargeA ?: return null) - (a.dischargeA ?: return null)
        val ib = (b.chargeA ?: return null) - (b.dischargeA ?: return null)
        return (ia + ib) / 2.0 * (min / 60.0)
    }
}
