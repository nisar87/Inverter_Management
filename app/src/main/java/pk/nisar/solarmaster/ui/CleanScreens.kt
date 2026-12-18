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
private fun UsageTile(label: String, p: pk.nisar.solarmaster.core.LocalPeriod, modifier: Modifier) {
    Column(modifier) {
        Text(label, color = C.dim, fontSize = T.cap)
        val shown by animateFloatAsState(p.loadKwh.toFloat(), if (LocalReduceMotion.current) snap() else tween(900), label = "units")
        Text(if (p.hasData) units(shown.toDouble()) else "—", color = C.text, fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Text("units", color = C.dim, fontSize = T.cap)
        if (p.hasData && p.solarKwh > 0.05) Text("solar ${units(p.solarKwh)}", color = C.solar, fontSize = T.cap)
    }
}

/** The three numbers the owner asked for: units used today, yesterday and this month. All worked out on the phone. */
@Composable
fun UsageCard(modifier: Modifier = Modifier) {
    val ver by pk.nisar.solarmaster.data.Store.version.collectAsState()
    val days = remember(ver) { pk.nisar.solarmaster.data.Store.daysSnapshot() }
    UsageCardBody(days, modifier)
}

/** The same card for a given list of days (so a test can show it without touching the phone's saved days). */
@Composable
fun UsageCardBody(days: List<pk.nisar.solarmaster.data.DayUsage>, modifier: Modifier = Modifier) {
    val u = remember(days) { pk.nisar.solarmaster.core.LocalUsage.compute(days, java.time.LocalDate.now()) }
    GCard(modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Text("Units used", color = C.text, fontWeight = FontWeight.SemiBold, fontSize = T.body)
        Spacer(Modifier.height(8.dp))
        if (!u.month.hasData) Text("No readings yet. They appear after the first sync with your inverter service.", color = C.dim, fontSize = T.cap)
        else {
            Row(Modifier.fillMaxWidth()) {
                UsageTile("Today", u.today, Modifier.weight(1f))
                UsageTile("Yesterday", u.yesterday, Modifier.weight(1f))
                UsageTile("This month", u.month, Modifier.weight(1f))
            }
            val daysSoFar = java.time.LocalDate.now().dayOfMonth
            if (u.month.days < daysSoFar) Text("Some days this month have no reading yet, so the month may be a little higher.", color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 8.dp))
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

/** Faults and grid outages the inverter service reported this month. Read on the phone, nothing else. */
@Composable
fun EventsScreen() {
    var rows by remember { mutableStateOf<List<pk.nisar.solarmaster.data.Fault>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            try { rows = withContext(Dispatchers.IO) { pk.nisar.solarmaster.data.SolarApi.faults("this_month", false) }; failed = false }
            catch (e: Exception) { failed = true }
            delay(5 * 60_000L)
        }
    }
    Screen("Events", "Faults and grid outages from your inverter") {
        val list = rows
        if (list == null) { Text(if (failed) "Could not reach the inverter service." else "Loading…", color = C.dim); return@Screen }
        if (failed) Text("Could not refresh. Showing the last list.", color = C.warn, fontSize = T.cap, modifier = Modifier.padding(bottom = 8.dp))
        if (list.isEmpty()) EmptyState(Ic.Pulse, "Nothing to report this month.")
        list.take(80).forEach { f ->
            GCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Row {
                    Text(if (f.isGridFail) "Grid power was gone" else f.text, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = T.body, modifier = Modifier.weight(1f))
                    Text(f.date, color = C.dim, fontSize = T.cap)
                }
                Text(listOf(f.start, f.end).filter { it.isNotBlank() }.joinToString(" to "), color = C.dim, fontSize = T.cap, modifier = Modifier.padding(top = 2.dp))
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
            try { chart = withContext(Dispatchers.IO) { pk.nisar.solarmaster.data.SolarApi.chart(minutes) }; chartErr = false } catch (e: Exception) { chartErr = true }
            delay(60_000)
        }
    }
    val live = power.quality == pk.nisar.solarmaster.core.HomeReadingQuality.LIVE || power.quality == pk.nisar.solarmaster.core.HomeReadingQuality.PARTIAL || power.quality == pk.nisar.solarmaster.core.HomeReadingQuality.DEMO
    fun w(v: Double?) = if (live && v != null) "${v.toInt()} W" else "—"
    Screen("Live", "Right now") {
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
            else Text(if (chartErr) "Could not load the graph." else "Loading…", color = C.dim, fontSize = T.cap)
            if (chartErr && chart.size > 1) Text("Could not refresh. Showing the last graph.", color = C.warn, fontSize = T.cap)
        }
        UsageCard()
    }
}
