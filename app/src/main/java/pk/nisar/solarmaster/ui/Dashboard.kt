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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
    Column(Modifier.fillMaxSize().verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.Center) {
        AppIcon(Ic.Sun, C.solar, 54)
        Text("Solar Master", color = C.text, fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Text("Connect to your server, or use your own inverter key.", color = C.dim, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
        JoinInstallation()
        Text("No server? Use your inverter key", color = C.text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 28.dp))
        Text("Paste the API key from iSetting → API Access. It is stored encrypted on this phone only.",
            color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp))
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

/**
 * Another phone of the same household: one code from the master phone and nothing else. No inverter key, Tuya key or OpenAI key
 * is asked for; the phone then receives the installation's settings, history and live readings from the server.
 */
@Composable
fun JoinInstallation() {
    val scope = rememberCoroutineScope()
    val incoming by pk.nisar.solarmaster.data.DeviceLinkRepository.incomingPairing.collectAsState()
    var code by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(incoming) { incoming?.let { code = it.toUri() } }
    Text("Have a link or code?", color = C.text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 24.dp))
    Text("Your server page makes it: Add a phone, then Make link. Opening the link fills this box for you.",
        color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
    OutlinedTextField(value = code, onValueChange = { code = it.take(400) }, label = { Text("Link or code") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    // Local HTTPS: the owner compares the host's complete fingerprint with the one the host shows before this phone trusts it.
    val parsed = remember(code) { pk.nisar.solarmaster.core.PairingLinks.parse(code) }
    var fingerprintChecked by remember(code) { mutableStateOf(false) }
    val needsFingerprint = parsed?.pin != null
    if (needsFingerprint) {
        Text("Host fingerprint", color = C.text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
        Text(pk.nisar.solarmaster.core.TlsPins.fingerprint(parsed!!.pin!!), color = C.text, fontSize = 13.sp,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, modifier = Modifier.semantics { contentDescription = "Host fingerprint" })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = fingerprintChecked, onCheckedChange = { fingerprintChecked = it })
            Text("It matches the fingerprint on my server page", color = C.dim, fontSize = 13.sp)
        }
    }
    Button(enabled = code.isNotBlank() && !busy && (!needsFingerprint || fingerprintChecked), modifier = Modifier.fillMaxWidth().height(48.dp).padding(top = 8.dp), onClick = {
        busy = true; msg = null
        scope.launch {
            val r = withContext(Dispatchers.IO) { pk.nisar.solarmaster.data.DeviceLinkRepository.pair(code, "My phone") }
            msg = r ?: "Joined."; busy = false
            if (r == null) { code = ""; Store.bump() }
        }
    }) { Text(if (busy) "Joining…" else "Join") }
    msg?.let { Text(it, color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
}

@Composable
fun DashboardScreen(v: Int, onSettings: () -> Unit, onMeters: () -> Unit, onMaintenance: () -> Unit = {}, onForecast: () -> Unit = {}, onBattery: () -> Unit = {}) {
    val status by Engine.status.collectAsState()
    val err by Engine.error.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while(true){now=System.currentTimeMillis();kotlinx.coroutines.delay(5_000)} }
    val zone=runCatching{java.time.ZoneId.of(Store.s("vendor_zone","Asia/Karachi"))}
        .getOrDefault(pk.nisar.solarmaster.core.MeterAccounting.zone)
    // A reading fetched after the last clock tick must not look "from the future": the clock is never older than the reading it judges.
    val power=pk.nisar.solarmaster.core.HomePowerEvidence.fromStatus(status,pk.nisar.solarmaster.core.HomePowerEvidence.judgedAt(now,status),zone,Demo.on)
    val date=pk.nisar.solarmaster.core.MeterAccounting.date(now)
    Screen("Solar Master",date.format(java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMM",Locale.ENGLISH)),
        action={GearButton(onSettings)}){
        if(Demo.on){
            StatusBanner(Kind.Info,"Demo mode","Example energy readings only. Live records and controls are not opened.",
                modifier=Modifier.padding(bottom=8.dp))
            Text("Demo \u00b7 example readings",color=C.dim,fontSize=T.cap,modifier=Modifier.padding(bottom=6.dp))
            PowerFlowCard(power,null)
            BatteryStrip(power)
            return@Screen
        }
        val upd by pk.nisar.solarmaster.data.Updater.state.collectAsState()
        if(upd is pk.nisar.solarmaster.data.UpdateState.Available || upd is pk.nisar.solarmaster.data.UpdateState.Ready)
            Pill("Update available",C.accent,Modifier.padding(bottom=8.dp),onClick=onSettings)
        HomeHero(power,err!=null)
        PowerFlowCard(power,status?.gridOn)
        BatteryStrip(power)
        HomeNotice() // ONE box, shown only when something really needs the owner
        // Everything else is one tap away. The front shows the picture, the battery and one status line.
        var details by rememberSaveable{mutableStateOf(false)}
        GCard(Modifier.fillMaxWidth().padding(bottom=12.dp),onClick={details=!details}){
            Row(verticalAlignment=Alignment.CenterVertically){
                Column(Modifier.weight(1f)){
                    Text(if(details)"Show less" else "More",color=C.text,fontSize=T.body,fontWeight=FontWeight.SemiBold)
                }
                Text(if(details)"\u25b2" else "\u25bc",color=C.dim,fontSize=T.body)
            }
        }
        if(details){
            ReadinessCard(v,onSettings,onMeters,onMaintenance,onForecast)
            LiveLine(power,now,err!=null)
            HomeEnergyCard(power,onBattery)
            // Keep the existing shared intent / simulation component untouched. No new actuator path.
            GridControl()
            DecisionCard()
            val meters by pk.nisar.solarmaster.data.db.MeterRepository.state.collectAsState()
            HomeMeterPanel((0..1).map{Store.meterName(it)},meters.active,
                (0..1).map{meters.current(it,now)},onMeters)
            SolarStringCard(status)
            HomeOutlookCard(now,onForecast,onBattery)
            MaintenanceSummary(onMaintenance)
            val today=remember(v,date){Store.days[date.toString()]}
            if(today!=null){
                Section("Today \u00b7 inverter totals")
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
}

/**
 * The only warning box on Home. It appears only when the owner has something to do: the server cannot be reached, backups are failing
 * or locked, or a meter is near its limit. "Server data is old" is left out: this phone reads its numbers from the server itself,
 * and the status line at the top already says when readings are old. Display only.
 */
@Composable
private fun HomeNotice() {
    val link by pk.nisar.solarmaster.data.DeviceLinkRepository.state.collectAsState()
    val backup by pk.nisar.solarmaster.data.ServerInsightsRepository.backup.collectAsState()
    val meter by pk.nisar.solarmaster.data.ServerInsightsRepository.meter.collectAsState()
    val archive by pk.nisar.solarmaster.data.ArchiveRepository.status.collectAsState()
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { pk.nisar.solarmaster.data.ServerInsightsRepository.refresh() } }
            kotlinx.coroutines.delay(5 * 60_000L)
        }
    }
    val state = currentServerState(link)
    val lines = buildList {
        archive.problem?.let { add(it) }
        addAll(pk.nisar.solarmaster.core.ServerAttention.lines(link.linked, state, backup, meter).filter { it != "Server data is old." })
    }.distinct()
    if (lines.isEmpty()) return
    StatusBanner(Kind.Warning, "Needs your attention", lines.take(3).joinToString("\n"), modifier = Modifier.padding(bottom = 8.dp))
}

/** One plain line at the very top: is everything fine right now? Display only. */
@Composable
private fun HomeHero(power: pk.nisar.solarmaster.core.HomePower, connectionProblem: Boolean) {
    val q = power.quality
    val (head, sub, col) = when {
        connectionProblem || q == pk.nisar.solarmaster.core.HomeReadingQuality.UNAVAILABLE || q == pk.nisar.solarmaster.core.HomeReadingQuality.STALE ->
            Triple("Needs attention", "Readings are old or missing. Check the internet and the inverter.", C.warn)
        q == pk.nisar.solarmaster.core.HomeReadingQuality.PARTIAL -> Triple("Mostly fine", "Some readings are missing right now.", C.warn)
        else -> Triple("All good", "Live readings are coming in.", C.batt)
    }
    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).clip(CircleShape).background(col))
        Column(Modifier.padding(start = 10.dp)) {
            Text(head, color = C.text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(sub, color = C.dim, fontSize = T.cap)
        }
    }
}

/** Solar string voltage: display and warning only. Limits are the Inverex Yukon 3.2 kW datasheet (max 500 V open circuit, MPPT 120-450 V, array 4000 W). No command path. */
@Composable
private fun SolarStringCard(st: Status?) {
    // One set of limits for the card and the alerts: the system profile (audit H-2). Default: 500 V maximum, warning 15 V under it.
    val sp = pk.nisar.solarmaster.core.SystemProfile.current(); val maxV = sp.pvOcV; val warnV = sp.pvAlertV
    val vocCold = pk.nisar.solarmaster.core.PvStringEstimate.vocAt(Store.f("pv_panels", 0f).toInt(), Store.f("pv_voc_panel", 0f).toDouble(), Store.f("pv_temp_coeff", -0.27f).toDouble(), Store.f("pv_low_temp", 0f).toDouble())
    val vocLevel = pk.nisar.solarmaster.core.PvStringEstimate.level(vocCold, maxV)
    val v = st?.pvVolt?.takeIf { it.isFinite() && it in 1.0..600.0 && st.pvAmp.isFinite() && !st.stale }
    val a = st?.pvAmp?.takeIf { it.isFinite() && it in 0.0..100.0 }
    var peakTenths by remember { mutableLongStateOf(Store.l("pv_peak_v10", 0L)) }
    var peakAt by remember { mutableLongStateOf(Store.l("pv_peak_at", 0L)) }
    LaunchedEffect(v) {
        if (v != null && (v * 10).toLong() > peakTenths) {
            peakTenths = (v * 10).toLong(); peakAt = System.currentTimeMillis()
            Store.quiet("pv_peak_v10", peakTenths); Store.quiet("pv_peak_at", peakAt)
            if (v >= warnV) pk.nisar.solarmaster.core.Diag.warn(pk.nisar.solarmaster.core.DiagCat.APP, "pv.voltage.high", ctx = mapOf("volts" to v))
        }
    }
    val peak = peakTenths / 10.0
    Section("Solar panels")
    if (v != null && v >= warnV)
        StatusBanner(Kind.Warning, "PV voltage is close to the limit", "${v.toInt()} V now. The inverter limit is ${maxV.toInt()} V. Ask your installer about the panel count in cold weather.", modifier = Modifier.padding(bottom = 8.dp))
    if (vocLevel == pk.nisar.solarmaster.core.PvStringEstimate.Level.OVER)
        StatusBanner(Kind.Warning, "Cold mornings may push the panels over the inverter limit", "Estimated ${vocCold!!.toInt()} V open circuit at ${Store.f("pv_low_temp", 0f).toInt()} °C. The inverter limit is ${maxV.toInt()} V. Ask your installer to check this before winter mornings.", modifier = Modifier.padding(bottom = 8.dp))
    else if (vocLevel == pk.nisar.solarmaster.core.PvStringEstimate.Level.CLOSE)
        StatusBanner(Kind.Warning, "Cold mornings come close to the inverter limit", "Estimated ${vocCold!!.toInt()} V open circuit at ${Store.f("pv_low_temp", 0f).toInt()} °C. The inverter limit is ${maxV.toInt()} V.", modifier = Modifier.padding(bottom = 8.dp))
    GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        RowItem("Cold-morning voltage (estimate)", vocCold?.let { "${it.toInt()} V" } ?: "Not checked", if (vocCold == null) "Enter the panel count and Voc in Settings, Inverter." else "Open circuit at ${Store.f("pv_low_temp", 0f).toInt()} °C. Your installer must confirm.")
        RowItem("Voltage now", v?.let { "${it.f1()} V" } ?: "Unavailable", "Inverter limit ${maxV.toInt()} V. Working range 120 to 450 V.")
        RowItem("Current now", a?.let { "${it.f1()} A" } ?: "Unavailable")
        RowItem("Highest voltage seen", if (peakTenths > 0) "${peak.f1()} V" else "Not recorded yet",
            if (peakAt > 0) java.time.Instant.ofEpochMilli(peakAt).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.ENGLISH)) else null)
        Text("Display only. The app does not switch or change anything from these readings.", color = C.dim, fontSize = T.cap)
    }
}

/** One calm line: is the picture fresh, and is anything wrong. Display only; it reads the same evidence as the energy card. */
@Composable
private fun LiveLine(p: pk.nisar.solarmaster.core.HomePower, now: Long, connectionProblem: Boolean) {
    val at = p.reportedAt
    val ageSec = at?.let { ((now - it) / 1000L).coerceAtLeast(0L) }
    val live = !connectionProblem && ageSec != null && ageSec <= 180 &&
        (p.quality == pk.nisar.solarmaster.core.HomeReadingQuality.LIVE || p.quality == pk.nisar.solarmaster.core.HomeReadingQuality.PARTIAL)
    val dot = if (live) C.batt else C.warn
    val head = when {
        connectionProblem -> "Needs attention"
        live -> "Everything is fine"
        else -> "Waiting for fresh readings"
    }
    val ago = when {
        ageSec == null -> "No reading yet"
        ageSec < 60 -> "Updated ${ageSec} s ago"
        ageSec < 3600 -> "Updated ${ageSec / 60} min ago"
        else -> "Updated more than an hour ago"
    }
    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.foundation.layout.Box(Modifier.size(10.dp).background(dot, androidx.compose.foundation.shape.CircleShape))
        Spacer(Modifier.width(10.dp))
        Text(head, color = C.text, fontSize = T.body, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Text(ago, color = C.dim, fontSize = T.cap)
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
                            if (pk.nisar.solarmaster.data.DeviceLinkRepository.member) {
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
            pk.nisar.solarmaster.core.Intent.AUTO -> "Automatic decisions are simulated using sun, battery and meter evidence."
            pk.nisar.solarmaster.core.Intent.KEEP_ON -> "Requested mode: keep grid on. Switching is not enabled."
            pk.nisar.solarmaster.core.Intent.KEEP_OFF -> "Requested mode: keep grid off. Switching is not enabled."
        }, color = C.text, fontSize = T.cap, modifier = Modifier.padding(top = 10.dp))
        if (intent == pk.nisar.solarmaster.core.Intent.KEEP_ON) BudgetExceptionRow()
        val member = pk.nisar.solarmaster.data.DeviceLinkRepository.member
        val localAuthority = pk.nisar.solarmaster.data.ProductAnalysis.allowed()
        val r = br.reading.takeIf { localAuthority }
        val sb by pk.nisar.solarmaster.data.SharedSync.liveBreaker.collectAsState()
        // A phone that cannot reach the breaker shows the master phone's reading, and says so.
        Text("Breaker: " + when {
            member && !localAuthority && sb != null -> when { !sb!!.fresh || System.currentTimeMillis()-sb!!.readAtMs !in 0..180_000L -> "no fresh reading from the master phone"; sb!!.closed == true -> "on (from the master phone)"; sb!!.closed == false -> "off (from the master phone)"; else -> "position unknown" }
            r == null -> "no confirmed reading"; br.freshness !in setOf(pk.nisar.solarmaster.core.TuyaDecode.Freshness.FRESH,pk.nisar.solarmaster.core.TuyaDecode.Freshness.UNCHANGED) || System.currentTimeMillis()-br.readAt !in 0..180_000L -> "no fresh reading"
            r.closed == true -> "on"; r.closed == false -> "off"; else -> "position unknown" }, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
        if (link.linked) {
            var asked by remember { mutableStateOf<String?>(null) }
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("Request grid ON", C.accentSoft) { scope.launch(kotlinx.coroutines.Dispatchers.IO) { asked = pk.nisar.solarmaster.data.DeviceLinkRepository.requestGrid(true) } }
                Pill("Request grid OFF", C.accentSoft) { scope.launch(kotlinx.coroutines.Dispatchers.IO) { asked = pk.nisar.solarmaster.data.DeviceLinkRepository.requestGrid(false) } }
            }
            asked?.let { Text(it, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
        }
        d?.let { dd -> Text("Would do: " + actionText(dd.action.name) + ". " + dd.reasons.firstOrNull { it != "INTERLOCK" }?.let { pk.nisar.solarmaster.core.Reasons.explain(it) }.orEmpty(),
            color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
        Text("Nothing is switched by this version. It records what it would do.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
        link.notice?.let { Text(it, color = C.warn, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp)) }
        if (link.linked) Text(roleText(link.role(pk.nisar.solarmaster.data.DeviceLinkRepository.monoClock())), color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
        if (link.linked) SharedIntelligenceView()
    }
}

fun roleText(r: pk.nisar.solarmaster.core.DeviceRole) = when (r) {
    pk.nisar.solarmaster.core.DeviceRole.CONTROLLER -> "This phone is the controller."
    pk.nisar.solarmaster.core.DeviceRole.VIEWER -> "This phone is a viewer. Another phone is the controller."
    pk.nisar.solarmaster.core.DeviceRole.NO_CONTROLLER -> "No phone is the controller right now, so nothing runs automatically."
    pk.nisar.solarmaster.core.DeviceRole.OFFLINE -> "The server cannot be reached. This phone is not acting as the controller."
    pk.nisar.solarmaster.core.DeviceRole.UNLINKED -> "Not linked to a server."
}


/**
 * GAP-07: the owner's audited budget exception for Keep ON on the active meter. Shown only with Keep ON; it lifts nothing but the
 * meter budget, up to its ceiling (at most 200 kWh) and until it expires, and is recorded for every phone.
 */
@Composable
private fun BudgetExceptionRow() {
    val scope = rememberCoroutineScope()
    val version by Store.version.collectAsState()
    val meter = pk.nisar.solarmaster.data.db.MeterRepository.state.collectAsState().value.active
    val current = remember(version, meter) { meter?.let { pk.nisar.solarmaster.data.BudgetExceptionRepository.inForce(it) } }
    var ask by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("") }
    var ceiling by remember { mutableStateOf("190") }
    var hours by remember { mutableStateOf("4") }
    var msg by remember { mutableStateOf<String?>(null) }
    if (meter == null) return
    Column(Modifier.padding(top = 8.dp)) {
        if (current != null) {
            Text("Budget exception in force: up to ${current.upToHundredths / 100} kWh on ${Store.meterName(meter)} until " +
                java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.ENGLISH).format(java.util.Date(current.expiresAtMs)) + ". Reason: ${current.reason}",
                color = C.warn, fontSize = T.cap)
            TextButton(onClick = { scope.launch(kotlinx.coroutines.Dispatchers.IO) { msg = pk.nisar.solarmaster.data.BudgetExceptionRepository.close(current.id) } }) { Text("End the exception now") }
        } else TextButton(onClick = { ask = true }) { Text("Allow use beyond the meter budget…") }
        msg?.let { Text(it, color = C.dim, fontSize = T.cap) }
    }
    if (ask) AlertDialog(onDismissRequest = { ask = false },
        title = { Text("Budget exception for ${Store.meterName(meter)}") },
        text = { Column {
            Text("Keep ON may then use this meter beyond the 170 kWh plan, up to the ceiling you set (200 kWh at most), until it expires. " +
                "Every other safety check still applies. The exception and your reason are recorded for every phone.", fontSize = T.cap)
            OutlinedTextField(reason, { reason = it.take(200) }, label = { Text("Reason") }, singleLine = true)
            OutlinedTextField(ceiling, { ceiling = it.filter(Char::isDigit).take(3) }, label = { Text("Ceiling, kWh (171 to 200)") }, singleLine = true)
            OutlinedTextField(hours, { hours = it.filter(Char::isDigit).take(2) }, label = { Text("Hours (1 to 48)") }, singleLine = true)
        } },
        confirmButton = { TextButton(onClick = {
            ask = false
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                msg = pk.nisar.solarmaster.data.BudgetExceptionRepository.open(meter, ceiling.toIntOrNull() ?: 0, reason, hours.toIntOrNull() ?: 0)
                    ?: "Exception recorded."
            }
        }) { Text("Open the exception") } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text("Cancel") } })
}


/** GAP-09: the one decision of this tick, why, and what would change it, from the same evidence the engine used. */
@Composable
private fun DecisionCard() {
    val b by pk.nisar.solarmaster.service.SimController.brief.collectAsState()
    val brief = b ?: return
    GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp).semantics(mergeDescendants = true) { }) {
        Text("Decision", color = C.dim, fontSize = T.cap)
        Text(brief.action, color = C.text, fontSize = T.body, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
        Text("Why: " + brief.reason, color = C.text, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
        Text("What would change it: " + brief.whatWouldChange, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
        brief.plan?.let { Text(it, color = C.text, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp)) }
    }
}


/** FINAL-02: what the controller phone has learned and decided, shown on a viewer phone instead of learning it again. */
@Composable fun SharedIntelligenceView() {
    val received by pk.nisar.solarmaster.data.SharedIntelligenceRepository.state.collectAsState()
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(30_000); tick++ } }
    val shared = remember(received, tick) { pk.nisar.solarmaster.data.SharedIntelligenceRepository.current(received) } ?: return
    SharedIntelligencePanel(shared)
}

@Composable fun SharedIntelligencePanel(shared: pk.nisar.solarmaster.core.SharedIntelligence) {
    Column(Modifier.padding(top = 10.dp).semantics(mergeDescendants = true) {}) {
        Text("From the controller phone", color = C.text, fontSize = T.body, fontWeight = FontWeight.SemiBold)
        shared.decision?.let { Text("Would do: ${it.reason}", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 2.dp)) }
        shared.plan?.let { Text(it.why, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 2.dp)) }
        Text("Safe reserve tonight: ${shared.reserve.requiredPct.toInt()} %" + (shared.reserve.lowPct?.let { " · battery at least ${it.toInt()} %" } ?: ""),
            color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 2.dp))
        shared.night?.let { Text("Tonight's learned demand: ${"%.1f".format(it.lowKwh)}–${"%.1f".format(it.highKwh)} kWh (${it.nights} nights)", color = C.dim, fontSize = T.cap) }
        shared.forecastDays?.firstOrNull { it.kwh != null }?.let { Text("Learned solar ${runCatching { java.time.LocalDate.parse(it.date).format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)) }.getOrDefault(it.date)}: ${"%.1f".format(it.lowKwh ?: it.kwh)}–${"%.1f".format(it.kwh)} kWh", color = C.dim, fontSize = T.cap) }
        shared.maintenance.filter { it.status != "OK" }.take(3).forEach { Text("Maintenance: ${it.title} — ${if (it.status == "DUE") "due" else "needs attention"}", color = C.warn, fontSize = T.cap) }
        shared.pump.abnormal.take(2).forEach { Text(it, color = C.warn, fontSize = T.cap) }
    }
}
