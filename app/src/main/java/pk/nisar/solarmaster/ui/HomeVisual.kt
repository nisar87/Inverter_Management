package pk.nisar.solarmaster.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import pk.nisar.solarmaster.core.HomePower
import pk.nisar.solarmaster.core.HomeReadingQuality

/*
 * The clean front picture of the home. Display only: it draws what the server's inverter reading says and moves dots along the
 * lines while energy is flowing. It reads nothing by itself and sends nothing anywhere.
 */

private fun HomePower.isLive() = quality == HomeReadingQuality.LIVE || quality == HomeReadingQuality.PARTIAL || quality == HomeReadingQuality.DEMO
private fun watts(v: Double?) = v?.let { "${it.toInt()} W" } ?: "—"

private fun DrawScope.flow(from: Offset, to: Offset, w: Double?, color: Color, phase: Float, base: Color) {
    drawLine(base, from, to, strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
    val mag = w?.let { abs(it) } ?: return
    if (mag < 20.0) return
    drawLine(color.copy(alpha = 0.45f), from, to, strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
    val dots = if (mag < 200) 2 else if (mag < 1000) 3 else 5
    for (k in 0 until dots) {
        val t = (phase + k / dots.toFloat()) % 1f
        val p = Offset(from.x + (to.x - from.x) * t, from.y + (to.y - from.y) * t)
        drawCircle(color, radius = 4.5.dp.toPx(), center = p)
    }
}

@Composable
private fun FlowNode(label: String, value: String, color: Color, active: Boolean, modifier: Modifier = Modifier) {
    val ring = if (active) color else C.line
    Box(modifier.size(78.dp).clip(CircleShape).background(C.card).border(2.5.dp, ring, CircleShape), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, color = C.dim, fontSize = 11.sp)
            Text(value, color = C.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** Solar on top, grid on the left, house on the right, battery below. Dots move along a line while energy flows on it. */
@Composable
fun PowerFlowCard(power: HomePower, gridOn: Boolean?) {
    val live = power.isLive()
    val phase by rememberInfiniteTransition(label = "flow").animateFloat(0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing)), label = "phase")
    val solar = power.solarW.takeIf { live }
    val grid = power.inverterGridW.takeIf { live }
    val load = power.inverterLoadW.takeIf { live }
    val batt = power.batteryDcW.takeIf { live }
    val pct = power.reportedPct.takeIf { live }
    val solarC = C.solar; val gridC = C.grid; val battC = C.batt; val loadC = C.load; val base = C.line
    GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(310.dp)) {
            val wPx = constraints.maxWidth; val hPx = constraints.maxHeight
            fun at(fx: Float, fy: Float) = Offset(wPx * fx, hPx * fy)
            val pSolar = at(0.5f, 0.15f); val pGrid = at(0.15f, 0.5f); val pHouse = at(0.85f, 0.5f); val pBatt = at(0.5f, 0.85f); val hub = at(0.5f, 0.5f)
            Canvas(Modifier.fillMaxSize()) {
                flow(pSolar, hub, solar, solarC, phase, base)
                flow(pGrid, hub, if (gridOn == false) null else grid, gridC, phase, base)
                flow(hub, pHouse, load, loadC, phase, base)
                if (batt != null && batt < 0) flow(pBatt, hub, batt, battC, phase, base) else flow(hub, pBatt, batt, battC, phase, base)
                drawCircle(C.card2, radius = 9.dp.toPx(), center = hub)
                drawCircle(if (live) C.accentSoft else base, radius = 5.dp.toPx(), center = hub)
            }
            fun Modifier.node(p: Offset) = this.offset { IntOffset((p.x - 39.dp.toPx()).toInt(), (p.y - 39.dp.toPx()).toInt()) }
            FlowNode("Solar", watts(solar), solarC, (solar ?: 0.0) >= 20.0, Modifier.node(pSolar))
            FlowNode("Grid", if (gridOn == false) "OFF" else watts(grid), gridC, gridOn != false && (grid ?: 0.0) >= 20.0, Modifier.node(pGrid))
            FlowNode("House", watts(load), loadC, (load ?: 0.0) >= 20.0, Modifier.node(pHouse))
            FlowNode("Battery", pct?.let { "${it.toInt()}%" } ?: "—", battC, batt != null && abs(batt) >= 20.0, Modifier.node(pBatt))
        }
    }
}

/** A single battery bar that fills smoothly, with one plain sentence about what the battery is doing. */
@Composable
fun BatteryStrip(power: HomePower) {
    val live = power.isLive()
    val pct = power.reportedPct.takeIf { live }
    val frac by animateFloatAsState(((pct ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f), tween(900), label = "soc")
    val fill = when { pct == null -> C.line; pct < 20 -> C.danger; pct < 40 -> C.warn; else -> C.batt }
    val dc = power.batteryDcW.takeIf { live }
    val what = when {
        dc == null -> "No battery reading right now"
        dc > 30 -> "Charging, about ${dc.toInt()} W"
        dc < -30 -> "Giving power to the house, about ${abs(dc).toInt()} W"
        else -> "Resting"
    }
    GCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Battery", color = C.dim, fontSize = T.cap, modifier = Modifier.weight(1f))
            Text(pct?.let { "${it.toInt()}%" } ?: "—", color = C.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp).height(16.dp).clip(RoundedCornerShape(8.dp)).background(C.line)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(frac).clip(RoundedCornerShape(8.dp)).background(fill))
        }
        Text(what + (power.batteryV.takeIf { live }?.let { "  ·  ${"%.1f".format(it)} V" } ?: ""), color = C.dim, fontSize = T.cap)
    }
}
