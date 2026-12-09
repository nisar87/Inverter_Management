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
        JoinInstallation()
    }
}

/**
 * Another phone of the same household: one code from the master phone and nothing else. No inverter key, Tuya key or OpenAI key
 * is asked for; the phone then receives the installation's settings, history and live readings from the server.
 */
@Composable
fun JoinInstallation() {
    val scope = rememberCoroutineScope()
    val incoming by pk.nisar.solarmaster.data.DeviceLinkRepository.incomingPairing.collectAsState()
    var code by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(incoming) { incoming?.let { code = it.toUri() } }
    Text("Already set up on another phone?", color = C.text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 28.dp))
    Text("On the master phone open Activity → Phones → Add a phone, then open the link or paste the code here. No keys are needed on this phone.",
        color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
    OutlinedTextField(value = code, onValueChange = { code = it.take(400) }, label = { Text("Pairing code or link") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(value = name, onValueChange = { name = it.take(40) }, label = { Text("Name for this phone") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
    Button(enabled = code.isNotBlank() && !busy, modifier = Modifier.fillMaxWidth().height(48.dp).padding(top = 8.dp), onClick = {
        busy = true; msg = null
        scope.launch {
            val r = withContext(Dispatchers.IO) { pk.nisar.solarmaster.data.DeviceLinkRepository.pair(code, name) }
            msg = r ?: "Joined."; busy = false
            if (r == null) { code = ""; Store.bump() }
        }
    }) { Text(if (busy) "Joining…" else "Join") }
    msg?.let { Text(it, color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
}

@Composable
fun DashboardScreen(v: Int, onSettings: () -> Unit, onMeters: () -> Unit, onMaintenance: () -> Unit = {}, onForecast: () -> Unit = {}, onBattery: () -> Unit = {}) {
    val s by Engine.status.collectAsState()
    val err by Engine.error.collectAsState()
    val st = s
    Screen("Solar Master", if (st != null) "Updated ${st.lastUpdate}" else "Connecting…",
        action = { GearButton(onSettings) }) {
        val upd by pk.nisar.solarmaster.data.Updater.state.collectAsState()
        if (upd is pk.nisar.solarmaster.data.UpdateState.Available || upd is pk.nisar.solarmaster.data.UpdateState.Ready)
            Pill("Update available", C.accent, Modifier.padding(bottom = 12.dp), onClick = onSettings)
        if (err != null) GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp), glow = C.warn) {
            Text(err ?: "", color = C.warn, fontSize = 13.sp)
        }
        if (st == null) {
            Text("Inverter data unavailable. Whole-house metering can still be checked.", color = C.dim, fontSize = T.cap)
            MeterSummary(onMeters)
            MaintenanceSummary(onMaintenance)
            ForecastSummary(onForecast)
            BatterySummary(onBattery)
            return@Screen
        }
        if (st.stale) GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp), glow = C.warn) {
            Text("No fresh data", color = C.warn, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text("The inverter's WiFi module last reported ${st.updateAgeMin} minutes ago (${st.lastUpdate}). The numbers below are old.", color = C.text, fontSize = 13.sp)
        }


        val sentence = when {
            !st.gridOn && st.observedSoc != null && st.observedSoc < 30 -> "Grid is off; inverter reports ${st.observedSoc.f0()}% battery."
            !st.gridOn -> "Grid is off. The house runs on " + (if (st.pvWatt > 50) "solar and battery" else "battery") + Store.l("grid_changed", 0).let { if (it > 0) " since " + java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(it)) + "." else "." }
            st.pvWatt > 50 && st.chgW > 5 -> "The sun is charging the battery."
            st.pvWatt > 50 -> "The sun is powering the house."
            else -> "The house runs on the grid."
        }
        Text(sentence, color = C.text, fontSize = T.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 12.dp))
        GridControl()
        Row(Modifier.padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GCard(Modifier.weight(1f), onClick = onBattery) { Text("Battery · reported", color = C.dim, fontSize = T.cap); Text(st.observedSoc?.let { "${it.f0()}%" } ?: if (Demo.on) "${st.battPct.f0()}%" else "—", color = C.batt, fontSize = T.title, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
            GCard(Modifier.weight(1f)) { Text("Solar", color = C.dim, fontSize = T.cap); Text("${animatedValue(st.pvWatt).f0()} W", color = C.solar, fontSize = T.title, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
            GCard(Modifier.weight(1f)) { Text("Home", color = C.dim, fontSize = T.cap); Text("${animatedValue(st.loadW).f0()} W", color = C.load, fontSize = T.title, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
        }
        GCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Pill(st.mode.ifBlank { "—" }, if (st.gridOn) C.grid else C.batt)
                Spacer(Modifier.width(8.dp))
                if (st.chargeMode.isNotBlank()) Pill(st.chargeMode, C.batt)
                Spacer(Modifier.weight(1f))
                Text("${st.observedTempsC.maxOrNull()?.let { "${it.f0()}°C" } ?: if (Demo.on) "${st.maxTemp.f0()}°C" else "Temp —"} · fan ${st.fan.f0()}%", color = C.dim, fontSize = 12.sp)
            }
            PowerFlow(st)
        }

        var details by remember { mutableStateOf(false) }
        Section("Details")
        Pill(if (details) "Hide details" else "Show details", C.accentSoft) { details = !details }
        if (details) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GCard(Modifier.weight(1f)) {
                Stat("Grid", if (st.gridOn) "${st.acVolt.f0()} V" else "OFF", if (st.gridOn) C.grid else C.danger)
                Text("${st.acFreq.f1()} Hz · ${st.acAmp.f1()} A", color = C.dim, fontSize = 12.sp)
            }
            GCard(Modifier.weight(1f)) {
                Stat("Output", "${st.outVolt.f0()} V", C.load)
                Text("${st.outFreq.f1()} Hz · ${st.loadA.f1()} A", color = C.dim, fontSize = 12.sp)
            }
        }
        if (details) Spacer(Modifier.height(10.dp))
        if (details) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GCard(Modifier.weight(1f)) {
                Stat("Solar panels", "${st.pvVolt.f0()} V", C.solar)
                Text("${st.pvAmp.f1()} A · ${(st.pvWatt / Store.panelW * 100).coerceIn(0.0, 999.0).f0()}% of panels", color = C.dim, fontSize = 12.sp)
            }
            GCard(Modifier.weight(1f)) {
                Stat("Load used", "${st.loadPct.f0()} %", if (st.loadW >= Store.capacityW * 0.9) C.danger else C.text)
                Text("${st.loadVA.f0()} VA of ${Store.capacityW.toInt()} W", color = C.dim, fontSize = 12.sp)
            }
        }

        val today = Store.days[LocalDate.now().toString()]
        if (today != null) {
            Section("Today")
            GCard(Modifier.fillMaxWidth()) {
                Row {
                    Stat("Solar", "${today.pv.f1()} kWh", C.solar, Modifier.weight(1f))
                    Stat("Inverter grid", today.gridUnits.f1(), C.grid, Modifier.weight(1f))
                    Stat("Used", "${today.outLoad.f1()} kWh", C.load, Modifier.weight(1f))
                }
                Spacer(Modifier.height(10.dp))
                Row {
                    Stat("Grid estimate", "Rs ${(today.gridUnits * Store.rate).f0()}", C.text, Modifier.weight(1f))
                    Stat("Solar value est.", "Rs ${(today.pv * Store.rate).f0()}", C.batt, Modifier.weight(1f))
                    Stat("Peak load", "${today.peakLoad.f0()} W", C.text, Modifier.weight(1f))
                }
            }
        }

        MeterSummary(onMeters)
        MaintenanceSummary(onMaintenance)
        ForecastSummary(onForecast)
        BatterySummary(onBattery)

    }
}

@Composable
private fun MeterSummary(onMeters: () -> Unit) {
    Section("Meters")
    val s by pk.nisar.solarmaster.data.db.MeterRepository.state.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(15_000) } }
    val m = s.active
    val left = m?.let { s.current(it, now) }
    GCard(Modifier.fillMaxWidth(), onClick = onMeters) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (m == null) "Active meter not confirmed" else "${Store.meterName(m)} · In use", color = C.dim, fontSize = T.cap)
                Text(left?.let { "${(it / 100.0).f1()} kWh left" } ?: "Check meter readings",
                    color = if (left == null || left == 0L) C.warn else C.batt, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                Text("170 kWh allowance · whole-house energy", color = C.dim, fontSize = T.cap)
            }
            AppIcon(Ic.Chevron, C.dim, 24)
        }
        if (left != null) LinearProgressIndicator(progress = { (1.0-left/17000.0).toFloat().coerceIn(0f,1f) },
            color = unitColor((17000L-left)/100.0), modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
    }
}

fun unitColor(u: Double): Color {
    val r = u / Store.limit
    return if (r >= 1) C.danger else if (r >= 0.8) C.warn else C.batt
}

@Composable
private fun PowerFlow(s: Status) {
    val tr = rememberInfiniteTransition(label = "flow")
    val moving by tr.animateFloat(0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing)), label = "phase")
    // Old data and the phone's reduce-motion setting stop the movement: a flow is only drawn moving when it is real and current.
    val still = s.stale || LocalReduceMotion.current
    val ph = if (still) 0.5f else moving
    Box(Modifier.fillMaxWidth().height(340.dp).padding(top = 10.dp)) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width; val h = size.height
            val c = Offset(w / 2, h / 2)
            val solar = Offset(w * 0.17f, h * 0.16f); val grid = Offset(w * 0.83f, h * 0.16f)
            val batt = Offset(w * 0.17f, h * 0.84f); val home = Offset(w * 0.83f, h * 0.84f)
            fun flow(a: Offset, b: Offset, color: Color, active: Boolean) {
                drawLine(color.copy(alpha = if (s.stale) 0.1f else if (active) 0.45f else 0.12f), a, b, strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
                if (active && !s.stale) for (i in 0..2) {
                    val t = (ph + i / 3f) % 1f
                    val p = Offset(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
                    drawCircle(color.copy(alpha = 0.25f), 9.dp.toPx(), p)
                    drawCircle(color, 4.5.dp.toPx(), p)
                }
            }
            flow(solar, c, C.solar, s.pvWatt > 5)
            flow(grid, c, C.grid, s.gridOn && s.acWatt > 5)
            if (s.disW > 5) flow(batt, c, C.batt, true) else flow(c, batt, C.batt, s.chgW > 5)
            flow(c, home, C.load, s.loadW > 5)
        }
        Node(Modifier.align(Alignment.TopStart), Ic.Sun, "Solar", "${s.pvWatt.f0()} W", C.solar)
        Node(Modifier.align(Alignment.TopEnd), if (s.gridOn) Ic.GridOn else Ic.GridOff, "Grid", if (s.gridOn) "${s.acWatt.f0()} W" else "OFF", if (s.gridOn) C.grid else C.danger)
        Node(Modifier.align(Alignment.BottomStart), Ic.Battery, "${s.battPct.f0()}% · ${s.battVolt.f1()} V",
            if (s.disW > 5) "-${s.disW.f0()} W" else if (s.chgW > 5) "+${s.chgW.f0()} W" else "idle", C.batt)
        Node(Modifier.align(Alignment.BottomEnd), Ic.House, "Home", "${s.loadW.f0()} W", C.load)
        Box(Modifier.align(Alignment.Center).size(74.dp).clip(CircleShape).background(C.card2).border(2.dp, C.accent, CircleShape),
            contentAlignment = Alignment.Center) { AppIcon(Ic.Bolt, C.accentSoft, 30) }
    }
}

@Composable
private fun Node(modifier: Modifier, icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, value: String, color: Color) {
    Column(modifier.width(124.dp).clip(RoundedCornerShape(18.dp)).background(C.bg.copy(alpha = 0.85f))
        .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(18.dp)).padding(vertical = 10.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        AppIcon(icon, color, 24)
        Text(value, color = color, fontSize = 19.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(label, color = C.dim, fontSize = 11.sp, maxLines = 1, textAlign = TextAlign.Center)
    }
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
        val sb by pk.nisar.solarmaster.data.SharedSync.liveBreaker.collectAsState()
        // A phone that cannot reach the breaker shows the master phone's reading, and says so.
        Text("Breaker: " + when {
            r == null && sb != null -> when { !sb!!.fresh -> "no fresh reading from the master phone"; sb!!.closed == true -> "on (from the master phone)"; sb!!.closed == false -> "off (from the master phone)"; else -> "position unknown" }
            r == null -> "not connected"; br.freshness == pk.nisar.solarmaster.core.TuyaDecode.Freshness.STALE -> "no fresh reading"
            r.closed == true -> "on"; r.closed == false -> "off"; else -> "position unknown" }, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
        if (link.linked) {
            var asked by remember { mutableStateOf<String?>(null) }
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("Turn grid ON now", C.accentSoft) { scope.launch(kotlinx.coroutines.Dispatchers.IO) { asked = pk.nisar.solarmaster.data.DeviceLinkRepository.requestGrid(true) } }
                Pill("Turn grid OFF now", C.accentSoft) { scope.launch(kotlinx.coroutines.Dispatchers.IO) { asked = pk.nisar.solarmaster.data.DeviceLinkRepository.requestGrid(false) } }
            }
            asked?.let { Text(it, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
        }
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
