package pk.nisar.solarmaster.core

/** Request times of the last minute, kept on disk so a restart cannot reset the provider's 30-a-minute limit. */
object RateWindow {
    fun encode(stamps: List<Long>): String = stamps.joinToString(",")
    fun parse(text: String, now: Long): List<Long> =
        text.split(",").mapNotNull { it.trim().toLongOrNull() }.filter { it in (now - 60_000)..now }.sorted()
}
