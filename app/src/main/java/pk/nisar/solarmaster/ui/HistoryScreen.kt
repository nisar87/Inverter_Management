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

    Screen("Energy", "Daily energy and today's power curve") {
        SegmentedTabs(listOf("This cycle", "This month", "All saved"), range, 0.dp) { range = it }
        Spacer(Modifier.height(12.dp))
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

        Section("Power curve")
        GCard(Modifier.fillMaxWidth()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(60 to "1 hour", 360 to "6 hours", 1440 to "24 hours").forEach { (min, label) ->
                    Pill(label, C.accentSoft) {
                        if (!busy) {
                            busy = true; chartMsg = null
                            scope.launch {
                                try { chart = withContext(Dispatchers.IO) { pk.nisar.solarmaster.data.DeviceLinkRepository.linkOrNull()?.let { l -> serverChart(l, min) } ?: SolarApi.chart(min) } }
                                catch (e: Exception) { chartMsg = e.message }
                                busy = false
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            if (busy) Text("Loading…", color = C.dim)
            chartMsg?.let { Text(it, color = C.danger, fontSize = 13.sp) }
            if (chart.size > 1) {
                LineChart(chart)
                Text("pink = load, yellow = solar  ·  peak load ${chart.map { it.loadW }.filter { it.isFinite() }.maxOrNull()?.toInt()?.toString() ?: "—"} W", color = C.dim, fontSize = 12.sp)
            } else if (!busy) Text("Choose a period to load the curve.", color = C.dim, fontSize = 13.sp)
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
private fun LineChart(pts: List<ChartPoint>) {
    // Missing values are NaN gaps: they are skipped, never drawn as zero.
    val max = (pts.flatMap { listOf(it.loadW, it.pvW) }.filter { it.isFinite() }.maxOrNull() ?: 0f).coerceAtLeast(100f)
    Canvas(Modifier.fillMaxWidth().height(170.dp)) {
        for (i in 1..3) drawLine(C.line, Offset(0f, size.height * i / 4f), Offset(size.width, size.height * i / 4f), 1f)
        fun line(sel: (ChartPoint) -> Float, color: Color) {
            val p = Path()
            var pen = false
            pts.forEachIndexed { i, c ->
                val v = sel(c)
                if (!v.isFinite()) { pen = false; return@forEachIndexed }
                val x = size.width * i / (pts.size - 1)
                val y = size.height - v / max * size.height
                if (!pen) p.moveTo(x, y) else p.lineTo(x, y)
                pen = true
            }
            drawPath(p, color, style = Stroke(2.dp.toPx()))
        }
        line({ it.pvW }, C.solar)
        line({ it.loadW }, C.load)
    }
}

/** Graph points from the owner's server (already stored there), so the app makes no inverter-service request for a chart. */
private fun serverChart(link: pk.nisar.solarmaster.core.DeviceLink, minutes: Int): List<pk.nisar.solarmaster.data.ChartPoint> {
    val rows = link.serverSeries(minutes).value ?: throw Exception("Your server is not reachable.")
    val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
    return rows.map { r -> pk.nisar.solarmaster.data.ChartPoint(fmt.format(java.util.Date(r[0].toLong())), r[1].toFloat(), r[2].toFloat(), r[3].toFloat(), r[4].toFloat()) }
}
