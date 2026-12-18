package pk.nisar.solarmaster.core

import org.json.JSONObject
import pk.nisar.solarmaster.data.Setting
import java.time.LocalDate

/**
 * Money rules for the AI on the phone. All amounts are micro-US-dollars (1,000,000 = US$1).
 * Learning phase (until the end date): total cap and a daily cap. After it: only when the owner asks, with a monthly cap.
 */
object AiBudget {
    val LEARN_UNTIL: LocalDate = LocalDate.of(2027, 1, 5)
    const val LEARN_TOTAL_MICRO = 100_000_000L
    const val LEARN_DAILY_MICRO = 5_000_000L
    const val ASK_MONTHLY_MICRO = 3_000_000L
    /** Deliberately high prices (US$ per million tokens) so the shown spend is never below the real one. */
    const val IN_MICRO_PER_TOKEN = 5L
    const val OUT_MICRO_PER_TOKEN = 25L

    fun learningPhase(today: LocalDate) = !today.isAfter(LEARN_UNTIL)
    fun cost(inTokens: Long, outTokens: Long) = inTokens * IN_MICRO_PER_TOKEN + outTokens * OUT_MICRO_PER_TOKEN
    /** Worst case before sending: about 3 characters per input token, and the full output allowance. */
    fun worstCase(inChars: Int, maxOut: Int) = cost(inChars / 3L + 1, maxOut.toLong())

    /** Why a call may not go ahead, or null when it may. [learning] is a learning-run call (not an owner question). */
    fun refusal(today: LocalDate, learning: Boolean, total: Long, day: Long, month: Long, next: Long): String? = when {
        learning && !learningPhase(today) -> "Learning has finished. The app now answers from what it learnt."
        learning && total + next > LEARN_TOTAL_MICRO -> "The total learning budget (US$100) is used."
        learning && day + next > LEARN_DAILY_MICRO -> "Today's learning budget (US$5) is used."
        !learning && !learningPhase(today) && month + next > ASK_MONTHLY_MICRO -> "This month's question budget (US$3) is used."
        !learning && learningPhase(today) && total + next > LEARN_TOTAL_MICRO -> "The total AI budget (US$100) is used."
        else -> null
    }

    fun usd(micro: Long) = "US$" + "%.2f".format(java.util.Locale.US, micro / 1_000_000.0)
}

data class SettingSuggestion(val key: String, val label: String, val from: String, val to: String, val why: String)

/** Reads the AI's suggestions and keeps only changes the inverter itself offers: a known setting, a listed option, a different value. */
object AiSuggestions {
    fun parse(text: String, settings: List<Setting>): List<SettingSuggestion> {
        val start = text.indexOf('{'); val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return emptyList()
        val arr = runCatching { JSONObject(text.substring(start, end + 1)).optJSONArray("suggestions") }.getOrNull() ?: return emptyList()
        val out = ArrayList<SettingSuggestion>()
        for (i in 0 until minOf(arr.length(), 5)) {
            val o = arr.optJSONObject(i) ?: continue
            val key = o.optString("key"); val value = o.optString("value")
            val s = settings.firstOrNull { it.key == key } ?: continue
            if (s.options.isEmpty() || value !in s.options || value == s.value) continue
            if (out.any { it.key == key }) continue
            out += SettingSuggestion(key, s.label, s.value, value, o.optString("why").take(240))
        }
        return out
    }
}
