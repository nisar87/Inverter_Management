package pk.nisar.solarmaster.data

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.core.AiBudget
import pk.nisar.solarmaster.core.AiSuggestions
import pk.nisar.solarmaster.core.SettingSuggestion
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * The AI, straight from the phone to Anthropic. The owner types his own key once in the app; it is kept encrypted on the phone and sent
 * only to api.anthropic.com. Only measured numbers are sent (no names, location, bills or keys). The AI answers and suggests; it can never
 * send anything to the inverter or the breaker. Every call is counted and refused when it would pass a budget (see [AiBudget]).
 */
object PhoneAi {
    private const val URL = "https://api.anthropic.com/v1/messages"
    private const val MODEL = "claude-sonnet-5-5"
    private const val KEEP = 60
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(100, TimeUnit.SECONDS).followRedirects(false).build()

    class AiException(message: String) : Exception(message)

    var key: String
        get() = Store.secureGet("claude_key")
        set(v) { Store.secureSet("claude_key", v.trim()) }
    val hasKey get() = key.isNotEmpty()
    var learningOn: Boolean
        get() = Store.b("ai_learning_on", true)
        set(v) = Store.set("ai_learning_on", v)

    private fun today() = LocalDate.now()
    private fun day() = "ai_spent_day_" + today()
    private fun month() = "ai_spent_month_" + today().toString().take(7)
    fun spentTotal() = Store.l("ai_spent_total", 0L)
    fun spentToday() = Store.l(day(), 0L)
    fun spentMonth() = Store.l(month(), 0L)
    private fun add(micro: Long) {
        Store.quiet("ai_spent_total", spentTotal() + micro); Store.quiet(day(), spentToday() + micro); Store.quiet(month(), spentMonth() + micro); Store.bump()
    }

    /** What the AI has learnt, newest first. */
    fun knowledge(): List<String> = Store.s("ai_knowledge", "").split('\u001e').filter { it.isNotBlank() }
    private fun addKnowledge(text: String) {
        val line = LocalDate.now().toString() + ": " + text.trim().replace('\u001e', ' ').take(1800)
        Store.set("ai_knowledge", (listOf(line) + knowledge()).take(KEEP).joinToString("\u001e"))
    }

    private fun call(system: String, user: String, maxOut: Int, learning: Boolean): String {
        val k = key
        if (k.isEmpty()) throw AiException("Type your Claude key first (Activity > Service > Learning).")
        val next = AiBudget.worstCase(system.length + user.length, maxOut)
        AiBudget.refusal(today(), learning, spentTotal(), spentToday(), spentMonth(), next)?.let { throw AiException(it) }
        val body = JSONObject().put("model", MODEL).put("max_tokens", maxOut).put("system", system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user))).toString()
        val req = Request.Builder().url(URL).header("x-api-key", k).header("anthropic-version", "2023-06-01")
            .post(body.toRequestBody("application/json".toMediaType())).build()
        val text = try { http.newCall(req).execute().use { r ->
            val t = r.body?.source()?.let { s -> s.request(512 * 1024); s.buffer.snapshot().utf8() } ?: ""
            if (!r.isSuccessful) throw AiException(when (r.code) {
                401 -> "Claude did not accept the key. Check it and type it again."
                429 -> "Claude is busy. Try again in a few minutes."
                402, 403 -> "The Claude account has no credit or no access."
                else -> "Claude answered with error ${r.code}."
            })
            t
        } } catch (e: AiException) { throw e } catch (e: java.io.IOException) { throw AiException("Could not reach Claude. Check the internet.") }
        val j = runCatching { JSONObject(text) }.getOrNull() ?: throw AiException("Claude sent an answer the app cannot read.")
        val u = j.optJSONObject("usage")
        add(AiBudget.cost(u?.optLong("input_tokens", 0) ?: 0, u?.optLong("output_tokens", 0) ?: 0).coerceAtLeast(1))
        val parts = j.optJSONArray("content") ?: throw AiException("Claude sent an empty answer.")
        return (0 until parts.length()).mapNotNull { parts.optJSONObject(it)?.optString("text") }.joinToString("").trim()
    }

    /** Numbers only: the last 14 days from the inverter, the latest live reading, and recent fault names. */
    fun context(): String {
        val sb = StringBuilder("Solar system: 24 V battery bank, 3.2 kW hybrid inverter, about 10 panels, a water pump outside the inverter. Times are Pakistan time.\n")
        sb.append("Daily kWh, newest last (date: solar, battery to load, grid to load, grid to battery, total load, peak solar W, peak load W):\n")
        Store.daysSnapshot().sortedBy { it.date }.takeLast(14).forEach { d ->
            sb.append("${d.date}: ${f(d.pv)}, ${f(d.battLoad)}, ${f(d.gridLoad)}, ${f(d.gridBatt)}, ${f(d.outLoad)}, ${d.peakPv.toInt()}, ${d.peakLoad.toInt()}\n")
        }
        pk.nisar.solarmaster.service.Engine.status.value?.let { s ->
            sb.append("Now: battery ${s.battPct.toInt()}% ${f(s.battVolt)} V, solar ${s.pvWatt.toInt()} W, load ${s.loadW.toInt()} W, mode ${s.mode}, error ${s.error}\n")
        }
        val faults = pk.nisar.solarmaster.core.FaultLog.all().take(10)
        if (faults.isNotEmpty()) sb.append("Recent faults: " + faults.joinToString("; ") { it.date + " " + it.text.take(60) } + "\n")
        return sb.toString()
    }
    private fun f(v: Double) = "%.1f".format(java.util.Locale.US, v)

    private fun lessons(): String = knowledge().take(8).joinToString("\n").let { if (it.isBlank()) "" else "\nWhat you learnt earlier about this house:\n$it\n" }

    private const val RULES = "You advise the owner of a small home solar system. Be short, plain and practical: short words, no jargon. " +
        "You can only advise. You cannot switch anything and must never tell the owner to bypass a protection. Use only the numbers given."

    /** An owner question. */
    fun ask(question: String): String {
        val learning = false
        return call(RULES + lessons(), context() + "\nQuestion: " + question.take(400), 700, learning)
    }

    /** One learning round: find patterns in the recent days and keep a short lesson. At most once per day, within the learning budget. */
    fun learnOnce(): String? {
        if (!hasKey || !learningOn || !AiBudget.learningPhase(today())) return null
        if (Store.s("ai_learn_day", "") == today().toString()) return null
        val text = call(RULES + lessons(),
            context() + "\nStudy these days. In at most 6 short lines write what you learnt about this house: when the load is high, how well solar fills the battery, " +
                "how much grid is used, anything odd. Do not repeat the earlier lessons; add only what is new or changed.", 600, true)
        Store.set("ai_learn_day", today().toString())
        if (text.isNotBlank()) addKnowledge(text)
        return text
    }

    /** Suggestions for the inverter's own settings, limited to values the inverter itself lists. Nothing is sent to the inverter here. */
    fun suggest(settings: List<Setting>): List<SettingSuggestion> {
        val listed = settings.filter { it.options.isNotEmpty() }.take(40)
        val desc = listed.joinToString("\n") { "${it.key} | ${it.label} | now ${it.value} | options ${it.options.joinToString(",")}" }
        val reply = call(RULES + lessons(),
            context() + "\nInverter settings the owner may change (key | label | now | options):\n$desc\n" +
                "Suggest at most 3 changes that would clearly help, using ONLY these keys and ONLY the listed option values. " +
                "Answer with JSON only: {\"suggestions\":[{\"key\":\"...\",\"value\":\"...\",\"why\":\"one short sentence\"}]}. " +
                "If nothing is clearly better, answer {\"suggestions\":[]}.", 700, false)
        return AiSuggestions.parse(reply, listed)
    }
}
