package pk.nisar.solarmaster.core

import org.json.JSONObject

/** FINAL-07: what the optional AI returns, validated before display. Text only; nothing here can drive equipment. */
data class AiStatus(val enabled: Boolean, val capMicroUsd: Long, val spentMicroUsd: Long, val remainingMicroUsd: Long, val suspended: Boolean)
data class AiText(val kind: String, val period: String, val text: String, val confidence: String?, val generatedAt: String?, val cached: Boolean)

object AiCodec {
    private fun money(j: JSONObject, k: String) = j.getLong(k).also { require(it in 0..100_000_000) }
    fun status(j: JSONObject) = AiStatus(j.getBoolean("enabled"), money(j, "capMicroUsd"), money(j, "spentMicroUsd"), money(j, "remainingMicroUsd"),
        !j.isNull("suspended") && j.opt("suspended") != false && j.opt("suspended") != null)

    private fun clean(s: String, max: Int) = s.replace(Regex("[\\u0000-\\u001f\\u007f]"), " ").trim().take(max)

    fun reportText(r: JSONObject): String {
        val sb = StringBuilder(clean(r.getString("summary"), 600))
        r.optJSONArray("findings")?.let { a -> for (i in 0 until minOf(a.length(), 5)) a.optJSONObject(i)?.let { f ->
            sb.append("\n• ").append(clean(f.optString("text"), 240)); f.optString("confidence").takeIf { it.isNotEmpty() }?.let { sb.append(" (").append(it).append(" confidence)") } } }
        return sb.toString()
    }

    fun report(j: JSONObject, kind: String, period: String): AiText? {
        val st = j.optString("status"); if (st != "ok" && st != "cached") return null
        val r = j.getJSONObject("report")
        return AiText(kind, period, reportText(r), null, r.optString("generatedAt").ifEmpty { null }, st == "cached")
    }

    fun answer(j: JSONObject): AiText? {
        val st = j.optString("status"); if (st != "ok" && st != "cached") return null
        val a = j.getJSONObject("answer")
        return AiText("question", clean(a.getString("question"), 300), clean(a.getString("answer"), 800), a.optString("confidence").takeIf { it in setOf("low", "medium", "high") },
            a.optString("generatedAt").ifEmpty { null }, st == "cached")
    }

    fun reports(j: JSONObject): List<AiText> {
        val a = j.getJSONArray("reports")
        return (0 until minOf(a.length(), 60)).mapNotNull { i -> runCatching {
            val o = a.getJSONObject(i); val r = o.getJSONObject("report")
            if (r.optString("kind") == "question") AiText("question", clean(r.getString("question"), 300), clean(r.getString("answer"), 800), r.optString("confidence"), r.optString("generatedAt"), true)
            else AiText(r.getString("kind"), r.getString("period"), reportText(r), null, r.optString("generatedAt"), true)
        }.getOrNull() }
    }

    /** User-facing reason for a refusal; never shows provider errors verbatim. */
    fun reason(code: String?): String = when (code) {
        "disabled", "not_configured" -> "AI is not turned on for this installation."
        "over_cap" -> "This month's AI budget is used up. It renews next month."
        "suspended" -> "AI spending is paused by the owner."
        "no_evidence" -> "There is not enough qualified evidence from the controller phone yet."
        "not_controller" -> "Only the controller phone requests new AI reports."
        "insufficient_coverage", "period_incomplete" -> "That period does not have complete measurements yet."
        "invalid_request" -> "That question could not be used. Ask in a short sentence."
        "unreachable" -> "The answer did not arrive. If the server answered, it will show in the list and will not be charged again."
        else -> "No AI answer right now."
    }
}
