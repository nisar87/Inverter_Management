package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.WeatherRepository
import pk.nisar.solarmaster.data.DeviceLinkRepository
import pk.nisar.solarmaster.data.SharedSolarRepository
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val dateFmt = DateTimeFormatter.ofPattern("EEE, d MMM",Locale.ENGLISH)
private val hourFmt = DateTimeFormatter.ofPattern("HH:mm",Locale.ENGLISH)
private fun energy(v: Double?) = v?.let { "${it.f1()} kWh" } ?: "Unavailable"
private fun temp(v: Double?) = v?.takeIf { it in -80.0..65.0 }?.let { "${it.f0()}°C" } ?: "—"

@Composable
fun ForecastScreen() {
    val linked by DeviceLinkRepository.state.collectAsState()
    val revision by Store.version.collectAsState()
    val readOnly=remember(linked,revision){DeviceLinkRepository.member && linked.status?.youAreController!=true}
    if(readOnly && !Demo.on){
        SharedSolarScreen()
        return
    }
    val scope = rememberCoroutineScope()
    val version by Store.version.collectAsState()
    val site = remember(version) { WeatherRepository.site() }
    val state by WeatherRepository.state.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var busy by remember { mutableStateOf(false) }
    var setup by remember { mutableStateOf(false) }
    var confirmDisable by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun run(block: () -> Unit) {
        if (busy || Demo.on) return
        busy = true
        scope.launch {
            try { withContext(Dispatchers.IO) { block() }; error = null }
            catch (e: Exception) { error = "Weather settings could not be saved or refreshed." }
            finally { now = System.currentTimeMillis(); busy = false }
        }
    }
    LaunchedEffect(Unit) {
        if (!Demo.on && WeatherRepository.site() != null) withContext(Dispatchers.IO) { WeatherRepository.refresh() }
        while (true) { now = System.currentTimeMillis(); delay(60_000) }
    }
    val today = MeterAccounting.date(now)
    val usable = site != null && state.siteKey == WeatherRepository.key(site) && WeatherPolicy.usable(state.fetchedAt,now)
    Screen("Forecast", "Tomorrow and the following five days") {
        if (Demo.on) Text("Demo · network requests and edits disabled",color=C.warn,fontSize=T.cap)
        error?.let { Text(it,color=C.warn,fontSize=T.cap) }
        if (busy) LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
        if (site == null) {
            GCard(Modifier.fillMaxWidth()) {
                Text("Set your solar installation location",color=C.text,fontWeight=FontWeight.SemiBold,fontSize=20.sp)
                Text("Confirm the fixed installation coordinates. Only coordinates are shared with Open-Meteo for forecasts; inverter and meter history remain on this phone. No continuous phone tracking.",color=C.dim,fontSize=T.cap)
                Button(onClick={ setup=true },enabled=!busy && !Demo.on) { Text("Confirm installation location") }
            }
        } else {
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick={ setup=true },enabled=!busy && !Demo.on) { Text("Change site") }
                OutlinedButton(onClick={ run { WeatherRepository.refresh() } },enabled=!busy && !Demo.on) { Text("Refresh") }
            }
            if (usable) {
                val stamp=java.time.Instant.ofEpochMilli(state.fetchedAt).atZone(MeterAccounting.zone).format(DateTimeFormatter.ofPattern("d MMM HH:mm",Locale.ENGLISH))
                Text("Weather updated $stamp" + if(WeatherPolicy.fresh(state.fetchedAt,now)) "" else " · cached / older forecast",color=C.dim,fontSize=T.cap)
                state.error?.let { Text(it,color=C.warn,fontSize=T.cap) }
                val calibration=state.calibration
                GCard(Modifier.fillMaxWidth().padding(vertical=8.dp)) {
                    Text(if(calibration==null) "Learning your installation" else "Learned from ${calibration.days} matched days",color=C.text,fontWeight=FontWeight.SemiBold,fontSize=18.sp)
                    Text(if(calibration==null) "At least 15 sufficiently complete days matched with historical weather are needed. Reference yield is a rough horizontal-radiation estimate, not expected actual harvest." else "Harvest estimates reflect previous installation and usage conditions. Actual production can differ because of weather, load, battery state and curtailment.",color=C.dim,fontSize=T.cap)
                    calibration?.validationMaeKwh?.let { Text("Retrospective fit error: ${it.f1()} kWh (${calibration.validationDays} held-out days; not future forecast error)",color=C.dim,fontSize=T.cap) }
                }
                val tomorrowPrediction = state.predictions.firstOrNull { it.date==today.plusDays(1) }
                val hourlyPlan = remember(tomorrowPrediction,state.hours) {
                    tomorrowPrediction?.let { SolarDayPlanning.plan(it,state.hours) }
                }
                SolarPlanningCard(hourlyPlan,WeatherPolicy.fresh(state.fetchedAt,now))
                val demand = state.demand?.takeIf { it.date==today.plusDays(1) }
                val comparison = state.demandComparison?.takeIf {
                    it.date==today.plusDays(1) && WeatherPolicy.fresh(state.fetchedAt,now)
                }
                if (!Demo.on && pk.nisar.solarmaster.data.ProductAnalysis.allowed()) {
                    DemandPlanningCard(demand,comparison)
                    val gridForecast=pk.nisar.solarmaster.data.GridForecastRepository.current(state.gridForecast,now)
                    GridForecastCard(gridForecast,today,WeatherPolicy.fresh(state.fetchedAt,now),
                        state.gridForecast?.audit.takeIf{gridForecast!=null})
                }

                WeatherPolicy.dates(today).forEach { day ->
                    val p=state.predictions.firstOrNull { it.date==day }
                    GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)) {
                        Text(if(day==today.plusDays(1)) "Tomorrow · ${day.format(dateFmt)}" else day.format(dateFmt),color=C.text,fontWeight=FontWeight.SemiBold)
                        if(p==null) Text("Forecast not available",color=C.warn,fontSize=T.cap)
                        else {
                            Text(WeatherPolicy.condition(p.weather.code),color=C.dim)
                            Text(energy(p.harvestKwh ?: p.referenceKwh),color=C.solar,fontSize=25.sp,fontWeight=FontWeight.Bold)
                            Text(if(p.harvestKwh==null) "Uncalibrated reference yield" else "Expected harvested energy",color=C.dim,fontSize=T.cap)
                            if(p.lowKwh!=null && p.highKwh!=null) Text("Planning range: ${p.lowKwh.f1()}–${p.highKwh.f1()} kWh",color=C.dim,fontSize=T.cap)
                            RowItem("Outdoor temperature", "${temp(p.weather.minC)} / ${temp(p.weather.maxC)}")
                            RowItem("Rain",p.weather.rainMm?.let { "${it.f1()} mm" } ?: "Unknown")
                            RowItem("Wind",p.weather.windKmh?.let { "${it.f0()} km/h" } ?: "Unknown")
                            RowItem("Sunshine",p.weather.sunshineHours?.let { "${it.f1()} h" } ?: "Unknown")
                            RowItem("Sunrise / sunset","${p.weather.sunrise?.format(hourFmt) ?: "—"} / ${p.weather.sunset?.format(hourFmt) ?: "—"}")
                            val slots=WeatherPolicy.sunnyHours(state.hours,day)
                            if(slots.isNotEmpty()) Text("Higher-radiation hours (ending at): "+slots.joinToString(", ") { it.time.format(hourFmt) },color=C.dim,fontSize=T.cap)
                        }
                    }
                }
                Text("These are weather-based planning suggestions only. Check actual solar output, battery reserve and equipment limits before running appliances. No weather forecast controls the breaker.",color=C.dim,fontSize=T.cap)
            } else {
                GCard(Modifier.fillMaxWidth().padding(vertical=8.dp)) {
                    Text("Forecast unavailable or expired",color=C.warn,fontWeight=FontWeight.SemiBold)
                    Text(state.error ?: "Refresh when the network is available. Old forecasts will not be presented as current.",color=C.dim,fontSize=T.cap)
                }
            }
            if (!Demo.on && state.siteKey == WeatherRepository.key(site)) ForecastAccuracyCard(state.accuracy)
            TextButton(onClick={ confirmDisable=true },enabled=!busy && !Demo.on) { Text("Disable weather and clear cached forecasts") }
        }
        Text("Weather data: Open-Meteo · personal noncommercial use",color=C.dim,fontSize=T.cap,modifier=Modifier.padding(vertical=10.dp))
    }
    if(setup) {
        var lat by remember { mutableStateOf(Store.lat.takeIf { it.isFinite() }?.toString().orEmpty()) }
        var lon by remember { mutableStateOf(Store.lon.takeIf { it.isFinite() }?.toString().orEmpty()) }
        var consent by remember { mutableStateOf(false) }
        val a=lat.toDoubleOrNull(); val b=lon.toDoubleOrNull()
        val valid=a!=null && b!=null && SolarSite(a,b,Store.panelW/1000.0).valid
        AlertDialog(onDismissRequest={setup=false},title={Text("Fixed installation location")},text={
            Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Text("Check or correct these coordinates for the panels, not your phone's current position. Initial historical calibration assumes the same installation.")
                OutlinedTextField(value=lat,onValueChange={lat=it},label={Text("Latitude")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),singleLine=true)
                OutlinedTextField(value=lon,onValueChange={lon=it},label={Text("Longitude")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),singleLine=true)
                Row { Checkbox(checked=consent,onCheckedChange={consent=it}); Text("I confirm the site and permit weather requests for these coordinates.") }
            }
        },confirmButton={TextButton(enabled=valid && consent,onClick={
            setup=false; if(a!=null && b!=null) run { WeatherRepository.confirmSite(a,b,true); WeatherRepository.refresh() }
        }){Text("Save and enable")}},dismissButton={TextButton(onClick={setup=false}){Text("Cancel")}})
    }
    if(confirmDisable) AlertDialog(onDismissRequest={confirmDisable=false},title={Text("Disable weather?")},
        text={Text("Weather requests stop and cached forecasts and their accuracy ledger are removed. Inverter and meter history are retained.")},
        confirmButton={TextButton(onClick={confirmDisable=false;run { WeatherRepository.disable() }}){Text("Disable")}},
        dismissButton={TextButton(onClick={confirmDisable=false}){Text("Cancel")}})
}

@Composable
fun ForecastSummary(onOpen: () -> Unit) {
    val linked by DeviceLinkRepository.state.collectAsState()
    val revision by Store.version.collectAsState()
    val readOnly=remember(linked,revision){DeviceLinkRepository.member && linked.status?.youAreController!=true}
    if(readOnly && !Demo.on){
        val shared=sharedSolarNow()
        val next=shared?.days?.firstOrNull()
        Section("Solar outlook")
        GCard(Modifier.fillMaxWidth(),onClick=onOpen){
            Text("Tomorrow",color=C.dim,fontSize=T.cap)
            Text(next?.referenceKwh?.let{energy(it)} ?: "Awaiting master forecast",color=C.solar,fontSize=22.sp,fontWeight=FontWeight.SemiBold)
            Text("Master's uncalibrated reference · advisory",color=C.dim,fontSize=T.cap)
        }
        return
    }
    val state by WeatherRepository.state.collectAsState()
    val v by Store.version.collectAsState()
    val site=remember(v){WeatherRepository.site()}
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit){while(true){now=System.currentTimeMillis();delay(60_000)}}
    val p=state.predictions.firstOrNull{it.date==MeterAccounting.date(now).plusDays(1)}
        ?.takeIf { site!=null && state.siteKey==WeatherRepository.key(site) && WeatherPolicy.usable(state.fetchedAt,now) }
    Section("Solar outlook")
    GCard(Modifier.fillMaxWidth(),onClick=onOpen){
        Text("Tomorrow",color=C.dim,fontSize=T.cap)
        Text(if(p==null) "Open solar forecast" else energy(p.harvestKwh ?: p.referenceKwh),color=C.solar,fontSize=22.sp,fontWeight=FontWeight.SemiBold)
        Text(if(p==null) "Confirm your site or refresh" else (if(p.harvestKwh==null) "Reference estimate · learning" else "Expected harvest") + " · " + temp(p.weather.maxC) + if(WeatherPolicy.fresh(state.fetchedAt,now)) "" else " · cached",color=C.dim,fontSize=T.cap)
    }
}


/** Viewer presentation only; the quality thread owns final card refinement. */
@Composable private fun sharedSolarNow():SharedSolarOutlook?{
    val received by SharedSolarRepository.state.collectAsState()
    val link by DeviceLinkRepository.state.collectAsState()
    var tick by remember{mutableLongStateOf(0)}
    LaunchedEffect(Unit){while(true){tick++;delay(15_000)}}
    return remember(received,link,tick){SharedSolarRepository.current(received)}
}
@Composable private fun SharedSolarScreen(){
    val outlook=sharedSolarNow()
    Screen("Forecast","Shared by your master phone"){
        Text("Reference yield · weather-based planning, not measured or learned harvest.",color=C.dim,fontSize=T.cap)
        if(outlook==null){
            GCard(Modifier.fillMaxWidth()){
                Text("Awaiting a current master forecast",color=C.warn,fontWeight=FontWeight.SemiBold)
                Text("No weather requests or site setup are needed on this phone.",color=C.dim,fontSize=T.cap)
            }
        }else{
            val stamp=java.time.Instant.ofEpochMilli(outlook.weatherAt).atZone(MeterAccounting.zone)
                .format(DateTimeFormatter.ofPattern("d MMM HH:mm",Locale.ENGLISH))
            Text("Weather updated $stamp",color=C.dim,fontSize=T.cap)
            outlook.days.forEachIndexed{i,d->
                GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)){
                    Text((if(i==0)"Tomorrow · " else "")+d.date.format(dateFmt),color=C.text,fontWeight=FontWeight.SemiBold)
                    Text(WeatherPolicy.condition(d.code),color=C.dim)
                    Text(energy(d.referenceKwh),color=C.solar,fontSize=25.sp,fontWeight=FontWeight.Bold)
                    RowItem("Outdoor temperature","${temp(d.minC)} / ${temp(d.maxC)}")
                    RowItem("Rain",d.rainMm?.let{"${it.f1()} mm"} ?: "Unknown")
                    RowItem("Wind",d.windKmh?.let{"${it.f0()} km/h"} ?: "Unknown")
                    RowItem("Sunshine",d.sunshineHours?.let{"${it.f1()} h"} ?: "Unknown")
                }
            }
            Text("Check actual output and reserve before using appliances. This outlook cannot control equipment.",color=C.dim,fontSize=T.cap)
        }
    }
}
