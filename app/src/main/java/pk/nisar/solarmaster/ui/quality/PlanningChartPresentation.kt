package pk.nisar.solarmaster.ui.quality

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import pk.nisar.solarmaster.ui.C
import pk.nisar.solarmaster.ui.T

/** Cached presentation geometry only; no weather/energy calculation. */
internal data class PlanningBar(val x: Float, val y: Float, val width: Float, val height: Float,
                                val color: Color, val solid: Boolean)

/** Filled and outlined bars remain distinguishable without relying on hue.
 * Keep the outline within the measured bar's extent. Subpixel values remain
 * subpixel; never give zero a visible positive bar or inflate small readings. */
internal fun DrawScope.drawPlanningBar(bar: PlanningBar) {
    if (bar.width <= 0f || bar.height <= 0f || !bar.height.isFinite() || !bar.width.isFinite()) return
    if (bar.solid) {
        drawRect(bar.color, Offset(bar.x, bar.y), Size(bar.width, bar.height))
    } else {
        val line = minOf(1.4.dp.toPx(), bar.width / 2f, bar.height / 2f)
        val half = line / 2f
        drawRect(bar.color, Offset(bar.x + half, bar.y + half),
            Size(bar.width - line, bar.height - line), style = Stroke(line))
    }
}

/** Text plus matching shape; labels can wrap at large fonts. No color-only legend. */
@Composable
internal fun PlanningChartLegend(first: String, firstColor: Color, firstSolid: Boolean,
                                 second: String? = null, secondColor: Color = firstColor,
                                 secondSolid: Boolean = !firstSolid) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        PlanningLegendItem(first, firstColor, firstSolid, Modifier.weight(1f))
        if (second != null) PlanningLegendItem(second, secondColor, secondSolid, Modifier.weight(1f))
    }
}

@Composable
private fun PlanningLegendItem(label: String, color: Color, solid: Boolean, modifier: Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
        val shape = RoundedCornerShape(2.dp)
        Box(Modifier.padding(top = 4.dp).size(12.dp)
            .then(if (solid) Modifier.background(color, shape) else Modifier.border(1.5.dp, color, shape)))
        Text(label, color = C.text, fontSize = T.cap, fontWeight = FontWeight.Medium)
    }
}
