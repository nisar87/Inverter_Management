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
        Rule("grid", "Inverter AC input changes", "When a fresh AC reading changes the inverter input acceptance state; not a utility outage or breaker position", true),
        Rule("overload", "Load near capacity", "Load is close to what the inverter can deliver", true, 3000f, "W"),
        Rule("batt_low", "Battery voltage low", "Battery voltage is getting close to cut-off", true, 23.0f, "V", 1),
        Rule("temp", "Inverter temperature high", "Inverter is running hot", true, 65f, "°C"),
        Rule("fault", "Inverter fault or error", "Any error reported by the inverter", true),
        Rule("offline", "Device offline", "No fresh data from the WiFi module", true, 15f, "min"),
        Rule("pv_volt", "Solar voltage high", "Observed PV voltage exceeds the configured warning threshold", true, 485f, "V"),
        Rule("pv_volt_crit", "Solar voltage critical", "Observed PV voltage exceeds the configured critical threshold", true, 495f, "V"),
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
        Rule("server", "Server not reachable", "This phone cannot get readings from your server", true, 10f, "min", 10),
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
    private val repeatEveryMin = mapOf("batt_low" to 120, "temp" to 60, "offline" to 180, "overload" to 60, "server" to 180)

    private fun edge(id: String, cond: AlertCondition): Int {
        val old=AlertLatch(Store.b("act_$id",false),Store.l("since_$id",0),Store.l("told_$id",0))
        val step=AlertStatePolicy.evaluate(old,cond,System.currentTimeMillis(),
            (byId[id]?.sustainMin ?:0)*60_000L,repeatEveryMin[id]?.let{it*60_000L},enabled(id))
        // Avoid preference writes on every unchanged poll.
        if(old.active!=step.state.active)Store.quiet("act_$id",step.state.active)
        if(old.since!=step.state.since)Store.quiet("since_$id",step.state.since)
        if(old.told!=step.state.told)Store.quiet("told_$id",step.state.told)
        return when(step.transition){
            AlertTransition.START,AlertTransition.REPEAT->1
            AlertTransition.RECOVERED->{if(id in repeatEveryMin || id=="fault")cleared.add(id);-1}
            AlertTransition.NONE->0
        }
    }

    /** The phone asked its server and got (or did not get) an answer. Active only after it stays unreachable for the rule's sustain time. */
    @Synchronized fun serverReachable(ctx: Context, ok: Boolean) {
        if(edge("server",if(ok)AlertCondition.CLEAR else AlertCondition.ACTIVE)>0)
            fire(ctx,"server","Your server is not reachable",
                "This phone has had no reading from your server for ${thr("server").toInt()} minutes. The server keeps collecting; check the phone's internet and the server.")
    }

    private fun fire(ctx: Context, id: String, title: String, text: String) {
        Notifier.show(ctx, 100 + rules.indexOfFirst { it.id == id }, Notifier.CH_ALERT, id, title, text)
        // GAP-04: the same alert reaches every phone of the installation.
        runCatching { pk.nisar.solarmaster.data.SharedAlerts.record(id, "raised", title, text) }
    }

    @Synchronized fun evaluate(ctx: Context, s: Status) {
        val now=System.currentTimeMillis()
        val zone=runCatching{java.time.ZoneId.of(Store.s("vendor_zone","Asia/Karachi"))}
            .getOrDefault(MeterAccounting.zone)
        val e=AlertObservation.of(s,now,zone)
        fun number(value:Double?)=value?.let{String.format(Locale.ENGLISH,"%.1f",it)} ?: "unavailable"
        fun test(id:String,value:Double?,predicate:(Double)->Boolean)=edge(id,e.condition(value,predicate))>0
        fun flag(id:String,value:Boolean?)=edge(id,e.condition(value))>0

        // The inverter AC acceptance state is not the physical breaker or an
        // upstream utility outage. Unknown or old AC voltage cannot change it.
        if(e.acVoltage!=null){
            val wasOn=Store.b("grid_on",true)
            val present=s.gridOn
            if(present!=wasOn){
                Store.quiet("grid_on",present)
                Store.quiet("grid_changed",now)
                Store.quiet("grid_flips",(listOf("$now|${if(present)"on" else "off"}|${e.acVoltage}|known")+
                    Store.s("grid_flips","").lines().filter{it.isNotBlank()}).take(30).joinToString("\n"))
                if(enabled("grid"))fire(ctx,"grid",
                    if(present)"Inverter AC input accepted" else "Inverter AC input unavailable or outside limits",
                    "Observed AC voltage ${number(e.acVoltage)} V. This does not establish utility outage or breaker position.")
            }else if(Store.l("grid_changed",0)==0L)Store.quiet("grid_changed",now)
        }
        if(test("overload",e.load){it>=thr("overload")})
            fire(ctx,"overload","Load is very high: ${number(e.load)} W",
                "Observed inverter output is near the configured load warning level. Reduce load safely if needed; review the inverter manual.")
        if(flag("batt_low",if(e.batteryVoltage==null || e.chargeW==null)null else
                e.batteryVoltage>5 && e.batteryVoltage<=thr("batt_low") && e.chargeW<=0))
            fire(ctx,"batt_low","Battery voltage low: ${number(e.batteryVoltage)} V",
                "Observed battery voltage and charge power meet the configured warning condition. Review load and battery evidence; no charge setting has been changed.")
        if(test("temp",e.temperature){it>=thr("temp")})
            fire(ctx,"temp","Inverter is hot: ${number(e.temperature)} °C",
                "Check accessible ventilation and reduce load safely. Fan reading: ${number(e.fan)}%.")
        val err=e.faultText
        if(flag("fault",err?.let{it.isNotEmpty() && !it.contains("Grid Line Fail",true)}))
            fire(ctx,"fault","Inverter reports: $err",FaultInfo.explain(err!!))
        if(flag("offline",e.ageMinutes?.let{it>=thr("offline")}))
            fire(ctx,"offline","Solar device report is old",
                "Last valid source timestamp is ${e.ageMinutes} minutes old. Check monitoring and connectivity.")
        if(test("pv_volt",e.pvVoltage){it>=thr("pv_volt")})
            fire(ctx,"pv_volt","Solar voltage high: ${number(e.pvVoltage)} V",
                "Observed voltage exceeds the configured warning level. Have a qualified installer verify string design and manufacturer limits.")
        if(test("pv_volt_crit",e.pvVoltage){it>=thr("pv_volt_crit")})
            fire(ctx,"pv_volt_crit","Solar voltage critical: ${number(e.pvVoltage)} V",
                "Observed voltage exceeds the configured critical warning level. Arrange qualified electrical review. Do not change energized wiring.")

        // Existing legacy advisory records are not used as proof of electrical
        // recovery. Do not record stale or ambiguous source data in them.
        if(e.fresh && e.pvVoltage!=null)PvMax.record(e.pvVoltage)
        if(e.fresh && e.batteryVoltage!=null && e.pvVoltage!=null && e.load!=null && e.temperature!=null &&
            e.reportedSoc!=null && e.acVoltage!=null)DayStats.record(s)

        if(test("pv_power",e.pv){it>=thr("pv_power")})
            fire(ctx,"pv_power","Solar power high: ${number(e.pv)} W","Observed solar input exceeds the configured warning level.")
        if(test("batt_over",e.batteryVoltage){it>=thr("batt_over")})
            fire(ctx,"batt_over","Battery voltage high: ${number(e.batteryVoltage)} V",
                "Review the recorded charging conditions and verified manufacturer limits with a qualified technician.")
        val gridKnown=e.acVoltage?.let{s.gridOn}
        if(flag("grid_hi",if(gridKnown==null)null else gridKnown && e.acVoltage!!>=thr("grid_hi")))
            fire(ctx,"grid_hi","Inverter AC input voltage high: ${number(e.acVoltage)} V","Review AC input conditions with a qualified electrician.")
        if(flag("grid_lo",if(gridKnown==null)null else gridKnown && e.acVoltage!!<=thr("grid_lo")))
            fire(ctx,"grid_lo","Inverter AC input voltage low: ${number(e.acVoltage)} V","The inverter may reject input outside its configured range.")
        val siteKnown=Store.lat in -90f..90f && Store.lon in -180f..180f
        val daylight=if(siteKnown)SunTimes.of(LocalDate.now(),Store.lat.toDouble(),Store.lon.toDouble())else null
        val t=LocalTime.now()
        val midDay=daylight?.let{(rise,set)->t.isAfter(rise.plusHours(3)) && t.isBefore(set.minusHours(3))}==true
        if(flag("no_solar",if(daylight==null || e.pv==null)null else midDay && e.pv<=thr("no_solar")))
            fire(ctx,"no_solar","Low observed solar production",
                "Panels report ${number(e.pv)} W in the daytime comparison window. Weather, shading, curtailment and equipment conditions can all affect output.")
        if(test("batt_pct",e.reportedSoc){it>0 && it<=thr("batt_pct")})
            fire(ctx,"batt_pct","Reported battery level: ${number(e.reportedSoc)}%","Inverter-reported percentage is not independently calibrated charge.")
        if(test("freq",e.frequency){it>1 && abs(it-50.0)>=thr("freq")})
            fire(ctx,"freq","Output frequency ${number(e.frequency)} Hz","Observed output frequency is away from the configured reference.")
        if(test("fan",e.fan){it>=thr("fan")})
            fire(ctx,"fan","Fan at warning level","Observed fan reading ${number(e.fan)}%. Inverter temperature ${number(e.temperature)} °C.")
        if(flag("drain",if(gridKnown==null || e.dischargeW==null)null else gridKnown && e.dischargeW>=thr("drain")))
            fire(ctx,"drain","Battery discharging while AC input accepted",
                "Observed discharge power ${number(e.dischargeW)} W. This can occur under normal operating priorities.")
        if(test("batt_full",e.reportedSoc){it>=100})
            fire(ctx,"batt_full","Inverter reports 100% battery","Reported percentage does not establish a verified full-charge reference.")
        for(id in cleared.toList()){
            val r=byId[id] ?:continue
            Notifier.show(ctx,200+rules.indexOf(r),Notifier.CH_ALERT,id+"_clear",
                "Condition cleared: ${r.title}","A fresh eligible observation no longer meets this warning condition.")
            runCatching{pk.nisar.solarmaster.data.SharedAlerts.record(id,"cleared",r.title,"A fresh eligible observation no longer meets this warning condition.")}
        }
        cleared.clear()
        val lastMode=Store.s("last_mode","")
        if(e.fresh && s.mode.isNotBlank() && s.mode!=lastMode){
            Store.quiet("last_mode",s.mode)
            if(lastMode.isNotBlank() && enabled("mode"))fire(ctx,"mode","Mode: ${s.mode}","Changed from $lastMode.")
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
        "04" to "Battery low. The battery was drained to the low-voltage level; the inverter may shut the output down. Reduce load safely and review manufacturer limits with a qualified technician.",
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
