package pk.nisar.solarmaster.core

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

/** Provider time, not the phone's poll time, identifies a telemetry sample. */
object VendorObservation {
    private val format = DateTimeFormatter.ofPattern("HH:mm d-MMM-uu", Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT)
    fun timestampMs(text: String, zone: ZoneId): Long? = try {
        LocalDateTime.parse(text.removePrefix("Update:").trim(), format).atZone(zone).toInstant().toEpochMilli()
    } catch (e: Exception) { null }

    private fun magnitude(text: String, suffix: String, maximum: Double): Double? =
        Regex("""^\s*(\d+(?:\.\d+)?)\s*(?:$suffix)?\s*$""", RegexOption.IGNORE_CASE)
            .matchEntire(text)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..maximum }
    fun volts(text: String): Double? = magnitude(text,"V",500.0)?.takeIf { it > 0 }
    fun watts(text: String): Double? = magnitude(text,"W",150000.0)
    fun percent(text: String): Double? = magnitude(text,"%",100.0)
    /** Grid/PV voltage can be genuinely zero; malformed strings cannot establish zero.
     * Broad parser bound only, not a permitted electrical operating limit. */
    fun voltageReading(text: String): Double? = magnitude(text,"V",5000.0)
    fun frequencyReading(text: String): Double? = magnitude(text,"Hz",200.0)

    private val amp = Regex("""^\s*(\d+(?:\.\d+)?)\s*(?:[aA])?\s*$""")
    fun chargeAmps(text: String): Double? =
        amp.matchEntire(text)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..500.0 }
}
