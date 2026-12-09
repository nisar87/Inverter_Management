@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.MeterEngine
import pk.nisar.solarmaster.data.SolarApi
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.service.Engine
import java.time.LocalDate
import java.util.Locale

@Composable
fun Onboarding() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var key by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        AppIcon(Ic.Sun, C.solar, 54)
        Text("Solar Master", color = C.text, fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Text("Paste the API key from iSetting → API Access. It is stored encrypted on this phone only.",
            color = C.dim, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp, bottom = 20.dp))
        OutlinedTextField(value = key, onValueChange = { key = it }, label = { Text("API key") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
        Spacer(Modifier.height(16.dp))
        Button(enabled = key.trim().length > 8 && !busy, modifier = Modifier.fillMaxWidth().height(52.dp), onClick = {
            busy = true; msg = null
            scope.launch {
                Store.apiKey = key
                val err = withContext(Dispatchers.IO) { try { SolarApi.status(); null } catch (e: Exception) { e.message ?: "Failed" } }
                if (err != null) { Store.apiKey = ""; msg = err } else Engine.startService(ctx)
                busy = false
            }
        }) { Text(if (busy) "Checking…" else "Connect") }
        if (msg != null) Text(msg!!, color = C.danger, modifier = Modifier.padding(top = 12.dp))
    }
}

@Composable
fun DashboardScreen(v: Int, onSettings: () -> Unit, onMeters: () -> Unit, onMaintenance: () -> Unit = {}, onForecast: () -> Unit = {}, onBattery: () -> Unit = {}) {
    val status by Engine.status.collectAsState()
    val err by Engine.error.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while(true){now=System.currentTimeMillis();kotlinx.coroutines.delay(15_000)} }
    val zone=runCatching{java.time.ZoneId.of(Store.s("vendor_zone","Asia/Karachi"))}
        .getOrDefault(pk.nisar.solarmaster.core.MeterAccounting.zone)
    val power=pk.nisar.solarmaster.core.HomePowerEvidence.fromStatus(status,now,zone,Demo.on)
    val date=pk.nisar.solarmaster.core.MeterAccounting.date(now)
    Screen("Solar Master",date.format(java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMM",Locale.ENGLISH)),
        action={GearButton(onSettings)}){
        if(Demo.on){
            StatusBanner(Kind.Info,"Demo mode","Example energy readings only. Live records and controls are not opened.",
                modifier=Modifier.padding(bottom=8.dp))
            HomeEnergyCard(power)
            return@Screen
        }
        val upd by pk.nisar.solarmaster.data.Updater.state.collectAsState()
        if(upd is pk.nisar.solarmaster.data.UpdateState.Available || upd is pk.nisar.solarmaster.data.UpdateState.Ready)
            Pill("Update available",C.accent,Modifier.padding(bottom=8.dp),onClick=onSettings)
        if(err!=null)StatusBanner(Kind.Warning,"Inverter connection needs attention",
            "Check the connection if fresh readings do not return.",modifier=Modifier.padding(bottom=8.dp))
        HomeEnergyCard(power,onBattery)
        // Keep the existing shared intent / simulation component untouched. No new actuator path.
        GridControl()
        val meters by pk.nisar.solarmaster.data.db.MeterRepository.state.collectAsState()
        HomeMeterPanel((0..1).map{Store.meterName(it)},meters.active,
            (0..1).map{meters.current(it,now)},onMeters)
        HomeOutlookCard(now,onForecast,onBattery)
        MaintenanceSummary(onMaintenance)
        val today=remember(v,date){Store.days[date.toString()]}
        if(today!=null){
            Section("Today · inverter totals")
            GCard(Modifier.fillMaxWidth()){
                fun kwh(x:Double)=x.takeIf{it.isFinite() && it>=0}?.let{"${it.f1()} kWh"} ?: "Unavailable"
                RowItem("Solar generated",kwh(today.pv))
                RowItem("Inverter grid energy",kwh(today.gridUnits))
                RowItem("Inverter output",kwh(today.outLoad))
                Text("Provider totals, not whole-house grid import or verified bill savings.",color=C.dim,fontSize=T.cap)
            }
        }
    }
}

fun unitColor(u: Double): Color {
    val r = u / Store.limit
    return if (r >= 1) C.danger else if (r >= 0.8) C.warn else C.batt
}

/** Auto / Keep ON / Keep OFF. The choice is kept until you change it. In this version it is recorded and explained; the breaker is not switched. */
@Composable
fun GridControl() {
    val scope = rememberCoroutineScope()
    var intent by remember { mutableStateOf(pk.nisar.solarmaster.service.SimController.intent) }
    val d by pk.nisar.solarmaster.service.SimController.latest.collectAsState()
    val link by pk.nisar.solarmaster.data.DeviceLinkRepository.state.collectAsState()
    // With a server link the shared instruction is shown, so every phone agrees on what the owner chose.
    LaunchedEffect(link.status?.intentGen, link.lastOkMono) {
        pk.nisar.solarmaster.data.DeviceLinkRepository.sharedIntent()?.let { shared ->
            if (shared != intent) intent = shared
        }
    }
    val br by pk.nisar.solarmaster.service.TuyaMonitor.state.collectAsState()
    GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Grid", color = C.dim, fontSize = T.cap, modifier = Modifier.weight(1f))
            Pill("Simulation", C.accentSoft)
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(C.glass).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(pk.nisar.solarmaster.core.Intent.AUTO to "Auto", pk.nisar.solarmaster.core.Intent.KEEP_ON to "Keep ON", pk.nisar.solarmaster.core.Intent.KEEP_OFF to "Keep OFF").forEach { (i, label) ->
                val on = i == intent
                Box(Modifier.weight(1f).heightIn(min = 52.dp).clip(RoundedCornerShape(12.dp)).background(if (on) C.accent else androidx.compose.ui.graphics.Color.Transparent)
                    .clickable {
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            if (pk.nisar.solarmaster.data.DeviceLinkRepository.configured) {
                                // Linked: the choice takes effect only once the server confirms it; the screen then follows the shared state.
                                pk.nisar.solarmaster.data.DeviceLinkRepository.pushIntent(i)
                                pk.nisar.solarmaster.data.DeviceLinkRepository.sharedIntent()?.let { intent = it }
                            } else { intent = i; pk.nisar.solarmaster.service.SimController.intent = i }
                            pk.nisar.solarmaster.service.SimController.evaluate(force = true)
                        }
                    }, contentAlignment = Alignment.Center) {
                    Text(label, color = if (on) C.onAccent else C.dim, fontSize = T.body, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium)
                }
            }
        }
        Text(when (intent) {
            pk.nisar.solarmaster.core.Intent.AUTO -> "The app decides from sun, battery and meter."
            pk.nisar.solarmaster.core.Intent.KEEP_ON -> "Grid stays on until you pick Auto or Keep OFF. Use it for the pump."
            pk.nisar.solarmaster.core.Intent.KEEP_OFF -> "Grid stays off until you pick Auto or Keep ON."
        }, color = C.text, fontSize = T.cap, modifier = Modifier.padding(top = 10.dp))
        val r = br.reading
        Text("Breaker: " + when { r == null -> "not connected"; br.freshness == pk.nisar.solarmaster.core.TuyaDecode.Freshness.STALE -> "no fresh reading"
            r.closed == true -> "on"; r.closed == false -> "off"; else -> "position unknown" }, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
        d?.let { dd -> Text("Would do: " + actionText(dd.action.name) + ". " + dd.reasons.firstOrNull()?.let { pk.nisar.solarmaster.core.Reasons.explain(it) }.orEmpty(),
            color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
        Text("Nothing is switched by this version. It records what it would do.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
        link.notice?.let { Text(it, color = C.warn, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
        if (link.linked) Text(roleText(link.role(pk.nisar.solarmaster.data.DeviceLinkRepository.monoClock())), color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
    }
}

fun roleText(r: pk.nisar.solarmaster.core.DeviceRole) = when (r) {
    pk.nisar.solarmaster.core.DeviceRole.CONTROLLER -> "This phone is the controller."
    pk.nisar.solarmaster.core.DeviceRole.VIEWER -> "This phone is a viewer. Another phone is the controller."
    pk.nisar.solarmaster.core.DeviceRole.NO_CONTROLLER -> "No phone is the controller right now, so nothing runs automatically."
    pk.nisar.solarmaster.core.DeviceRole.OFFLINE -> "The server cannot be reached. This phone is not acting as the controller."
    pk.nisar.solarmaster.core.DeviceRole.UNLINKED -> "Not linked to a server."
}
