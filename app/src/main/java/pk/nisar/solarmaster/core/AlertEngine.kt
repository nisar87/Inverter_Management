package pk.nisar.solarmaster.core

import android.content.Context
import pk.nisar.solarmaster.data.Fault
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.data.Store
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale
import kotlin.math.abs

data class Rule(
    val id: String, val title: String, val desc: String, val defaultOn: Boolean,
    val thr: Float? = null, val unit: String = "", val sustainMin: Int = 0, val group: String = "Inverter"
)

object AlertEngine {
    val rules = listOf(
        Rule("grid", "Grid failure and return", "When grid power goes away and when it comes back", true),
        Rule("overload", "Load near capacity", "Load is close to what the inverter can deliver", true, 3000f, "W"),
        Rule("batt_low", "Battery voltage low", "Battery voltage is getting close to cut-off", true, 23.0f, "V", 1),
        Rule("temp", "Inverter temperature high", "Inverter is running hot", true, 65f, "°C"),
        Rule("fault", "Inverter fault or error", "Any error reported by the inverter", true),
        Rule("offline", "Device offline", "No fresh data from the WiFi module", true, 15f, "min"),
        Rule("pv_volt", "Solar voltage high", "Panel voltage is close to the 500 V absolute maximum of the inverter (working range 120 to 450 V)", true, 485f, "V"),
        Rule("pv_volt_crit", "Solar voltage critical", "Panel voltage is within a few volts of the 500 V absolute maximum", true, 495f, "V"),
        Rule("batt_over", "Battery over-voltage", "Battery voltage above the bulk charging level", true, 29.8f, "V", 2),
        Rule("grid_hi", "Grid voltage too high", "Grid voltage above a safe level", true, 265f, "V", 2),
        Rule("grid_lo", "Grid voltage too low", "Grid voltage below a useful level", true, 180f, "V", 2),
        Rule("no_solar", "No solar in daylight", "Panels produce almost nothing in the middle of the day", true, 20f, "W", 45),
        Rule("pv_power", "Solar power near maximum", "Solar input close to the inverter's limit", false, 3900f, "W"),
        Rule("batt_pct", "Battery charge low", "Battery percentage below level", false, 30f, "%", 1),
        Rule("freq", "Frequency out of range", "Output frequency away from 50 Hz", false, 3f, "Hz", 1),
        Rule("fan", "Fan at full speed", "Cooling fan stays at maximum", false, 100f, "%", 10),
        Rule("drain", "Battery draining while grid is on", "Battery discharges although grid is available", false, 100f, "W", 10),
        Rule("mode", "Inverter mode changed", "Line / Battery / Solar mode changes", false),
        Rule("batt_full", "Battery full", "Battery reached 100%", false),
        Rule("m_warn", "Unit limit warnings", "At the warning levels set for each meter", true, group = "Meters"),
        Rule("m_change", "Meter change reminder", "On the switch dates until you confirm", true, group = "Meters"),
        Rule("m_forecast", "Forecast: will cross limit", "Once per cycle when the current rate will pass the limit", true, group = "Meters"),
        Rule("m_total", "Both meters: cycle total too high", "Together the two meters are on course to pass twice the limit in this cycle", true, group = "Meters"),
        Rule("m_read", "Meter reading reminder", "The day before the reading date", false, group = "Meters"),
    )
    private val byId = rules.associateBy { it.id }

    fun enabled(id: String): Boolean = Store.b("en_$id", byId[id]?.defaultOn ?: false)
    /** Default levels follow the system profile, so a new inverter or panel string needs new values, not a new app. */
    private fun defaultThr(id: String): Float {
        val p = SystemProfile.current()
        return when (id) {
            "pv_volt" -> p.pvAlertV.toFloat()
            "pv_volt_crit" -> p.pvCriticalV.toFloat()
            "grid_lo" -> p.grid.upsBack.toFloat()
            "grid_hi" -> (p.grid.highBack - 5.0).toFloat()
            "overload" -> (p.ratedW * 0.9375).toFloat()
            "pv_power" -> (p.pvMaxW - 100.0).toFloat()
            else -> byId[id]?.thr ?: 0f
        }
    }
    fun thr(id: String): Float = Store.f("thr_$id", defaultThr(id))

    private fun dur(ms: Long): String {
        val m = ms / 60000
        return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m"
    }

    /**
     * Tracks a condition. Returns +1 when it has just become active (after staying true for the
     * rule's sustain time), -1 when it has just cleared, 0 otherwise.
     */
    private val cleared = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** Conditions that stay true are mentioned again after this long (only the ones that stay dangerous). */
    private val repeatEveryMin = mapOf("batt_low" to 120, "temp" to 60, "offline" to 180, "overload" to 60)

    private fun edge(id: String, cond: Boolean): Int {
        if (!enabled(id)) {
            if (Store.b("act_$id", false)) Store.quiet("act_$id", false)
            Store.quiet("since_$id", 0L); return 0
        }
        val now = System.currentTimeMillis()
        val active = Store.b("act_$id", false)
        if (cond) {
            var since = Store.l("since_$id", 0)
            if (since == 0L) { since = now; Store.quiet("since_$id", now) }
            if (!active && now - since >= (byId[id]?.sustainMin ?: 0) * 60_000L) {
                Store.quiet("act_$id", true); Store.quiet("told_$id", now); return 1
            }
            val rep = repeatEveryMin[id]
            if (active && rep != null && now - Store.l("told_$id", now) >= rep * 60_000L) {
                Store.quiet("told_$id", now); return 1
            }
        } else {
            if (Store.l("since_$id", 0) != 0L) Store.quiet("since_$id", 0L)
            if (active) { Store.quiet("act_$id", false); if (id in repeatEveryMin || id == "fault") cleared.add(id); return -1 }
        }
        return 0
    }

    private fun fire(ctx: Context, id: String, title: String, text: String) =
        Notifier.show(ctx, 100 + rules.indexOfFirst { it.id == id }, Notifier.CH_ALERT, id, title, text)

    fun evaluate(ctx: Context, s: Status) {
        val now = System.currentTimeMillis()

        // --- grid (state is always tracked, so the live notification can show "since")
        val wasOn = Store.b("grid_on", true)
        if (s.gridOn != wasOn) {
            Store.quiet("grid_on", s.gridOn)
            val last = Store.l("grid_changed", 0)
            Store.quiet("grid_changed", now)
            // Evidence for the grid-detection assumption: the grid voltage seen at the moment the state changed.
            Store.quiet("grid_flips", (listOf("$now|${if (s.gridOn) "on" else "off"}|${s.acVolt}|${if (s.acKnown) "known" else "missing"}") +
                Store.s("grid_flips", "").lines().filter { it.isNotBlank() }).take(30).joinToString("\n"))
            if (s.gridOn && last > 0 && !wasOn) {
                // grid just came back: keep the outage for the statistics
                val old = Insights.decodeOutages(Store.s("outages", ""))
                Store.quiet("outages", Insights.encodeOutages(listOf(Outage(last, now - last)) + old))
            }
            if (enabled("grid")) {
                if (!s.gridOn) fire(ctx, "grid", "Grid power is OFF",
                    "Running on ${if (s.pvWatt > 50) "solar and battery" else "battery"}. Battery ${s.battPct.toInt()}% (${s.battVolt} V), load ${s.loadW.toInt()} W.")
                else fire(ctx, "grid", "Grid power is back",
                    (if (last > 0) "It was off for ${dur(now - last)}. " else "") + "Grid ${s.acVolt.toInt()} V.")
            }
        } else if (Store.l("grid_changed", 0) == 0L) Store.quiet("grid_changed", now)

        if (edge("overload", s.loadW >= thr("overload")) > 0)
            fire(ctx, "overload", "Load is very high: ${s.loadW.toInt()} W",
                SystemProfile.current().let { p -> "The inverter capacity is ${p.ratedW.toInt()} W (${s.loadPct.toInt()}% used). Above ${(p.ratedW * p.overloadPct / 100).toInt()} W (${p.overloadPct.toInt()}%) the inverter stops after ${p.overloadSec.toInt()} seconds. Turn something off." })

        if (edge("batt_low", s.battVolt > 5 && s.battVolt <= thr("batt_low") && s.chgW <= 0) > 0)
            fire(ctx, "batt_low", "Battery low: ${s.battVolt} V",
                "Battery is at ${s.battPct.toInt()}% and ${if (s.gridOn) "grid is available" else "there is no grid"}. Load ${s.loadW.toInt()} W.")

        val observedTemperature = s.observedTempsC.maxOrNull()
        if (edge("temp", observedTemperature != null && observedTemperature >= thr("temp")) > 0)
            fire(ctx, "temp", "Inverter is hot: ${observedTemperature?.toInt() ?: "unknown"} °C",
                "Fan at ${s.fan.toInt()}%. Check ventilation around the inverter and reduce the load.")

        val err = s.error.trim()
        val hasErr = err.isNotEmpty() && !err.equals("null", true) && !err.contains("Grid Line Fail", true)
        if (edge("fault", hasErr) > 0) fire(ctx, "fault", "Inverter reports: $err", FaultInfo.explain(err))

        if (edge("offline", s.updateAgeMin >= thr("offline")) > 0)
            fire(ctx, "offline", "Solar device is offline",
                "Last update was ${s.updateAgeMin} minutes ago (${s.lastUpdate}). Check the WiFi module and the inverter.")

        if (edge("pv_volt", s.pvVolt >= thr("pv_volt")) > 0)
            fire(ctx, "pv_volt", "Solar voltage high: ${s.pvVolt.toInt()} V", "The inverter's absolute maximum is 500 V and panel voltage rises in cold weather. Ask the installer to check the string's open-circuit voltage.")

        if (edge("pv_volt_crit", s.pvVolt >= thr("pv_volt_crit")) > 0)
            fire(ctx, "pv_volt_crit", "Solar voltage CRITICAL: ${s.pvVolt.toInt()} V", "Within a few volts of the 500 V limit. Above it the inverter can be damaged. If this repeats, one panel should come out of the string.")

        PvMax.record(s.pvVolt)
        DayStats.record(s)

        if (edge("pv_power", s.pvWatt >= thr("pv_power")) > 0)
            fire(ctx, "pv_power", "Solar power high: ${s.pvWatt.toInt()} W", "Solar input is close to the inverter's limit.")

        if (edge("batt_over", s.battVolt >= thr("batt_over")) > 0)
            fire(ctx, "batt_over", "Battery voltage high: ${s.battVolt} V", "Above the normal charging level. Check the charging settings and battery water.")

        if (edge("grid_hi", s.gridOn && s.acVolt >= thr("grid_hi")) > 0)
            fire(ctx, "grid_hi", "Grid voltage high: ${s.acVolt.toInt()} V", "High grid voltage can damage appliances.")

        if (edge("grid_lo", s.gridOn && s.acVolt <= thr("grid_lo")) > 0)
            fire(ctx, "grid_lo", "Grid voltage low: ${s.acVolt.toInt()} V", "Low grid voltage. The inverter may drop the grid.")

        val siteKnown = Store.lat in -90f..90f && Store.lon in -180f..180f
        val daylight = if (siteKnown) SunTimes.of(LocalDate.now(), Store.lat.toDouble(), Store.lon.toDouble()) else null
        val t = LocalTime.now()
        val midDay = daylight?.let { (rise, set) -> t.isAfter(rise.plusHours(3)) && t.isBefore(set.minusHours(3)) } == true
        if (siteKnown && edge("no_solar", midDay && s.pvWatt <= thr("no_solar") && s.updateAgeMin in 0..10) > 0)
            fire(ctx, "no_solar", "No solar production",
                "Panels are giving ${s.pvWatt.toInt()} W in the middle of the day (${s.pvVolt.toInt()} V). Check the PV breaker and panels, unless it is very cloudy.")

        if (edge("batt_pct", s.battPct > 0 && s.battPct <= thr("batt_pct")) > 0)
            fire(ctx, "batt_pct", "Battery at ${s.battPct.toInt()}%", "Battery voltage ${s.battVolt} V.")

        if (edge("freq", s.outFreq > 1 && abs(s.outFreq - 50.0) >= thr("freq")) > 0)
            fire(ctx, "freq", "Frequency ${s.outFreq} Hz", "Output frequency is away from 50 Hz.")

        if (edge("fan", s.fan >= thr("fan")) > 0)
            fire(ctx, "fan", "Fan at full speed", "The fan has stayed at ${s.fan.toInt()}%. Temperature ${observedTemperature?.let { "${it.toInt()} °C" } ?: "unavailable"}.")

        if (edge("drain", s.gridOn && s.disW >= thr("drain")) > 0)
            fire(ctx, "drain", "Battery is draining while grid is on", "Discharging ${s.disW.toInt()} W. This is normal only in solar/SBU priority.")

        if (edge("batt_full", s.battPct >= 100) > 0) fire(ctx, "batt_full", "Battery is full", "Battery ${s.battVolt} V.")

        for (id in cleared.toList()) {
            val r = byId[id] ?: continue
            Notifier.show(ctx, 200 + rules.indexOf(r), Notifier.CH_ALERT, id + "_clear", "Back to normal: ${r.title}", "The condition has cleared.")
        }
        cleared.clear()

        val lastMode = Store.s("last_mode", "")
        if (s.mode.isNotBlank() && s.mode != lastMode) {
            Store.quiet("last_mode", s.mode)
            if (lastMode.isNotBlank() && enabled("mode")) fire(ctx, "mode", "Mode: ${s.mode}", "Changed from $lastMode.")
        }
    }

    /** New (non grid-fail) entries in the provider's fault report. */
    fun checkFaults(ctx: Context, faults: List<Fault>) {
        FaultLog.add(faults)
        val seen = Store.setOf("faults_seen")
        val first = !Store.b("faults_init", false)
        val fresh = faults.filter { !it.isGridFail && it.key !in seen }
        if (fresh.isEmpty() && !first) return
        seen.addAll(faults.map { it.key })
        Store.putSet("faults_seen", seen)
        Store.quiet("faults_init", true)
        if (first || !enabled("fault")) return
        val f = fresh.first()
        fire(ctx, "fault", f.text, "${f.date} ${f.start}-${f.end}. ${FaultInfo.explain(f.text)}" +
                if (fresh.size > 1) " (+${fresh.size - 1} more)" else "")
    }
}

/** Plain-language meaning of the common fault codes of this inverter family. */
object FaultInfo {
    private val codes = mapOf(
        "01" to "Fan is locked while the inverter is off. Check that the fan can spin.",
        "02" to "Over temperature. Improve ventilation and reduce load.",
        "03" to "Battery voltage is too high. Check charger settings.",
        "04" to "Battery low. The battery was drained to the low-voltage level; the inverter may shut the output down. Reduce night load, or raise the battery cut-off voltage so the battery stops earlier.",
        "05" to "Output short circuit or over temperature inside. Check the house wiring and appliances.",
        "06" to "Output voltage too high.",
        "07" to "Overload time-out. The load stayed above capacity for too long; reduce the load.",
        "08" to "Bus voltage too high.",
        "09" to "Bus soft start failed.",
        "51" to "Over current or surge.",
        "52" to "Bus voltage too low.",
        "53" to "Inverter soft start failed.",
        "55" to "DC voltage in AC output.",
        "57" to "Current sensor failed.",
        "58" to "Output voltage too low.",
        "59" to "PV voltage is over limitation. Check the number of panels in series."
    )
    /** Warning codes (shown on the inverter display, not faults). */
    val warnings = listOf(
        "01" to "Fan locked",
        "03" to "Battery over-charged",
        "04" to "Battery low",
        "07" to "Overload",
        "10" to "Output power derating (too hot or too much load)",
        "15" to "PV energy is low",
        "E9" to "Battery equalization"
    )
    fun explain(text: String): String {
        val code = Regex("\\((\\d+)\\)").find(text)?.groupValues?.get(1)
        return codes[code] ?: "Check the inverter display for details."
    }
    val all: List<Pair<String, String>> get() = codes.toList()
}
