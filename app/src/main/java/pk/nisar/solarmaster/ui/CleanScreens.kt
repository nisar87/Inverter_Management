package pk.nisar.solarmaster.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.ServerEvents
import pk.nisar.solarmaster.core.ServerUsage
import pk.nisar.solarmaster.core.UsagePeriod
import pk.nisar.solarmaster.data.DeviceLinkRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * Plain screens that only read what the server already recorded. Nothing here sends a command or contacts the inverter service.
 */

private val when_ = SimpleDateFormat("d MMM HH:mm", Locale.US)

/** Keeps asking the server once a minute. null = not loaded yet or not reachable. */
@Composable
private fun <T> serverValue(load: (pk.nisar.solarmaster.core.DeviceLink) -> pk.nisar.solarmaster.core.LinkResult<T>): State<Pair<T?, Boolean>> {
    val st = remember { mutableStateOf<Pair<T?, Boolean>>(null to false) }
    LaunchedEffect(Unit) {
        while (true) {
            val r = withContext(Dispatchers.IO) { DeviceLinkRepository.linkOrNull()?.let { runCatching { load(it) }.getOrNull() } }
            st.value = if (r?.ok == true) (r.value to true) else (st.value.first to false)
            delay(60_000)
        }
    }
    return st
}

private fun units(v: Double) = if (v >= 100) "%.0f".format(Locale.US, v) else "%.1f".format(Locale.US, v)

@Composable
private fun UsageTile(label: String, p: UsagePeriod, modifier: Modifier) {
    Column(modifier) {
        Text(label, color = C.dim, fontSize = T.cap)
        val shown by animateFloatAsState(p.loadKwh.toFloat(), if (LocalReduceMotion.current) snap() else tween(900), label = "units")
        Text(if (p.hasData) units(shown.toDouble()) else "—", color = C.text, fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Text("units", color = C.dim, fontSize = T.cap)
        if (p.hasData && p.solarKwh > 0.05) Text("solar ${units(p.solarKwh)}", color = C.solar, fontSize = T.cap)
    }
}

/** The three numbers the owner asked for: units used today, yesterday and this month. */
@Composable
fun UsageCard(modifier: Modifier = Modifier) {
    if (DeviceLinkRepository.linkOrNull() == null) return
    val (u, fresh) = serverValue { it.serverUsage() }.value
    GCard(modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Text("Units used", color = C.text, fontWeight = FontWeight.SemiBold, fontSize = T.body)
        Spacer(Modifier.height(8.dp))
        if (u == null) Text(if (fresh) "No readings yet" else "Loading…", color = C.dim, fontSize = T.cap)
        else {
            Row(Modifier.fillMaxWidth()) {
                UsageTile("Today", u.today, Modifier.weight(1f))
                UsageTile("Yesterday", u.yesterday, Modifier.weight(1f))
                UsageTile("This month", u.month, Modifier.weight(1f))
            }
            if (u.month.missingMin > 60 * 6) Text("Some time this month had no reading, so the month may be a little higher.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 8.dp))
            if (!fresh) Text("Showing the last numbers. Server not reachable right now.", color = C.warn, fontSize = T.cap, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

private fun actionLine(a: String) = when (a) {
    "cut_grid" -> "Grid switched off. House runs on solar and battery."
    "restore_grid" -> "Grid switched back on."
    "set_charge_amps" -> "Battery charge limit changed."
    "armtest" -> "Breaker test."
    "alert" -> "Needs your attention."
    else -> a.replace('_', ' ')
}

/** Only things that really happened: breaker actions and grid outages. No "keeping things as they are" lines. */
@Composable
fun EventsScreen() {
    val (ev, fresh) = serverValue { it.serverEvents() }.value
    Screen("Events", "What the system did, and when the grid was gone") {
        if (DeviceLinkRepository.linkOrNull() == null) { EmptyState(Ic.Pulse, "Link this phone to your server in Phones to see events."); return@Screen }
        if (ev == null) { Text(if (fresh) "Nothing yet." else "Loading…", color = C.dim); return@Screen }
        if (!fresh) Text("Server not reachable. Showing the last list.", color = C.warn, fontSize = T.cap, modifier = Modifier.padding(bottom = 8.dp))
        val rows = (ev.switches.map { Triple(it.at, actionLine(it.action), it.reason) } +
            ev.outages.map { Triple(it.start, "Grid power was gone for ${dur(it.minutes)}.", "") }).sortedByDescending { it.first }.take(80)
        if (rows.isEmpty()) EmptyState(Ic.Pulse, "Nothing to report. The system only lists real actions and outages.")
        rows.forEach { (t, title, why) ->
            GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Row {
                    Text(title, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = T.body, modifier = Modifier.weight(1f))
                    Text(when_.format(Date(t)), color = C.dim, fontSize = T.cap)
                }
                if (why.isNotBlank()) Text(why, color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 2.dp))
            }
        }
    }
}

private fun dur(m: Int) = if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"

/** Grid outages for a phone that reads from the server. */
@Composable
fun ServerOutages() {
    val (ev, fresh) = serverValue { it.serverEvents() }.value
    if (ev == null) { Text(if (fresh) "No outages recorded." else "Loading…", color = C.dim); return }
    val o = ev.outages
    val total = o.sumOf { it.minutes }
    GCard(Modifier.fillMaxWidth()) {
        Row {
            Stat("Outages", "${o.size}", C.grid, Modifier.weight(1f))
            Stat("Time without grid", "${total / 60}h ${total % 60}m", C.warn, Modifier.weight(1f))
        }
        Text("Last 40 outages the server saw. Short blips under 3 minutes are ignored.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
    }
    if (!fresh) Text("Server not reachable. Showing the last list.", color = C.warn, fontSize = T.cap, modifier = Modifier.padding(top = 6.dp))
    Section("Grid outages")
    GCard(Modifier.fillMaxWidth()) {
        if (o.isEmpty()) Text("None", color = C.dim)
        o.forEach { x ->
            Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                Text(when_.format(Date(x.start)), color = C.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text(dur(x.minutes), color = C.warn, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun BigNumber(label: String, value: String, color: androidx.compose.ui.graphics.Color, modifier: Modifier) {
    Column(modifier) {
        Text(label, color = C.dim, fontSize = T.cap)
        Text(value, color = color, fontSize = 26.sp, fontWeight = FontWeight.Bold)
    }
}

/**
 * The Live tab. Big numbers and one graph, read from the server. The long server page is still there behind one button
 * for the rare time something more is wanted.
 */
@Composable
fun LiveScreen() {
    var full by rememberSaveable { mutableStateOf(false) }
    if (full) {
        Column(Modifier.fillMaxSize()) {
            Pill("Back to simple view", C.accent, Modifier.padding(12.dp)) { full = false }
            Box(Modifier.weight(1f)) { ServerWebScreen() }
        }
        return
    }
    val status by pk.nisar.solarmaster.service.Engine.status.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(5_000) } }
    val zone = runCatching { java.time.ZoneId.of(pk.nisar.solarmaster.data.Store.s("vendor_zone", "Asia/Karachi")) }.getOrDefault(pk.nisar.solarmaster.core.MeterAccounting.zone)
    val power = pk.nisar.solarmaster.core.HomePowerEvidence.fromStatus(status, pk.nisar.solarmaster.core.HomePowerEvidence.judgedAt(now, status), zone, Demo.on)
    var range by rememberSaveable { mutableIntStateOf(1) }
    var chart by remember { mutableStateOf<List<pk.nisar.solarmaster.data.ChartPoint>>(emptyList()) }
    var chartErr by remember { mutableStateOf(false) }
    LaunchedEffect(range) {
        val minutes = listOf(30, 60, 360, 1440)[range]
        while (true) {
            val link = DeviceLinkRepository.linkOrNull() ?: break
            try { chart = withContext(Dispatchers.IO) { serverChart(link, minutes) }; chartErr = false } catch (e: Exception) { chartErr = true }
            delay(60_000)
        }
    }
    val live = power.quality == pk.nisar.solarmaster.core.HomeReadingQuality.LIVE || power.quality == pk.nisar.solarmaster.core.HomeReadingQuality.PARTIAL || power.quality == pk.nisar.solarmaster.core.HomeReadingQuality.DEMO
    fun w(v: Double?) = if (live && v != null) "${v.toInt()} W" else "—"
    Screen("Live", "Right now") {
        if (!DeviceLinkRepository.configured) { ServerWebScreen(); return@Screen }
        GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Row(Modifier.fillMaxWidth()) {
                BigNumber("Solar", w(power.solarW), C.solar, Modifier.weight(1f))
                BigNumber("House", w(power.inverterLoadW), C.load, Modifier.weight(1f))
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth()) {
                BigNumber("Battery", power.reportedPct.takeIf { live }?.let { "${it.toInt()}%" } ?: "—", C.batt, Modifier.weight(1f))
                BigNumber("Grid", when (status?.gridOn) { true -> "On"; false -> "Off"; null -> "—" }, if (status?.gridOn == false) C.warn else C.grid, Modifier.weight(1f))
            }
            if (!live) Text("No fresh reading right now.", color = C.warn, fontSize = T.cap, modifier = Modifier.padding(top = 8.dp))
        }
        GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            SegmentedTabs(listOf("30 min", "1 hour", "6 hr", "24 hr"), range, 0.dp) { range = it }
            Spacer(Modifier.height(10.dp))
            if (chart.size > 1) PowerChart(chart, false)
            else Text(if (chartErr) "Server not reachable." else "Loading…", color = C.dim, fontSize = T.cap)
            if (chartErr && chart.size > 1) Text("Server not reachable. Showing the last graph.", color = C.warn, fontSize = T.cap)
        }
        UsageCard()
        Pill("Full server page", C.dim, Modifier.padding(top = 4.dp)) { full = true }
    }
}
