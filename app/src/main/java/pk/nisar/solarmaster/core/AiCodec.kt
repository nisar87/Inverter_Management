package pk.nisar.solarmaster.core

import org.json.JSONObject

/** FINAL-07: what the optional AI returns, validated before display. Text only; nothing here can drive equipment. */
data class AiText(val kind: String, val period: String, val text: String, val confidence: String?, val generatedAt: String?, val cached: Boolean)

object AiCodec {
    private fun clean(s: String, max: Int) = s.replace(Regex("[\\u0000-\\u001f\\u007f]"), " ").trim().take(max)

    fun answer(j: JSONObject): AiText? {
        val st = j.optString("status"); if (st != "ok" && st != "cached") return null
        val a = j.getJSONObject("answer")
        return AiText("question", clean(a.getString("question"), 300), clean(a.getString("answer"), 800), a.optString("confidence").takeIf { it in setOf("low", "medium", "high") },
            a.optString("generatedAt").ifEmpty { null }, st == "cached")
    }

    /** User-facing reason for a refusal; never shows provider errors verbatim. */
    fun reason(code: String?): String = when (code) {
        "disabled", "not_configured" -> "AI is not turned on for this installation."
        "over_cap" -> "The current AI allowance cannot cover this request."
        "campaign_changed", "campaign-inactive", "campaign_stopped", "complete" -> "The intensive campaign is not accepting this request."
        "no_qualified_observation", "awaiting_observation", "stale_observation" -> "Waiting for current, qualified measurements."
        "routine_cooldown", "rate_limited", "in_flight", "already_attempted" -> "Another learning opportunity has already been recorded."
        "reconciliation_required", "usage_unreconciled", "insufficient_safe_reserve" -> "Campaign spending is stopped for financial reconciliation or insufficient safe allowance."
        "deferred_for_priority" -> "Not asked: the rest of this month's AI budget is kept for equipment changes and poor outcomes."
        "suspended" -> "AI spending is paused by the owner."
        "no_evidence" -> "There is not enough qualified evidence from the controller phone yet."
        "not_controller" -> "Only the controller phone requests new AI reports."
        "insufficient_coverage", "period_incomplete" -> "That period does not have complete measurements yet."
        "invalid_request" -> "That question could not be used. Ask in a short sentence."
        "unreachable" -> "The answer did not arrive. If the server answered, it will show in the list and will not be charged again."
        else -> "No AI answer right now."
    }
}
