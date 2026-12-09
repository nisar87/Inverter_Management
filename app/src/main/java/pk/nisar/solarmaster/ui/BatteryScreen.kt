package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.BatteryRepository
import pk.nisar.solarmaster.data.ChargeRecoveryRepository
import pk.nisar.solarmaster.data.NightPlan
import pk.nisar.solarmaster.data.NightPlanStatus
import pk.nisar.solarmaster.data.NightPlanningRepository
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.service.Engine
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

private val batteryTime = DateTimeFormatter.ofPattern("d MMM HH:mm",Locale.ENGLISH)
private fun stamp(minute: Long) = Instant.ofEpochSecond(minute*60L).atZone(MeterAccounting.zone).format(batteryTime)
private fun reading(value: Double?, unit: String) = value?.let { "${it.f1()} $unit" } ?: "Unavailable"
private fun fresh(s: Status?, now: Long): Boolean {
    if(s == null || s.fetchedAt !in 1..now || s.updateAgeMin !in 0..2) return false
    val zone=runCatching { java.time.ZoneId.of(Store.s("vendor_zone","Asia/Karachi")) }.getOrDefault(MeterAccounting.zone)
    val at=VendorObservation.timestampMs(s.lastUpdate,zone) ?: return false
    return now-at in 0..180_000L
}

@Composable
fun BatteryScreen() {
    val scope=rememberCoroutineScope()
    val state by BatteryRepository.state.collectAsState()
    val status by Engine.status.collectAsState()
    val recovery by ChargeRecoveryRepository.state.collectAsState()
    val version by Store.version.collectAsState()
    val p=remember(version) { SystemProfile.current() }
    val key=BatteryRepository.profileKey(p)
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    fun work(block: ()->Unit) {
        if(busy || Demo.on) return
        busy=true
        scope.launch {
            try { withContext(Dispatchers.IO) { block() }; error=null }
            catch(e:Exception) { error=e.message ?: "Unable to update battery history." }
            finally { busy=false; now=System.currentTimeMillis() }
        }
    }
    LaunchedEffect(Unit) {
        if(!Demo.on) withContext(Dispatchers.IO) { BatteryRepository.refresh(force=true) }
        while(true) { now=System.currentTimeMillis(); delay(15_000) }
    }
    val s=status?.takeIf { !Demo.on && fresh(it,now) }
    val relevant=!Demo.on && state.profileKey==key
    val r=state.reserve?.takeIf { relevant && now/60_000L-it.minute in 0..2 }
    val anchor=state.anchor?.takeIf { relevant }
    Screen("Battery", "Reserve, backup and observed stress") {
        if(Demo.on) Text("Demo · no live history or calibration changes",color=C.warn,fontSize=T.cap)
        error?.let { Text(it,color=C.warn,fontSize=T.cap) }
        if(relevant) state.error?.let { Text(it,color=C.warn,fontSize=T.cap) }
        if(busy) LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
        GCard(Modifier.fillMaxWidth().padding(bottom=10.dp)) {
            Text("Battery bank",color=C.dim,fontSize=T.cap)
            Text("${p.bankV.f0()} V · ${p.capAh.f0()} Ah",color=C.text,fontSize=25.sp,fontWeight=FontWeight.SemiBold)
            Text("${(p.bankWh/1000.0).f1()} kWh nominal · ${p.battType}",color=C.dim,fontSize=T.cap)
            Text("Nominal capacity is not measured usable energy. Series connection increases voltage, not Ah.",color=C.dim,fontSize=T.cap)
        }
        GCard(Modifier.fillMaxWidth().padding(bottom=10.dp)) {
            Text("Estimated state of charge",color=C.text,fontWeight=FontWeight.SemiBold)
            Text(r?.let { "${it.percent.f0()}%" } ?: "Not established",color=if(r==null) C.warn else C.batt,fontSize=30.sp,fontWeight=FontWeight.Bold)
            if(r!=null) {
                LinearProgressIndicator(progress={ (r.percent/100).toFloat().coerceIn(0f,1f) },modifier=Modifier.fillMaxWidth().padding(vertical=8.dp),color=C.batt)
                Text("Scenario range: ${r.lowPct.f0()}–${r.highPct.f0()}%",color=C.dim,fontSize=T.cap)
                Text("As of ${stamp(r.minute)} · advisory, not a guaranteed reserve",color=C.dim,fontSize=T.cap)
                if(r.uncertaintyPct>30) Text("Uncertainty is too wide for the controller simulation to use.",color=C.warn,fontSize=T.cap)
            } else Text(if(!p.isFlooded) "This estimation method is limited to flooded batteries." else if(anchor==null) "A verified full-charge reference is needed." else "Reference expired, data missing or currents inconsistent. No percentage is invented.",color=C.dim,fontSize=T.cap)
            RowItem("Normal reserve target","${p.reservePct.f0()}%","Owner-selected target, not a guaranteed voltage threshold")
            RowItem("Last full reference",anchor?.let { stamp(it.minute) } ?: "Not confirmed")
            OutlinedButton(onClick={confirm=true},enabled=p.isFlooded && !busy && !Demo.on,modifier=Modifier.fillMaxWidth()){Text("Record verified full charge")}
            if(anchor!=null) TextButton(onClick={clear=true},enabled=!busy && !Demo.on){Text("Clear full-charge reference")}
        }
        GCard(Modifier.fillMaxWidth().padding(bottom=10.dp)) {
            Text("Live battery readings",color=C.text,fontWeight=FontWeight.SemiBold)
            RowItem("Inverter-reported level",s?.observedSoc?.let { "${it.f0()}%" } ?: "Unavailable","Voltage-based reporting can jump as load changes")
            RowItem("Battery voltage",reading(s?.observedBattV,"V"))
            RowItem("Charging current",reading(s?.observedChargeA,"A"))
            RowItem("Discharging current",reading(s?.observedDischargeA,"A"))
            if(s==null) Text("No fresh validated inverter report.",color=C.warn,fontSize=T.cap)
            Text("Battery temperature is unknown without a battery sensor. Inverter temperature is not battery temperature.",color=C.dim,fontSize=T.cap)
        }
        ChargeRecoveryPreview(ChargeRecoveryRepository.current(recovery,now))
        GCard(Modifier.fillMaxWidth().padding(bottom=10.dp)) {
            Text("Backup to normal reserve",color=C.text,fontWeight=FontWeight.SemiBold)
            val backup=state.backup?.takeIf { r!=null && relevant }
            Text(backup?.let { "${it.lowHours.f1()}–${it.highHours.f1()} h" } ?: "Unavailable",color=if(backup==null) C.dim else C.batt,fontSize=24.sp,fontWeight=FontWeight.Bold)
            if(backup!=null) Text("At about ${backup.observedDischargeA.f1()} A DC battery discharge",color=C.dim,fontSize=T.cap)
            else Text("Requires a current charge estimate and five consecutive minutes of reasonably stable discharge.",color=C.dim,fontSize=T.cap)
            Text("Actual backup depends on load, temperature, battery condition and inverter cut-off. Not a promised outage duration.",color=C.dim,fontSize=T.cap)
        }
        val night = state.nightPlan?.takeIf { relevant && NightPlanningRepository.isCurrent(it, p, now) }
        val sunset=state.sunset?.takeIf{relevant}?.let{pk.nisar.solarmaster.data.SunsetReadinessRepository.current(it,p,anchor,r,now)}
        if (!Demo.on) NightPlanCard(night, p.reservePct, r != null, sunset)
        if (!Demo.on && pk.nisar.solarmaster.data.ProductAnalysis.allowed()) {
            val cycles = state.cycleReview?.takeIf { relevant && pk.nisar.solarmaster.data.BatteryCycleRepository.current(it,now) }
            BatteryCycleCard(cycles?.evidence)
            SunsetAuditCard(pk.nisar.solarmaster.data.SunsetPathAuditRepository.current(state.sunsetAudit,p,now))
        }
        Section("Observed battery stress")
        val days=if(relevant) state.days else emptyList()
        val recent=days.takeLast(7)
        GCard(Modifier.fillMaxWidth()) {
            if(recent.none { it.coveredMinutes>0 }) Text("No sufficiently connected current samples yet.",color=C.dim,fontSize=T.cap)
            else {
                RowItem("Observed charge",reading(recent.sumOf { it.chargeAh },"Ah"))
                RowItem("Observed discharge",reading(recent.sumOf { it.dischargeAh },"Ah"))
                RowItem("Lowest observed voltage",reading(recent.mapNotNull { it.minV }.minOrNull(),"V"))
                RowItem("Below configured warning", "${recent.sumOf { it.lowVoltageMinutes }} observed min")
                Text("Last seven available dates · ${recent.sumOf { it.coveredMinutes }} integrated minutes. Partial days and gaps are not extrapolated.",color=C.dim,fontSize=T.cap)
            }
            val recoveries=if(relevant) state.recoveries else emptyList()
            if(recoveries.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("Recent voltage recovery",color=C.text,fontWeight=FontWeight.SemiBold)
                val e=recoveries.first()
                Text("${e.fromV.f1()} → ${e.toV.f1()} V as discharge fell from ${e.fromA.f0()} to ${e.toA.f0()} A",color=C.text,fontSize=T.cap)
                e.reportedJump?.let { Text("Inverter level changed by ${it.f0()} percentage points",color=C.dim,fontSize=T.cap) }
                Text(stamp(e.minute)+" · consistent with load relief; not proof of recharge or battery failure.",color=C.dim,fontSize=T.cap)
            }
            Text("These observations do not measure remaining battery life or capacity loss. Repeated stress warrants review against the manufacturer's specifications.",color=C.dim,fontSize=T.cap)
            OutlinedButton(onClick={history=!history}) { Text(if(history) "Hide history" else "Show daily history") }
        }
        if(history) days.asReversed().forEach { day ->
            GCard(Modifier.fillMaxWidth().padding(top=8.dp)) {
                Text(day.date.toString(),color=C.text,fontWeight=FontWeight.SemiBold)
                RowItem("Coverage","${day.coveredMinutes} / 1440 min")
                RowItem("Observed charge / discharge","${day.chargeAh.f1()} / ${day.dischargeAh.f1()} Ah")
                RowItem("Lowest voltage",reading(day.minV,"V"))
                RowItem("Below warning","${day.lowVoltageMinutes} observed min")
            }
        }
    }
    if(confirm) {
        var checked by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest={confirm=false},title={Text("Confirm actual full charge")},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Only record a full-charge reference if you have independently confirmed full charge following the battery manufacturer's guidance. A displayed 100% or float mode alone is not proof. Do not change settings or perform unsafe battery work for calibration.")
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(checked=checked,onCheckedChange={checked=it})
                    Text("I have independently confirmed full charge.")
                }
            }
        },confirmButton={TextButton(enabled=checked,onClick={confirm=false;work { BatteryRepository.confirmFull() }}){Text("Record reference")}},
            dismissButton={TextButton(onClick={confirm=false}){Text("Cancel")}})
    }
    if(clear) AlertDialog(onDismissRequest={clear=false},title={Text("Clear charge reference?")},
        text={Text("The current-based estimate and optional full-charge cycle comparison references are cleared. Historical inverter observations remain stored.")},
        confirmButton={TextButton(onClick={clear=false;work { BatteryRepository.clear() }}){Text("Clear")}},
        dismissButton={TextButton(onClick={clear=false}){Text("Cancel")}})
}

@Composable
fun BatterySummary(onOpen: ()->Unit) {
    val s by BatteryRepository.state.collectAsState()
    val version by Store.version.collectAsState()
    val key=remember(version){BatteryRepository.profileKey()}
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while(true){now=System.currentTimeMillis();delay(15_000)} }
    val r=s.reserve?.takeIf { !Demo.on && s.profileKey==key && now/60_000L-it.minute in 0..2 }
    Section("Battery intelligence")
    GCard(Modifier.fillMaxWidth(),onClick=onOpen) {
        Text(r?.let { "${it.percent.f0()}% estimated charge" } ?: "Review battery health",color=if(r==null) C.text else C.batt,fontSize=20.sp,fontWeight=FontWeight.SemiBold)
        Text(r?.let { "Scenario range ${it.lowPct.f0()}–${it.highPct.f0()}% · advisory" } ?: "Charge reference, backup and stress history",color=C.dim,fontSize=T.cap)
    }
}


/** Simple headline first. Scenario assumptions and data quality are available on demand. */
@Composable
private fun NightPlanCard(plan: NightPlan?, reservePct: Double, currentChargeFresh: Boolean, sunset: SunsetReadiness? = null) {
    var details by remember { mutableStateOf(false) }
    GCard(Modifier.fillMaxWidth().padding(bottom=10.dp)) {
        Text("Nighttime energy plan",color=C.text,fontWeight=FontWeight.SemiBold)
        val d=plan?.demand
        val a=plan?.assessment
        if (plan?.status != NightPlanStatus.READY || d == null || a == null) {
            val reason=when (plan?.status) {
                NightPlanStatus.SITE_REQUIRED -> "Confirm the installation location to learn the local night."
                NightPlanStatus.INSUFFICIENT_HISTORY -> "Learning: at least seven well-covered nights are needed."
                NightPlanStatus.MASTER_REQUIRED -> "Awaiting the master mobile's nighttime analysis."
                NightPlanStatus.UNSUPPORTED_PROFILE -> "Confirm the flooded battery and inverter specifications."
                else -> "Awaiting current historical analysis."
            }
            Text(reason,color=C.dim,fontSize=T.cap)
        } else {
            val result=when {
                a.outcome == BackupFeasibility.FULL_BANK_SHORTFALL -> "Grid backup likely needed"
                !currentChargeFresh || a.outcome == BackupFeasibility.CHARGE_UNKNOWN -> "Current charge not established"
                a.outcome == BackupFeasibility.CURRENT_CHARGE_SHORTFALL -> "Current charge may not cover the night"
                a.outcome == BackupFeasibility.POSSIBLY_COVERED -> "Demand within planning scenarios"
                else -> "Backup remains uncertain"
            }
            Text(result,color=if (a.outcome==BackupFeasibility.POSSIBLY_COVERED && currentChargeFresh) C.text else C.warn,
                fontSize=20.sp,fontWeight=FontWeight.SemiBold)
            RowItem("Expected inverter demand","${d.typicalKwh.f1()} kWh","${stamp(d.fromMinute)} to ${stamp(d.toMinute)}")
            RowItem("Demand scenario","${d.lowKwh.f1()}–${d.highKwh.f1()} kWh")
            RowItem("Full battery to reserve","${a.fullBankLowKwh.f1()}–${a.fullBankHighKwh.f1()} kWh",
                "Preserving ${reservePct.f0()}% owner-selected reserve")
            val lo=a.currentLowKwh
            val hi=a.currentHighKwh
            if (currentChargeFresh && lo != null && hi != null) {
                RowItem("At present charge","${lo.f1()}–${hi.f1()} kWh","Not a prediction of charge at sunset")
            }
            RowItem("Typical charge needed at night start","${a.typicalRequiredPct.f0()}%",
                "Under the stated capacity/efficiency scenarios; may exceed 100%")
            if(sunset!=null){
                HorizontalDivider(Modifier.padding(vertical=6.dp))
                Text("Sunset charge outlook",color=C.text,fontWeight=FontWeight.SemiBold)
                Text("${sunset.lowPct.f0()}–${sunset.highPct.f0()}%",color=C.batt,fontSize=24.sp,fontWeight=FontWeight.Bold)
                Text("Typical scenario ${sunset.typicalPct.f0()}% · ${sunset.analogs.size} comparable historical afternoons",color=C.dim,fontSize=T.cap)
                Text(when(sunset.feasibility){
                    SunsetFeasibility.SCENARIO_SHORTFALL->"Compared scenarios fall short of nighttime demand"
                    SunsetFeasibility.WITHIN_SCENARIOS->"Within modeled nighttime demand range"
                    SunsetFeasibility.UNCERTAIN->"Sunset readiness remains uncertain"
                },color=if(sunset.feasibility==SunsetFeasibility.WITHIN_SCENARIOS) C.text else C.warn,fontSize=T.cap)
            } else if (d.fromMinute>System.currentTimeMillis()/60_000L)
                Text("Sunset outlook requires fresh anchored charge, forecast and comparable historical current paths.",color=C.dim,fontSize=T.cap)
            Text("Learned from ${d.nights} nights · advisory only",color=C.dim,fontSize=T.cap)
            TextButton(onClick={details=!details}) { Text(if(details) "Hide planning details" else "Planning details") }
            if(details) {
                sunset?.let{outlook->
                    RowItem("Sunset scenario generated",stamp(outlook.basedOnMinute),"Target ${stamp(outlook.sunsetMinute)}")
                    RowItem("Charge required scenarios","${outlook.minimumRequiredPct.f0()}–${outlook.highRequiredPct.f0()}%")
                    outlook.analogs.forEach{analog->
                        RowItem(analog.date.toString(),"${analog.typicalPct.f0()}% modeled",
                            "${analog.chargeAh.f1()} Ah charge / ${analog.dischargeAh.f1()} Ah discharge observed")
                    }
                    Text("Scenario replays historical net current paths from the current estimated charge. Similar weather and initial readings do not prove equal loads, charging source, state of charge or future behavior. Uses existing capacity and charging-loss assumptions, not measured efficiency. No controller input.",color=C.dim,fontSize=T.cap)
                }
                RowItem("Typical nighttime load",plan.typicalNightW?.let { "${it.f0()} W" } ?: "Unknown")
                RowItem("Lowest accepted coverage",plan.lowestCoveragePct?.let { "${it.f1()}%" } ?: "Unknown")
                RowItem("Sparse-slot fallback","${d.fallbackMinutes} min")
                Text("The range uses historical half-hour demand and capacity/loss scenarios (65–100% nominal capacity, 80–95% AC efficiency). These are not measured battery capacity, a promise of runtime, or manufacturer limits.",
                    color=C.dim,fontSize=T.cap)
                if(a.typicalRequiredPct>100.0) Text("Typical demand would need more than a full charge at the selected reserve. Do not lower safety limits to meet it.",color=C.warn,fontSize=T.cap)
                Text("Stored inverter-output history is not yet installation-bound. External loads are excluded. The plan does not authorize switching or change charging settings.",
                    color=C.dim,fontSize=T.cap)
            }
        }
    }
}
