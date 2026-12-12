package pk.nisar.solarmaster.data

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.core.ProviderBudget
import pk.nisar.solarmaster.core.RateWindow
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.TimeUnit

class ApiException(val code: Int, message: String) : Exception(message)

/** One entry of the call log shown on the Diagnostics page. The API key is never recorded. */
data class ApiCall(val time: Long, val what: String, val result: String, val ms: Long)

/**
 * Client for the Smart Solar API.
 * The provider disables a device that sends more than 30 requests a minute, so this
 * client refuses to send more than [MAX_PER_MIN] and stops completely for an hour
 * if the server ever answers 403.
 */
object SolarApi {
    private const val BASE = "https://smartsolar.net.pk/api/inverter/"
    const val MAX_PER_MIN = 20   // the provider allows 30 a minute per key and bans for an hour above it; 5 s checks use 12, the rest stays well under

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS).retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build()
    private val writeClient = client.newBuilder().retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false).build()
    private val stamps = ArrayDeque<Long>()
    private val callLog = ArrayDeque<ApiCall>()

    @Synchronized
    fun recentCalls(): List<ApiCall> = callLog.toList().asReversed()

    @Synchronized
    private fun record(what: String, result: String, t0: Long) {
        callLog.addLast(ApiCall(t0, what, result, System.currentTimeMillis() - t0))
        while (callLog.size > 50) callLog.removeFirst()
    }

    @Volatile private var stampsLoaded = false
    private fun mono() = android.os.SystemClock.elapsedRealtime()

    val requestsLastMinute: Int
        @Synchronized get() {
            val live = ProviderBudget.live(stamps.toList(), mono()); stamps.clear(); stamps.addAll(live)
            return stamps.size
        }

    /** The provider pause in force, if any; both clocks must agree it is over (AUD-07). */
    fun pause(): ProviderBudget.Pause? {
        val wallUntil = Store.l("paused_until", 0)
        if (wallUntil <= 0) return null
        return ProviderBudget.Pause(wallUntil, Store.l("paused_mono_set", Long.MAX_VALUE), Store.l("paused_mono_until", 0))
    }

    /** Last monotonic reading recorded on disk; a lower value now means the phone rebooted since (CP1-06). */
    private fun mark(): Long = Store.l("budget_mono_mark", 0)
    private fun advanceMark(m: Long) { if (Store.ready && m > mark()) Store.quiet("budget_mono_mark", m) }

    /** Remaining provider pause by the conservative reading; 0 when none. */
    fun pauseRemainingMs(): Long { val p = pause() ?: return 0; val m = mono(); return p.remainingMs(System.currentTimeMillis(), m, mark()) }

    private fun startPause(durationMs: Long, reason: String) {
        val m = mono(); val p = ProviderBudget.pause(System.currentTimeMillis(), m, durationMs)
        // Never shorten a pause already in force.
        val old = pause()
        if (old == null || !old.active(System.currentTimeMillis(), m, mark()) || old.remainingMs(System.currentTimeMillis(), m, mark()) < durationMs) {
            Store.quiet("paused_until", p.wallUntil); Store.quiet("paused_mono_set", p.monoSetAt); Store.quiet("paused_mono_until", p.monoUntil)
        }
        advanceMark(m)
        // The cooldown belongs to the installation: tell the server at once, so a new master honours it even if this phone is lost now.
        val ms = pauseRemainingMs()
        Thread { runCatching { DeviceLinkRepository.publishCooldown(ms, reason) } }.start()
    }

    /** True when at least [calls] more requests fit in the rolling minute. Does not take a permit. */
    @Synchronized
    fun hasBudget(calls: Int): Boolean = ProviderBudget.live(stamps.toList(), mono()).size + calls <= MAX_PER_MIN

    @Synchronized
    private fun permit() {
        val now = System.currentTimeMillis(); val m = mono()
        pause()?.takeIf { it.active(now, m, mark()) }?.let {
            throw ApiException(-2, "API paused for safety until " +
                java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(now + it.remainingMs(now, m, mark()))))
        }
        if (!stampsLoaded && Store.ready) {
            stampsLoaded = true
            val saved = Store.s("api_stamps_mono", "")
            val restored = if (saved.isNotEmpty()) ProviderBudget.restoreMono(saved.split(",").mapNotNull { it.trim().toLongOrNull() }, mark(), m)
                else ProviderBudget.restore(Store.s("api_stamps", "").split(",").mapNotNull { it.trim().toLongOrNull() }, now, m)
            restored.forEach { stamps.addLast(it) }
        }
        val live = ProviderBudget.live(stamps.toList(), m); stamps.clear(); stamps.addAll(live)
        if (stamps.size >= MAX_PER_MIN) throw ApiException(-1, "Safety limit: too many requests, wait a minute")
        stamps.addLast(m)
        // Persisted as monotonic stamps with a progress mark: neither a restart, a reboot nor a wall-clock change can reset the window.
        if (Store.ready) Store.commitBudget("api_stamps_mono", RateWindow.encode(stamps.toList()), "budget_mono_mark", maxOf(m, mark()))   // one durable write before the call (audit NEW-01)
    }

    private fun exec(req: Request.Builder, expectedGeneration: String? = null): JSONObject {
        // A phone linked to the owner's server reads everything from the server. It never calls the inverter service itself.
        if (DeviceLinkRepository.member) throw ApiException(-4, "This phone reads from your server, so it does not contact the inverter service.")
        if (!DeviceLinkRepository.vendorAllowed()) throw ApiException(-4, "This phone is not the master, so it does not contact the inverter service.")
        val key = synchronized(Store) {
            if (expectedGeneration != null && Store.loadGeneration() != expectedGeneration)
                throw ApiException(-3,"Inverter configuration changed")
            Store.apiKey
        }
        if (key.isEmpty()) throw ApiException(401, "API key is not set")
        permit()
        val built = req.header("X-API-KEY", key).header("Accept", "application/json").build()
        val what = built.method + " " + built.url.encodedPath.removePrefix("/api/inverter/") +
            (built.url.encodedQuery?.let { "?$it" } ?: "")
        val t0 = System.currentTimeMillis()
        try {
            if(!DeviceLinkRepository.vendorAllowed())throw ApiException(-4,"Master permission expired before the vendor request.")
            val o = run(built)
            record(what, "OK", t0)
            return o
        } catch (e: ApiException) {
            record(what, "${e.code} ${e.message}", t0); throw e
        } catch (e: Exception) {
            record(what, e.javaClass.simpleName, t0); throw e
        }
    }

    private fun run(built: Request): JSONObject {
        val transport = if (built.method == "POST") writeClient else client
        transport.newCall(built).execute().use { r ->
            val body = r.body?.string() ?: ""
            if (r.code == 403) {
                startPause(ProviderBudget.MAX_PAUSE_MS, "forbidden")
                throw ApiException(403, "Access denied or rate-limited. Requests paused for 1 hour.")
            }
            if (r.code == 429) {
                // Bounded Retry-After; never an immediate retry (AUD-07).
                val wait = ProviderBudget.retryAfterMs(r.header("Retry-After"), System.currentTimeMillis())
                startPause(wait, "rate_limited")
                throw ApiException(429, "The provider asked the app to slow down. Requests paused for ${wait / 60_000} min.")
            }
            if (r.code == 401) throw ApiException(401, "API key rejected (401)")
            val o = try { JSONObject(body) } catch (e: Exception) {
                throw ApiException(r.code, "Unexpected response (${r.code})")
            }
            if (r.code !in 200..299) throw ApiException(r.code, o.optString("message", "HTTP ${r.code}"))
            return o
        }
    }

    private fun get(path: String, generation: String? = null) = exec(Request.Builder().url(BASE + path).get(),generation)

    private val numRe = Regex("-?\\d+(\\.\\d+)?")

    /**
     * Strict reading of a provider number (AUD-07): a blank, missing, null-text or non-numeric field is unknown, never 0.
     * Accepts a number optionally followed by a unit ("12.5", "12.5 kWh"); anything else is unknown.
     */
    private val strictNum = Regex("^\\s*(-?\\d+(?:\\.\\d+)?)\\s*[A-Za-z%]{0,4}\\s*$")
    fun numOrNull(s: String?): Double? {
        if (s == null || s.equals("null", ignoreCase = true)) return null
        val v = strictNum.matchEntire(s)?.groupValues?.get(1)?.toDoubleOrNull() ?: return null
        return v.takeIf { it.isFinite() }
    }

    /** Days the provider reported with a missing or invalid figure in the last usage request. They are not stored. */
    @Volatile var incompleteDays: List<String> = emptyList()
        private set
    private fun nums(s: String?): List<Double> = s?.let { numRe.findAll(it).mapNotNull { m -> m.value.toDoubleOrNull() }.toList() } ?: emptyList()

    private fun JSONObject.str(vararg keys: String): String {
        for (k in keys) if (has(k) && !isNull(k)) return optString(k, "")
        return ""
    }

    fun status(generation: String? = null): Status = parseStatus(get("status.php",generation).getJSONObject("data"))

    /** Reads one provider status record (the "data" object). The server hands phones the same record, so both paths share this. */
    fun parseStatus(d: JSONObject): Status {
        // A reply without the battery or load figures is not usable; a missing field must never be read as 0.
        val observation = pk.nisar.solarmaster.core.VendorObservation
        val measuredV = observation.volts(d.str("Batt_Volt"))
        val measuredLoad = observation.watts(d.str("Output_Load_W"))
        if (measuredV == null || measuredLoad == null)
            throw ApiException(200, "The provider's reply has invalid battery voltage or load")
        val temps = pk.nisar.solarmaster.core.EquipmentCare.temperatures(d.str("Inv_Temp"))
        val upd = d.str("Last_Update")
        val observedChargeA = pk.nisar.solarmaster.core.VendorObservation.chargeAmps(d.str("Batt_Charge_A"))
        val measuredDischarge = observation.chargeAmps(d.str("Batt_Discharge_A"))
        val measuredSoc = observation.percent(d.str("Batt_Status"))
        val measuredPv = observation.watts(d.str("PV_Watt"))
        val rawFields=linkedMapOf(
            "AC_Volt" to observation.voltageReading(d.str("AC_Volt")),
            "AC_Freq" to observation.frequencyReading(d.str("AC_Freq")),
            "AC_Watt" to observation.watts(d.str("AC_Watt")),
            "AC_Amp" to observation.chargeAmps(d.str("AC_Amp")),
            "Output_Volt" to observation.voltageReading(d.str("Output_Volt")),
            "Output_Freq" to observation.frequencyReading(d.str("Output_Freq")),
            "PV_Volt" to observation.voltageReading(d.str("PV_Volt")),
            "PV_Amp" to observation.chargeAmps(d.str("PV_Amp")),
            "PV_Efi" to observation.percent(d.str("PV_Efi")),
            "Inv_Fan" to observation.percent(d.str("Inv_Fan")),
            "Output_Load_VA" to observation.apparentWatts(d.str("Output_Load_VA")),
            "Output_Load_P" to observation.percent(d.str("Output_Load_P")),
            "Output_Load_A" to observation.chargeAmps(d.str("Output_Load_A")),
            "Batt_Charge_W" to observation.watts(d.str("Batt_Charge_W")),
            "Batt_Discharge_W" to observation.watts(d.str("Batt_Discharge_W")))
        val unknown=rawFields.filterValues{it==null}.keys.toList()+listOfNotNull(
            "Inv_Temp".takeIf{temps.isEmpty()},
            "Dev_Error".takeIf{!d.has("Dev_Error") || d.isNull("Dev_Error")},
            "In_Mode".takeIf{d.str("In_Mode","Inv_Mode").isBlank()},
            "Batt_Charg_Mode".takeIf{d.str("Batt_Charg_Mode").isBlank()})
        fun raw(k:String)=rawFields[k] ?:0.0 // compatibility only; unknown fields are explicitly marked
        return Status(
            acVolt = raw("AC_Volt"), acFreq = raw("AC_Freq"),
            acWatt = raw("AC_Watt"), acAmp = raw("AC_Amp"),
            outVolt = raw("Output_Volt"), outFreq = raw("Output_Freq"),
            pvVolt = raw("PV_Volt"), pvWatt = measuredPv ?: 0.0,
            pvAmp = raw("PV_Amp"), pvEff = raw("PV_Efi"),
            temp1 = temps.getOrElse(0) { 0.0 }, temp2 = temps.getOrElse(1) { temps.getOrElse(0) { 0.0 } },
            fan = raw("Inv_Fan"),
            loadW = measuredLoad, loadVA = raw("Output_Load_VA"),
            loadPct = raw("Output_Load_P"), loadA = raw("Output_Load_A"),
            battVolt = measuredV, battPct = measuredSoc ?: 0.0,
            chgA = observedChargeA ?: 0.0, chgW = raw("Batt_Charge_W"),
            disA = measuredDischarge ?: 0.0, disW = raw("Batt_Discharge_W"),
            mode = d.str("In_Mode", "Inv_Mode"), error = d.str("Dev_Error"),
            chargeMode = d.str("Batt_Charg_Mode"),
            lastUpdate = upd.removePrefix("Update:").trim(), updateAgeMin = ageMinutes(upd),
            fetchedAt = System.currentTimeMillis(),
            acKnown = rawFields["AC_Volt"] != null,
            missing = listOfNotNull(
                "PV_Watt".takeIf { measuredPv == null },
                "Batt_Status".takeIf { measuredSoc == null },
                "Batt_Charge_A".takeIf { observedChargeA == null },
                "Batt_Discharge_A".takeIf { measuredDischarge == null }),
            observedChargeA = observedChargeA, observedDischargeA = measuredDischarge,
            observedBattV = measuredV, observedSoc = measuredSoc, observedPvW = measuredPv,
            observedLoadW = measuredLoad, observedTempsC = temps, observedAcW = rawFields["AC_Watt"], alertMissing = unknown
        )
    }

    /** "Update: 06:06 8-Dec-26" -> minutes since then, or -1 when it cannot be parsed. */
    private fun ageMinutes(s: String): Long {
        val zone = runCatching { java.time.ZoneId.of(Store.s("vendor_zone","Asia/Karachi")) }.getOrDefault(java.time.ZoneId.of("Asia/Karachi"))
        val at = pk.nisar.solarmaster.core.VendorObservation.timestampMs(s,zone) ?: return -1
        val elapsed = System.currentTimeMillis()-at
        return if (elapsed < 0) -1 else elapsed/60_000L
    }

    /** A day with any missing, malformed or negative figure is not a day of measurements: null, never a row of zeros. */
    internal fun day(o: JSONObject, date: String, prefix: String): DayUsage? {
        val keys = listOf("PV_Watt", "PV_Batt_Charge", "Grid_Batt_Charge", "Battery_Load", "Grid_Load", "Output_Load", "Peak_PV", "Peak_Load")
        val v = keys.map { k -> numOrNull(o.str(prefix + k))?.takeIf { it >= 0 } ?: return null }
        return DayUsage(date, v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7])
    }

    internal fun dayList(d: JSONObject): List<DayUsage> {
        val a = d.optJSONArray("Day_Data") ?: return emptyList()
        val rows = (0 until a.length()).map { a.getJSONObject(it) }.filter { it.has("Date") }
        val (good, bad) = rows.map { it.getString("Date") to day(it, it.getString("Date"), "") }.partition { it.second != null }
        incompleteDays = bad.map { it.first }
        return good.map { it.second!! }
    }

    /** Today's totals, or null when the provider left any figure out. */
    fun usageToday(): DayUsage? = day(get("usage.php?period=today").getJSONObject("data"), LocalDate.now().toString(), "T_")
        .also { incompleteDays = if (it == null) listOf(LocalDate.now().toString()) else emptyList() }

    fun usageRange(from: LocalDate, to: LocalDate): List<DayUsage> {
        val out = ArrayList<DayUsage>()
        var a = from
        while (!a.isAfter(to)) {            // API allows at most 60 days per call
            val b = minOf(a.plusDays(55), to)
            out += dayList(get("usage.php?period=custom&from=$a&to=$b").getJSONObject("data"))
            a = b.plusDays(1)
        }
        return out
    }

    fun faults(period: String, hideGrid: Boolean): List<Fault> {
        val d = get("fault.php?period=$period" + if (hideGrid) "&hide_grid=true" else "").optJSONObject("data")
            ?: return emptyList()
        val a = d.optJSONArray("dev_fault") ?: return emptyList()
        return (0 until a.length()).map { a.getJSONObject(it) }.map {
            Fault(it.optString("f_date"), it.optString("f_t_start"), it.optString("f_t_end"), it.optString("f_fault"))
        }
    }

    fun settings(generation: String = Store.loadGeneration()): List<Setting> {
        val a = get("isetting.php",generation).optJSONArray("data") ?: JSONArray()
        return (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
            val opts = o.optJSONArray("options") ?: JSONArray()
            Setting(o.optString("key"), o.optString("label"), o.optString("value"),
                (0 until opts.length()).map { opts.optString(it) },generation)
        }
    }

    /** Sends one setting to the inverter. Returns the server message; throws when the inverter rejects it. */
    internal fun setSetting(key: String, value: String, generation: String): String {
        val body = FormBody.Builder().add("key", key).add("value", value).build()
        val singleUse = object : okhttp3.RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun isOneShot() = true
            override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
        }
        val o = exec(Request.Builder().url(BASE + "isetting.php").post(singleUse),generation)
        val notice = o.str("dev_notice", "Dev_Notice")
        if (notice.isNotBlank() && notice != "null") throw ApiException(200, notice)
        val msg = o.optString("message", "Done")
        val st = o.optInt("status", 200)
        if (st != 200) throw ApiException(st, msg)
        return msg
    }

    fun chart(minutes: Int): List<ChartPoint> {
        val a = get("chart.php?duration=${minutes.coerceIn(15, 1440)}").optJSONArray("data") ?: return emptyList()
        return (0 until a.length()).map { a.getJSONObject(it) }.map {
            // A missing chart value is a gap (NaN), not a reading of zero.
            ChartPoint(it.optString("timestamp"), (numOrNull(it.optString("output_load_w", "")) ?: Double.NaN).toFloat(),
                (numOrNull(it.optString("pv_watt", "")) ?: Double.NaN).toFloat(), (numOrNull(it.optString("battery_volt", "")) ?: Double.NaN).toFloat(),
                (numOrNull(it.optString("ac_volt", "")) ?: Double.NaN).toFloat())
        }.sortedBy { it.time }
    }
}
