@file:OptIn(ExperimentalMaterial3Api::class)

package pk.nisar.solarmaster.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.MeterEngine
import pk.nisar.solarmaster.data.ChartPoint
import pk.nisar.solarmaster.data.DayUsage
import pk.nisar.solarmaster.data.SolarApi
import pk.nisar.solarmaster.data.Store
import java.time.LocalDate

@Composable
fun HistoryScreen(v: Int) {
    val scope = rememberCoroutineScope()
    var range by remember { mutableIntStateOf(0) }
    val today = LocalDate.now()
    val from = when (range) { 0 -> MeterEngine.cycleStart(today); 1 -> today.withDayOfMonth(1); else -> today.minusDays(59) }
    val days = remember(v, range) { Store.daysSnapshot().filter { it.date >= from.toString() } }
    var chart by remember { mutableStateOf<List<ChartPoint>>(emptyList()) }
    var chartMsg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var cr by rememberSaveable { mutableIntStateOf(1) }
    var showTable by rememberSaveable { mutableStateOf(false) }
    val linked = remember(v) { pk.nisar.solarmaster.data.DeviceLinkRepository.linkOrNull() != null }
    // The graph comes from the owner's server and refreshes once a minute. Nothing here calls the inverter service.
    LaunchedEffect(cr, linked) {
        val minutes = listOf(30, 60, 360, 1440)[cr]
        if (!linked) {
            // Demo only: a made-up example so the graph can be seen. Real readings come from the server.
            if (Demo.on) chart = (0 until 40).map { i ->
                val t = i / 39f
                ChartPoint("2026-01-01 %02d:%02d:00".format(10 + (t * minutes / 60f).toInt() % 14, (t * minutes).toInt() % 60),
                    900f + 700f * kotlin.math.sin(t * 6f).coerceAtLeast(-0.5f), (2200f * kotlin.math.sin(t * 3.1f)).coerceAtLeast(0f), 25.6f, 230f)
            }
            return@LaunchedEffect
        }
        while (true) {
            busy = true
            try {
                chart = withContext(Dispatchers.IO) { pk.nisar.solarmaster.data.DeviceLinkRepository.linkOrNull()?.let { l -> serverChart(l, minutes) } ?: emptyList() }
                chartMsg = null
            } catch (e: Exception) { chartMsg = "Could not reach your server. Showing the last graph." }
            busy = false
            kotlinx.coroutines.delay(60_000)
        }
    }

    Screen("Energy", "Power graph and daily energy") {
        UsageCard()
        SegmentedTabs(listOf("This cycle", "This month", "All saved"), range, 0.dp) { range = it }
        Spacer(Modifier.height(12.dp))
        Section("Power now and before")
        GCard(Modifier.fillMaxWidth()) {
            SegmentedTabs(listOf("30 min", "1 hour", "6 hr", "24 hr"), cr, 0.dp) { cr = it }
            Spacer(Modifier.height(10.dp))
            if (busy && chart.isEmpty()) Text("Loading…", color = C.dim)
            chartMsg?.let { Text(it, color = C.danger, fontSize = 13.sp) }
            if (chart.size > 1) {
                PowerChart(chart, showTable)
                Spacer(Modifier.height(6.dp))
                Pill(if (showTable) "Show graph" else "Show as table", C.accentSoft) { showTable = !showTable }
            } else if (!busy && chartMsg == null) {
                if (linked) Text("No readings saved for this period yet.", color = C.dim, fontSize = 13.sp)
                else {
                    Text("Link this phone to your server to see the graph.", color = C.dim, fontSize = 13.sp)
                }
            }
        }

        GCard(Modifier.fillMaxWidth()) {
            Row {
                Stat("Inverter grid", days.sumOf { it.gridUnits }.f1(), C.grid, Modifier.weight(1f))
                Stat("Solar kWh", days.sumOf { it.pv }.f1(), C.solar, Modifier.weight(1f))
                Stat("Used kWh", days.sumOf { it.outLoad }.f1(), C.load, Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            Row {
                Stat("Grid estimate", "Rs ${(days.sumOf { it.gridUnits } * Store.rate).f0()}", C.text, Modifier.weight(1f))
                Stat("Days recorded", days.size.toString(), C.batt, Modifier.weight(1f))
                Stat("Peak load", "${(days.maxOfOrNull { it.peakLoad } ?: 0.0).f0()} W", C.text, Modifier.weight(1f))
            }
            Text("Provider inverter totals and rate estimate, not whole-house import or actual bill cost.", color = C.dim, fontSize = T.cap)
        }
        InsightsCard()
        HistoricalPerformanceCard()
        HistoricalReplayCard()

        Section("Per day  ·  blue = grid units, yellow = solar")
        GCard(Modifier.fillMaxWidth()) {
            if (days.isEmpty()) Text("No data yet. It loads within a minute of the first start.", color = C.dim)
            else DayBars(days.takeLast(31))
        }

        Section("Days")
        GCard(Modifier.fillMaxWidth()) {
            days.reversed().take(60).forEach { d ->
                Row(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                    Text(MeterEngine.fmt(LocalDate.parse(d.date)), color = C.text, fontSize = 14.sp, modifier = Modifier.weight(1.1f))
                    Text("${d.gridUnits.f1()} grid", color = C.grid, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text("${d.pv.f1()} solar", color = C.solar, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text("${d.peakLoad.f0()} W", color = C.dim, fontSize = 14.sp, modifier = Modifier.weight(0.9f))
                }
            }
        }
    }
}

@Composable
private fun DayBars(days: List<DayUsage>) {
    val tm = rememberTextMeasurer()
    val max = (days.maxOfOrNull { maxOf(it.gridUnits, it.pv) } ?: 1.0).coerceAtLeast(1.0)
    Canvas(Modifier.fillMaxWidth().height(190.dp)) {
        val labelH = 18.dp.toPx()
        val h = size.height - labelH
        val slot = size.width / days.size
        val bw = (slot * 0.36f).coerceAtMost(14.dp.toPx())
        for (i in 1..3) drawLine(C.line, Offset(0f, h * i / 4f), Offset(size.width, h * i / 4f), 1f)
        days.forEachIndexed { i, d ->
            val x = slot * i + slot / 2
            val gh = (d.gridUnits / max * h).toFloat()
            val ph = (d.pv / max * h).toFloat()
            drawRoundRect(C.grid, Offset(x - bw, h - gh), Size(bw, gh), CornerRadius(4f, 4f))
            drawRoundRect(C.solar, Offset(x, h - ph), Size(bw, ph), CornerRadius(4f, 4f))
            if (days.size <= 16 || i % 2 == 0) {
                val l = tm.measure(d.date.takeLast(2), TextStyle(color = C.dim, fontSize = 10.sp))
                drawText(l, topLeft = Offset(x - l.size.width / 2f, h + 3.dp.toPx()))
            }
        }
        val top = tm.measure("${max.f0()} kWh", TextStyle(color = C.dim, fontSize = 10.sp))
        drawText(top, topLeft = Offset(0f, 0f))
    }
}

@Composable
internal fun PowerChart(pts: List<ChartPoint>, table: Boolean) {
    fun clock(t: String): String = t.substringAfterLast(' ').take(5)
    val loadMax = pts.map { it.loadW }.filter { it.isFinite() }.maxOrNull()
    val pvMax = pts.map { it.pvW }.filter { it.isFinite() }.maxOrNull()
    val last = pts.lastOrNull { it.loadW.isFinite() }
    val summary = "Power graph from ${clock(pts.first().time)} to ${clock(pts.last().time)}. Latest load ${last?.loadW?.toInt() ?: 0} W. Peak load ${loadMax?.toInt() ?: 0} W. Peak solar ${pvMax?.toInt() ?: 0} W."
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("● Load", color = C.load, fontSize = T.cap)
        Text("● Solar", color = C.solar, fontSize = T.cap)
        Spacer(Modifier.weight(1f))
        Text("Peak load ${loadMax?.toInt() ?: 0} W", color = C.dim, fontSize = T.cap)
    }
    Spacer(Modifier.height(6.dp))
    if (table) {
        val step = (pts.size / 12).coerceAtLeast(1)
        Column(Modifier.fillMaxWidth().semantics { contentDescription = summary }) {
            Row(Modifier.fillMaxWidth()) {
                Text("Time", color = C.dim, fontSize = T.cap, modifier = Modifier.weight(1f))
                Text("Load W", color = C.dim, fontSize = T.cap, modifier = Modifier.weight(1f))
                Text("Solar W", color = C.dim, fontSize = T.cap, modifier = Modifier.weight(1f))
            }
            pts.filterIndexed { i, _ -> i % step == 0 || i == pts.lastIndex }.forEach { c ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Text(clock(c.time), color = C.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text(if (c.loadW.isFinite()) c.loadW.toInt().toString() else "—", color = C.load, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text(if (c.pvW.isFinite()) c.pvW.toInt().toString() else "—", color = C.solar, fontSize = 14.sp, modifier = Modifier.weight(1f))
                }
            }
        }
        return
    }
    val max = ((maxOf(loadMax ?: 0f, pvMax ?: 0f) / 500f).toInt() + 1) * 500f
    val reduce = LocalReduceMotion.current
    val reveal = remember(pts.size, pts.firstOrNull()?.time) { androidx.compose.animation.core.Animatable(if (reduce) 1f else 0f) }
    LaunchedEffect(reveal) { if (reveal.value < 1f) reveal.animateTo(1f, androidx.compose.animation.core.tween(700)) }
    val meas = rememberTextMeasurer()
    val label = TextStyle(color = C.dim, fontSize = 11.sp)
    Canvas(Modifier.fillMaxWidth().height(190.dp).semantics { contentDescription = summary }) {
        val left = 44.dp.toPx(); val bottom = 20.dp.toPx(); val w = size.width - left; val h = size.height - bottom
        for (i in 0..2) {
            val y = h * i / 2f
            drawLine(C.line, Offset(left, y), Offset(size.width, y), 1f)
            drawText(meas, "${(max * (2 - i) / 2f).toInt()} W", Offset(0f, (y - 7.dp.toPx()).coerceAtLeast(0f)), label)
        }
        for (i in 0..2) {
            val idx = (pts.size - 1) * i / 2
            val t = clock(pts[idx].time)
            val x = left + w * idx / (pts.size - 1)
            drawText(meas, t, Offset((x - 14.dp.toPx()).coerceIn(left - 10.dp.toPx(), size.width - 30.dp.toPx()), h + 3.dp.toPx()), label)
        }
        fun line(sel: (ChartPoint) -> Float, color: Color, dash: Boolean) {
            val p = Path(); var pen = false
            val n = ((pts.size - 1) * reveal.value).toInt()
            for (i in 0..n) {
                val v = sel(pts[i])
                if (!v.isFinite()) { pen = false; continue }
                val x = left + w * i / (pts.size - 1); val y = h - v / max * h
                if (!pen) p.moveTo(x, y) else p.lineTo(x, y)
                pen = true
            }
            drawPath(p, color, style = Stroke(2.5.dp.toPx(), pathEffect = if (dash) androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(14f, 8f)) else null))
        }
        line({ it.pvW }, C.solar, true)
        line({ it.loadW }, C.load, false)
    }
}

/** Graph points from the owner's server (already stored there), so the app makes no inverter-service request for a chart. */
internal fun serverChart(link: pk.nisar.solarmaster.core.DeviceLink, minutes: Int): List<pk.nisar.solarmaster.data.ChartPoint> {
    val rows = link.serverSeries(minutes).value ?: throw Exception("Your server is not reachable.")
    val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
    return rows.map { r -> pk.nisar.solarmaster.data.ChartPoint(fmt.format(java.util.Date(r[0].toLong())), r[1].toFloat(), r[2].toFloat(), r[3].toFloat(), r[4].toFloat()) }
}
